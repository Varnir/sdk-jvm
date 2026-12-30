package site.varnir.sdk

import io.activeledger.sdk.json.JsonArray
import io.activeledger.sdk.json.JsonObject
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * One asset's spend rule, keyed in [SpendPolicy.rules] by
 * `"<network>:<token>"`. Raw on-chain-unit strings.
 */
data class AssetRule(
    /** Raw units; null = no per-transaction ceiling. */
    val perTxMax: String? = null,
    /** Raw units spendable per rolling window; null = no cap. */
    val periodCap: String? = null,
    /** Rolling window length in ms. REQUIRED when [periodCap] is set. */
    val windowMs: Long? = null,
    /**
     * Raw units; spends over this route to co-sign. `"-1"` = never require.
     *
     * **THIS is where a co-sign threshold belongs**, not on the policy as a
     * whole. Amounts are raw units, so a threshold only means anything next to
     * the asset whose decimals it is denominated in: `"1000000"` is 1 TRX (6dp)
     * AND 0.000000000001 ETH (18dp) at the same time. A single global threshold
     * compares one integer against every asset, so it can only ever be right
     * for one of them.
     */
    val coSignOver: String? = null,
    /** Allowed destinations. Null or empty = unrestricted. */
    val recipients: List<String>? = null,
)

/** An on-ledger spend policy, enforced by the money contracts. */
data class SpendPolicy(
    /** Per-asset caps, keyed `"<network>:<token>"` e.g. `"TRX-NILE:#native"`. */
    val rules: Map<String, AssetRule> = emptyMap(),
    /**
     * DEPRECATED, scale-ambiguous. Prefer [AssetRule.coSignOver]: a global
     * threshold compares one integer against every asset, so it can only be
     * right for a policy governing a single asset. Retained because policies
     * written against 0.2.0 carry it, and Varnir.CryptoTransfer still falls
     * back to it when the matched asset rule has no `coSignOver` of its own.
     * Raw units; `"-1"` = never require.
     */
    val coSignOver: String? = null,
    /** Recipient allowlist (identity or address). Null or empty = no restriction. */
    val recipients: List<String>? = null,
    /** True = only assets present in [rules] may be moved ([rules] doubles as the allowlist). */
    val assetsAllowlisted: Boolean? = null,
)

/** Everything needed to attach an authority to an identity. */
data class AddKeyOptions(
    /** The new key's public half. Compressed secp256k1 hex, or a tagged post-quantum key. */
    val publicKey: String,
    val role: KeyRole = KeyRole.PROPOSER,
    /** Optional assertion: must equal the type inferred from the key. */
    val type: String? = null,
    /** Off-ledger REST scopes, written into the key's restrictions. */
    val scopes: List<String>? = null,
    /**
     * On-ledger spend policy.
     *
     * A policy on an [KeyRole.OFFLEDGER] key is stored but **inert**: the money
     * contracts refuse off-ledger keys any fund movement regardless of policy.
     */
    val policy: SpendPolicy? = null,
    /**
     * [KeyRole.VERIFIER] and [KeyRole.DUAL] only: when approval becomes
     * required. `"0"` requires it for every send, `"-1"` never does.
     *
     * Setting this is what ARMS the control: until an identity carries a key
     * that can confirm, a proposer's send is not diverted - it simply fails.
     */
    val approvalThreshold: String? = null,
    /** Per-asset thresholds, keyed `"<network>.<token>"`. */
    val approvalThresholds: Map<String, String>? = null,
    /**
     * An absolute ISO 8601 instant this key stops being able to sign.
     *
     * A **deadline, not a TTL**, and it must carry an explicit zone. Null means
     * the key never expires.
     */
    val expire: String? = null,
)

/** The co-sign stake gate the money contracts enforce. */
private const val TREASURY_STAKE = 80

/** The legacy read-only stake. Emphatically not an owner. */
private const val READONLY_STAKE = 9000

/**
 * A key's role: label first, stake bands underneath as a fail-safe.
 *
 * Authorities attached before the label scheme carry no label, so a purely
 * label-driven derivation would report a legacy treasury (stake 80) or
 * read-only (stake 9000) key as a plain non-signing proposer - understating
 * what it can still do.
 */
fun LedgerKey.role(): KeyRole {
    // Exact 100, never >=: the contract writes the read role at stake 9000, so
    // a >= would call every read-only key the owner.
    if (stake == 100) return KeyRole.OWNER

    when (label) {
        "offledger" -> return KeyRole.OFFLEDGER
        "treasury" -> return KeyRole.DUAL
        "verifier" -> return KeyRole.VERIFIER
        "read" -> return KeyRole.READONLY
    }

    if (stake >= READONLY_STAKE) return KeyRole.READONLY
    // An unlabelled stake-80 key really can move funds, so it is reported DUAL
    // rather than VERIFIER - without a label nothing narrows it to confirm-only.
    if (stake >= TREASURY_STAKE) return KeyRole.DUAL
    return KeyRole.PROPOSER
}

/**
 * Whether a key could CONFIRM a treasury proposal.
 *
 * Keyed off role, not a bare stake comparison: a legacy read-only key still
 * carries stake 9000 (which is >= 80), and `Varnir.CryptoTransfer` refuses a
 * read-only or off-ledger key unconditionally BY ROLE before the confirm/void
 * branches are ever reached. A stake-only check would admit exactly that key -
 * which was reproduced live, as a scanner Confirm button that failed at the
 * contract.
 */
internal fun hasTreasuryAuthority(key: LedgerKey?): Boolean {
    if (key == null || key.stake < TREASURY_STAKE) return false
    val role = key.role()
    return role != KeyRole.READONLY && role != KeyRole.OFFLEDGER
}

/**
 * Attach an authority to this identity.
 *
 * Signed with the identity's own stake-100 key: `Varnir.Keys` reads `$i.owner`
 * and requires an owner signature on it, so the owner authorises its own key
 * changes and no other role can.
 *
 * Every guard here is **a convenience, not the enforcement** - the contract
 * re-checks all of it against the consensus clock and its own read of the
 * authorities.
 */
fun VarnirClient.addKey(options: AddKeyOptions): String {
    require(options.publicKey.isNotEmpty()) { "addKey: a public key is required." }
    if (options.role == KeyRole.OWNER) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: the owner role is the onboarding key and cannot be attached. " +
                "An identity has exactly one, created when it was onboarded.",
        )
    }

    // The authority the ledger stores carries the UNTAGGED public key and its
    // type separately, exactly like the onboard `$i` input - so a post-quantum
    // key added as an authority is verified with the right primitive later.
    val type = Keys.keyTypeOf(options.publicKey)
    val wireKey = Keys.onWirePublicKey(options.publicKey)

    if (options.type != null && options.type != type) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: type '${options.type}' does not match the key's actual type '$type'.",
        )
    }

    val add = JsonObject().put("public", wireKey).put("type", type)
    if (options.expire != null) {
        checkKeyExpire(options.expire, wireKey)
        add.put("expire", options.expire)
    }

    // Adding a key that is already attached REPLACES it. Only the owner key can
    // sign a key change, so the key signing this one is the owner's too.
    if (Keys.computeIdentity(wireKey) == identity || Keys.samePublicKey(ownKeyPair()?.publicKey, wireKey)) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: that is this identity's own stake-100 owner key. Adding it would " +
                "replace it with a lesser key, and nothing could re-key the identity again.",
        )
    }

    validatePolicy(options.policy)

    val input = JsonObject()
    when (options.role) {
        KeyRole.OFFLEDGER -> {
            refuseThreshold(options, "an offledger key")
            input.put("add", add)
            input.put("offledger", true)
            input.put("scopes", toJsonArray(options.scopes ?: emptyList()))
            attachRestrictions(input, options)
        }
        KeyRole.VERIFIER, KeyRole.DUAL -> {
            // ALWAYS a string: Varnir.Keys gates on the value's truthiness, so
            // a numeric 0 is silently ignored and leaves the identity ungated -
            // the exact opposite of what asking for a zero threshold means.
            setThreshold(input, options)
            // Same stake either way - both clear the same gate to confirm. The
            // LABEL is what separates confirming from confirming-and-raising.
            if (options.role == KeyRole.VERIFIER) input.put("verifyOnly", true)
            input.put("add", add)
            attachRestrictions(input, options)
        }
        KeyRole.READONLY -> {
            refuseThreshold(options, "a read-only key")
            input.put("read", true)
            input.put("add", add)
            attachRestrictions(input, options)
        }
        KeyRole.PROPOSER -> {
            refuseThreshold(
                options,
                "a proposer. The threshold is a property of the identity, " +
                    "set when a confirming key is added",
            )
            input.put("add", add)
            attachRestrictions(input, options)
        }
        KeyRole.OWNER -> error("unreachable - refused above")
    }

    return submitKeyChange(input)
}

private fun refuseThreshold(options: AddKeyOptions, what: String) {
    if (options.approvalThreshold == null && options.approvalThresholds == null) return
    throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "addKey: approvalThreshold applies to a key that can confirm " +
            "(verifier or dual), not $what.",
    )
}

private fun setThreshold(input: JsonObject, options: AddKeyOptions) {
    val perAsset = options.approvalThresholds
    if (perAsset != null) {
        val thresholds = JsonObject()
        for ((asset, value) in perAsset) thresholds.put(asset, value)
        input.put("treasury", thresholds)
        return
    }
    input.put("treasury", options.approvalThreshold ?: "0")
}

private fun validatePolicy(policy: SpendPolicy?) {
    for ((asset, rule) in policy?.rules ?: emptyMap()) {
        // `periodCap` without `windowMs` is a cap with no window to be a cap
        // OVER. The contract stores restrictions verbatim, so such a rule is
        // written on-ledger and then never rate-limits anything - a spend
        // policy that reads as enforcing and is not.
        if (rule.periodCap != null && rule.windowMs == null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "addKey: policy rule '$asset' sets periodCap without windowMs. A " +
                    "rolling-window cap needs its window length, or the rule is " +
                    "stored on-ledger and never limits anything.",
            )
        }
    }
}

private fun attachRestrictions(input: JsonObject, options: AddKeyOptions) {
    if (options.scopes == null && options.policy == null) return

    val restrictions = JsonObject().put("version", 1L)
    options.scopes?.let { restrictions.put("scopes", toJsonArray(it)) }
    options.policy?.let { restrictions.put("policy", toJson(it)) }
    input.put("restrictions", restrictions)
}

private fun toJsonArray(values: List<String>): JsonArray {
    val array = JsonArray()
    for (value in values) array.add(value)
    return array
}

private fun toJson(policy: SpendPolicy): JsonObject {
    val rules = JsonObject()
    for ((asset, rule) in policy.rules) {
        val entry = JsonObject()
        rule.perTxMax?.let { entry.put("perTxMax", it) }
        rule.periodCap?.let { entry.put("periodCap", it) }
        rule.windowMs?.let { entry.put("windowMs", it) }
        rule.coSignOver?.let { entry.put("coSignOver", it) }
        rule.recipients?.let { entry.put("recipients", toJsonArray(it)) }
        rules.put(asset, entry)
    }
    // `version`, then the optional top-level fields, in the reference's order
    // (the order is the signed message). An empty `rules` is left out.
    val out = JsonObject().put("version", 1L)
    policy.coSignOver?.let { out.put("coSignOver", it) }
    if (policy.rules.isNotEmpty()) out.put("rules", rules)
    policy.recipients?.let { out.put("recipients", toJsonArray(it)) }
    policy.assetsAllowlisted?.let { out.put("assetsAllowlisted", it) }
    return out
}

/** Client-side fail-fast for [AddKeyOptions.expire], mirroring `Varnir.Keys`. */
private fun VarnirClient.checkKeyExpire(expire: String, wireKey: String) {
    // An instant with no zone parses as the READER's local time, so two nodes
    // in different timezones would lapse the key at different moments and vote
    // differently on one signature - a consensus split on a timer, not a
    // display quirk.
    val at = parseZonedInstant(expire) ?: throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "addKey: expire '$expire' must be an absolute ISO 8601 instant with an " +
            "explicit zone, e.g. '2030-01-01T00:00:00Z'. It is a deadline, not a " +
            "TTL, and a zone-less value would be read as each node's own local time.",
    )

    // Wall clock here, consensus clock in the contract. A key dated within the
    // gap between the two is refused by whichever notices first, which is the
    // right outcome either way - it could never sign anything.
    if (!at.isAfter(Instant.now())) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: expire '$expire' is already in the past. A key that expires " +
                "on arrival can never sign anything.",
        )
    }

    // The owner key. Recomputing the identity from the key is the precise test
    // for the stake-100 authority - an identity IS sha256(publicKey +
    // "identity") of its onboarding key - and needs no network read.
    if (Keys.computeIdentity(wireKey) == identity) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: that is this identity's own stake-100 owner key, which cannot " +
                "be given an expiry. Re-keying is owner-signed, so once the owner " +
                "key lapsed nothing could ever re-key the identity.",
        )
    }

    // The lockout invariant: at least one authority must keep NO `expire` field
    // at all.
    val keys = try {
        listLedgerKeys()
    } catch (_: VarnirException) {
        // A gateway that could not answer is not evidence of a lockout. The
        // contract makes this same check against its own authoritative read, so
        // deferring to it is safe; refusing here on a failed read would break
        // legitimate calls whenever a node is having a bad day.
        return
    }

    // Likewise: an empty list is a read that told us nothing (every onboarded
    // identity has at least its owner authority), not an identity with no keys.
    if (keys.isEmpty()) return

    // An add whose key is already attached REPLACES that authority -
    // Activeledger dedupes by key hash - so the surviving authorities are the
    // only place a permanent key can come from. PERMANENT means `expire` is
    // absent entirely; a far-future expiry does not count.
    val surviving = keys.filterNot { Keys.samePublicKey(it.publicKey, wireKey) }
    if (surviving.none { it.expire == null }) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "addKey: this is the only key on '$identity' with no expiry, so giving " +
                "it one would leave every authority expiring and lock the identity " +
                "out on a timer. At least one key must have no expiry at all - a " +
                "far-future date does not count.",
        )
    }
}

/** An instant that carries its own zone, or null. */
private fun parseZonedInstant(value: String): Instant? = try {
    OffsetDateTime.parse(value).toInstant()
} catch (_: DateTimeParseException) {
    try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        null
    }
}

/**
 * Remove an added key, and its restrictions, from this identity.
 *
 * The owner's own key cannot be removed, and the contract says so BY DOING
 * NOTHING rather than by rejecting: `Varnir.Keys`' remove branch only matches
 * authorities with stake != 100, so passing the owner key deletes no authority
 * and the transaction still RESOLVES. Without this guard removeKey hands back a
 * real umid for a transaction that changed no state, and the caller believes
 * the owner key is gone.
 */
fun VarnirClient.removeKey(publicKey: String): String {
    val wireKey = Keys.onWirePublicKey(publicKey)

    if (Keys.computeIdentity(wireKey) == identity) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "removeKey: that is this identity's own stake-100 owner key, which " +
                "Varnir.Keys will not remove - the transaction would resolve without " +
                "changing anything. An identity cannot remove the key that owns it.",
        )
    }

    return submitKeyChange(JsonObject().put("remove", wireKey))
}

/**
 * Change when approval is required, leaving the treasury key itself alone.
 *
 * `"-1"` is the way to suspend approval without removing the key: the key keeps
 * its authority, so it can be armed again with one call rather than
 * re-provisioned.
 */
fun VarnirClient.setApprovalThreshold(threshold: String): String =
    submitKeyChange(JsonObject().put("treasury", threshold))

/** Per-asset form of [setApprovalThreshold]. */
fun VarnirClient.setApprovalThresholds(thresholds: Map<String, String>): String {
    val perAsset = JsonObject()
    for ((asset, value) in thresholds) perAsset.put(asset, value)
    return submitKeyChange(JsonObject().put("treasury", perAsset))
}

private fun VarnirClient.submitKeyChange(input: JsonObject): String {
    val tx = Transactions.keyChange(identity, input, config.contractRef("keys"), config.namespace)
    val response = submit(tx, identity)

    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the ledger accepted the key change but returned no transaction id to track it by.",
    )
}

// -- treasury -----------------------------------------------------------------

/**
 * Every proposal on this identity still waiting for a co-signature.
 *
 * The identity's summary is a list of what was raised; the proposal stream is
 * the truth. A confirmation or void that landed but could not clear the summary
 * would otherwise show up here forever as work to do.
 */
fun VarnirClient.listPendingApprovals(): List<PendingApproval> {
    val stream = getIdentityStream()

    return Json.obj(stream, "pendingTreasury").entrySet().mapNotNull { (id, summary) ->
        val proposal = getTransferProposal(id)
        if (proposal == null || proposal.isSettled) return@mapNotNull null

        PendingApproval(
            id = id,
            umid = Json.str(summary, "umid") ?: "",
            network = Json.str(summary, "network"),
            token = Json.str(summary, "token"),
            amount = Json.str(summary, "amount"),
            to = Json.str(summary, "to"),
            at = Json.str(summary, "at"),
            // Off the proposal stream, the authority on the terms - not the
            // identity's own summary - so this is not a second read.
            expiresAt = proposal.expiresAt,
            isExpired = proposal.isExpired,
        )
    }
}

/**
 * Confirm a held proposal, releasing the payment.
 *
 * **Confirming SKIPS the spending-policy check** - the policy was evaluated
 * when the proposal was raised. That is why a proposal expires, and why an
 * undated one is treated as already expired.
 */
fun VarnirClient.confirmTransfer(proposalId: String): String =
    resolveProposal(proposalId, "confirm")

/**
 * Void a held proposal, so it can never be confirmed.
 *
 * Needs either the key that raised it or a key with treasury authority.
 * Single-use, the same as confirming.
 */
fun VarnirClient.voidTransfer(proposalId: String): String =
    resolveProposal(proposalId, "void")

private fun VarnirClient.resolveProposal(proposalId: String, entry: String): String {
    val key = requireKey("${entry}Transfer")

    val proposal = getTransferProposal(proposalId) ?: throw VarnirException(
        VarnirErrorCode.NOT_FOUND, "$proposalId is not a treasury proposal on this network."
    )
    if (proposal.approvedBy != null) {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED,
            "Proposal $proposalId was already confirmed by ${proposal.approvedBy}.",
        )
    }
    if (proposal.voidedBy != null) {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED,
            "Proposal $proposalId was already voided by ${proposal.voidedBy}. " +
                "Voiding is single-use, the same as confirming.",
        )
    }

    // MUST use the on-wire, UNTAGGED public key: for a post-quantum key the
    // held form carries the SDK's own `<type>:<base64>` tag, but the ledger's
    // authorities and the contract's own proposedBy both work off the untagged
    // value.
    val ownWireKey = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(key))
    val ownKeyHash = keyHashHex(ownWireKey)

    val ownKey = listLedgerKeys().firstOrNull { Keys.samePublicKey(it.publicKey, ownWireKey) }
    val authorised = hasTreasuryAuthority(ownKey)
    val describe = ownKey?.let { "has role '${it.role()}' at stake ${it.stake}." }
        ?: "is not attached to this identity at all."

    if (entry == "void") {
        val isProposer = proposal.proposedBy != null && proposal.proposedBy == ownKeyHash
        if (!isProposer && !authorised) {
            throw VarnirException(
                VarnirErrorCode.NOT_OWNER,
                "This key cannot void proposal $proposalId: voiding needs either the " +
                    "key that raised it or a key with treasury authority (stake >= 80, " +
                    "excluding read-only and off-ledger), and this key $describe",
            )
        }
    } else if (!authorised) {
        throw VarnirException(
            VarnirErrorCode.NOT_OWNER,
            "This key cannot confirm proposal $proposalId: confirming needs treasury " +
                "authority (stake >= 80, excluding read-only and off-ledger), and this " +
                "key $describe",
        )
    }

    val tx = if (entry == "void") {
        JsonObject()
            .put("\$contract", config.contractRef("cryptoTransfer"))
            .put("\$namespace", config.namespace)
            .put("\$entry", "void")
            .put("\$i", JsonObject().put("owner", JsonObject().put("\$stream", identity)))
            // Named on $o.proposal, NOT $o.approved - the contract branches on
            // WHICH output key carries the stream.
            .put("\$o", JsonObject().put("proposal", JsonObject().put("\$stream", proposalId)))
            .put("\$r", JsonObject())
    } else {
        // A transfer raised before the ledger stored its recipient has nobody
        // to credit; the contract refuses it in the vote with this same message.
        if (proposal.entry == "transfer" && proposal.recipient == null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "Proposal $proposalId: proposal predates recipient storage; void and resubmit.",
            )
        }
        // A payinvoice proposal is confirmed by naming its own recipient, invoice and wallet again; the ledger refuses
        // it with this same message when it recorded none of them.
        if (proposal.entry == "payinvoice" && (proposal.recipient == null || proposal.invoice == null)) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "Proposal $proposalId: PayInvoice - the proposal does not record its invoice; void it and pay again.",
            )
        }
        // The reference's shape (requests.json confirmTransfer.heldTransfer):
        // $entry "sign" and the stored terms restated on $i.owner - the
        // contract overwrites all of them from the proposal. An on-ledger
        // transfer also names its stored recipient stream on $o.to: only a
        // stream the transaction names is loaded for writing, and the contract
        // refuses any other one.
        val owner = JsonObject().put("\$stream", identity)
        for (term in listOf("network", "token", "amount", "to")) {
            Json.str(proposal.request, term)?.let { owner.put(term, it) }
        }
        val outputs = JsonObject().put("approved", JsonObject().put("\$stream", proposalId))
        proposal.recipient?.let { outputs.put("to", JsonObject().put("\$stream", it.stream)) }
        // R2: a proposal holding its tenancy fee in escrow names that shard,
        // which the confirm pays; the ledger refuses a confirm without it.
        proposal.tenantFeeShard?.let { outputs.put("tenant", JsonObject().put("\$stream", it)) }
        // A payinvoice proposal (M-B) is paid on the ledger: no L1 wallet. The confirm names the invoice and its
        // wallet as stored and, for a tenancy invoice, the creator's shard as $o.invoiceTenant, worked out now from
        // the agreed node read (the ledger re-runs every invoice check at the confirm).
        if (proposal.entry == "payinvoice") {
            val invoice = proposal.invoice!!
            val invoiceTenant = confirmInvoiceTenant(invoice.id)
            outputs.put("invoice", JsonObject().put("\$stream", invoice.id))
            outputs.put("wallet", JsonObject().put("\$stream", invoice.wallet))
            invoiceTenant?.let { outputs.put("invoiceTenant", JsonObject().put("\$stream", it)) }
        }
        JsonObject()
            .put("\$contract", config.contractRef("cryptoTransfer"))
            .put("\$namespace", config.namespace)
            .put("\$entry", "sign")
            .put("\$i", JsonObject().put("owner", owner))
            .put("\$o", outputs)
            .put("\$r", JsonObject())
    }
    Transactions.stampExpiry(tx)

    val response = submit(tx, identity)
    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the ledger accepted the $entry but returned no transaction id to track it by.",
    )
}

/**
 * The hash the ledger identifies an authority by.
 *
 * `internal`, not file-private: [VarnirClient.listLedgerKeys] falls back to
 * this same computation for an authority with no `hash` field of its own, and
 * the two must never disagree about which restrictions key an authority
 * resolves to.
 */
internal fun keyHashHex(publicKey: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(publicKey.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Poll for proposals awaiting a co-signature, calling [onPending] for each one
 * not already reported. Returns when [shouldContinue] answers false.
 *
 * Polling, not a live subscription - deliberately, and the shape is the point.
 * An approver is usually an automated process that can neither host a callback
 * URL nor be relied on to hold a connection open, and the identity stream is
 * consensus state rather than a cache, so asking it is the one approach that
 * always works.
 *
 * A read that fails is skipped rather than ending the watch: a gateway having a
 * bad minute is not a reason to stop watching for payments awaiting approval.
 */
@JvmOverloads
fun VarnirClient.watchPendingApprovals(
    onPending: (PendingApproval) -> Unit,
    intervalMs: Long = 15_000,
    shouldContinue: () -> Boolean = { true },
) {
    val seen = mutableSetOf<String>()

    while (shouldContinue()) {
        try {
            for (approval in listPendingApprovals()) {
                if (seen.add(approval.id)) onPending(approval)
            }
        } catch (_: VarnirException) {
            // A failed read is not a reason to stop watching.
        }

        try {
            Thread.sleep(intervalMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
    }
}
