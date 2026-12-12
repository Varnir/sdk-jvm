package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonArray
import io.activeledger.sdk.json.JsonObject

// The new-recipient withdrawal hold (the new-recipient hold design): the
// holdrelease / holdcancel / holdconfig / holdlearn entries of
// Varnir.CryptoTransfer, signed by this identity: `$i.owner` first, the
// acted-on hold stream on `$o.hold`, `$r` last, like `void`. The contract is
// inert until its kill switch (contract data newAddressHold.enabled) is on.
//
// NOT PINNED (no shared vector sees these; transcribed from varnir-client.ts and
// covered by HoldBehaviourTest instead):
//  - The client's memory of holds (VarnirClient.knownHolds): a send that reports
//    a hold remembers it by umid, so a later waitForTransfer(umid) given only the
//    string still refuses with WITHDRAWAL_HELD. speedUpTransfer (on release),
//    waitForTransfer (on seeing it released) and cancelHeldTransfer forget it;
//    it is bounded by age (HOLD_MS) and a 1,000-entry cap. results.json passes
//    the hold explicitly.
//  - speedUpTransfer on an l2 hold reads the hold stream TWICE (the active check,
//    then `to` for `$o.recipient`); requests.json deduplicates and shows one read.
//  - The owner-key gate (signsWithOwnerKey): true without a read when the key
//    hashes to the identity, otherwise listLedgerKeys and stake == 100. The
//    vectors only exercise the read path (their key does not hash to {identity}).
//  - setWithdrawalHold(true).effectiveAt is the submit time; setWithdrawalHold(false)
//    has a last fallback, submit time + 24 h, when both `$responses` and the
//    read-back fail.
//  - learnKnownAddresses validation: each id 64 hex, lower-cased, de-duplicated in
//    order, at least one id in total, VALIDATION otherwise.

/** What [speedUpTransfer] reports: the transaction, and whether the hold was released. */
data class SpeedUpResult(
    val umid: String,
    /** False when the code was wrong (counted on the ledger) - not an error. */
    val released: Boolean,
    /** Wrong codes left before speed-up locks for good. */
    val attemptsLeft: Int,
)

/** What [setWithdrawalHold] reports: the transaction, and when the change takes effect (ISO). */
data class WithdrawalHoldChange(val umid: String, val effectiveAt: String)

/** What [learnKnownAddresses] reports: the last batch's umid, every batch's umid, and how many recipients were learned. */
data class LearnedAddresses(val umid: String, val umids: List<String>, val added: Int)

/**
 * One stream's document off the gateways, or null for a not-found/error body.
 * Unlike [VarnirClient.readStreamDoc] a gateway outage propagates (it is not a
 * "not found"), as the reference's `readStreamDoc` does.
 */
internal fun VarnirClient.readStreamDocOrThrow(streamId: String): GsonObject? {
    require(!streamId.contains(":volatile")) {
        "refusing to read a :volatile stream - those carry key material"
    }
    val document = transport.gatewayGet(config.gateways, "/console/stream/${encodeSegment(streamId)}")
    if (!document.isJsonObject) return null
    val obj = document.asJsonObject
    if (obj.get("notFound")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true) return null
    if (obj.get("error")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString } == true) return null
    return obj
}

/**
 * Whether this client's ledger key is the identity's OWNER key (stake 100). An
 * owner key hashes to its identity ([Keys.computeIdentity]), which answers
 * without a read; otherwise the authority list is checked, for an owner key
 * that does not hash to the id.
 */
internal fun VarnirClient.signsWithOwnerKey(action: String): Boolean {
    requireKey(action)
    val own = ownKeyPair() ?: return false
    try {
        if (Keys.computeIdentity(own.publicKey) == identity.lowercase()) return true
    } catch (_: Exception) {
        // Not hashable as a key: fall through to the authority list.
    }
    val keys = try {
        listLedgerKeys()
    } catch (_: Exception) {
        emptyList()
    }
    return keys.firstOrNull { Keys.samePublicKey(it.publicKey, own.publicKey) }?.stake == 100
}

/** Signs and submits one hold entry against Varnir.CryptoTransfer as this identity; returns the response. */
/**
 * Signs and submits one hold entry. [entryTenant]: the entry writes a tenant's shard (a release
 * naming `$o.tenant`), so it enters at that tenant family's node like every tenant write.
 */
private fun VarnirClient.submitHoldTx(
    entry: String,
    action: String,
    input: JsonObject,
    output: JsonObject?,
    entryTenant: String? = null,
): GsonObject {
    val tx = JsonObject()
        .put("\$contract", config.contractRef("cryptoTransfer"))
        .put("\$namespace", config.namespace)
        .put("\$entry", entry)
        .put("\$i", input)
    if (output != null) tx.put("\$o", output)
    // `$r` last, empty: nothing is read through it, and the shape matches `void`.
    tx.put("\$r", JsonObject())
    Transactions.stampExpiry(tx)
    val response = submit(tx, identity, entryLabel = entryTenant?.let { EntryNode.tenantEntryLabel(it) })
    if (Json.str(response, "\$umid") == null) {
        throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "The ledger accepted the $action but returned no transaction id to track it by.",
        )
    }
    return response
}

/**
 * Reads a held payment by its hold id ([TransferHold.id]), or null when that
 * stream carries no hold. [TransferHold.state] is `RELEASED` once `until` has
 * passed, even though the ledger's own record still says held.
 */
fun VarnirClient.getTransferHold(id: String): TransferHold? {
    val doc = readStreamDocOrThrow(id) ?: return null
    // The `hold` block on an `l1.presign` / `l2.hold` stream.
    val hold = doc.get("hold")
    if (hold == null || hold.isJsonNull) return null
    return WithdrawalHolds.parseTransferHold(hold, id, WithdrawalHolds.holdKindOfDoc(doc))
}

/** Reads a hold for an action on it, refusing a missing or finished one with a typed error before anything is signed. */
private fun VarnirClient.requireActiveHold(holdId: String, action: String): TransferHold {
    val hold = getTransferHold(holdId)
        ?: throw VarnirException(VarnirErrorCode.NOT_FOUND, "$holdId is not a held payment on this network.")
    if (hold.state != TransferHoldState.HELD) {
        throw VarnirException(
            VarnirErrorCode.HOLD_NOT_ACTIVE,
            "$action: hold $holdId is no longer active - it was ${if (hold.state == TransferHoldState.CANCELLED) "cancelled" else "released"}.",
        )
    }
    return hold
}

/** One remembered hold and when it was remembered (ms since the epoch). */
internal class KnownHold(val hold: TransferHold, val at: Long)

/** The most holds a client remembers at once; past it the oldest goes first. */
internal const val KNOWN_HOLDS_CAP = 1_000

/** Remembers a hold a send reported, by its umid, as the newest entry. */
internal fun VarnirClient.rememberHold(umid: String, hold: TransferHold, now: Long = System.currentTimeMillis()) {
    synchronized(knownHolds) {
        // Lazily, from the oldest: an entry older than a hold lasts names a hold that has ended by itself.
        while (knownHolds.isNotEmpty()) {
            val (oldUmid, entry) = knownHolds.entries.first()
            if (now - entry.at < WithdrawalHolds.HOLD_MS) break
            forgetUmidLocked(oldUmid)
        }
        forgetUmidLocked(umid) // re-inserted at the end, as the newest
        knownHolds[umid] = KnownHold(hold, now)
        knownHoldUmids[hold.id] = umid
        while (knownHolds.size > KNOWN_HOLDS_CAP) forgetUmidLocked(knownHolds.keys.first())
    }
}

/** The hold remembered for [umid], if any. */
internal fun VarnirClient.knownHold(umid: String): TransferHold? = synchronized(knownHolds) { knownHolds[umid]?.hold }

/** Caller holds `synchronized(knownHolds)`. */
private fun VarnirClient.forgetUmidLocked(umid: String) {
    val entry = knownHolds.remove(umid) ?: return
    if (knownHoldUmids[entry.hold.id] == umid) knownHoldUmids.remove(entry.hold.id)
}

internal fun VarnirClient.forgetHold(holdId: String) {
    synchronized(knownHolds) {
        knownHoldUmids[holdId]?.let { forgetUmidLocked(it) }
    }
}

/**
 * Releases a held payment now, with the speed-up code from the hold email.
 * Needs the identity's OWNER key (stake 100) - an agent or treasury key is
 * refused ([VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED]), so a stolen key without
 * the mailbox, or the mailbox without the key, cannot release it.
 *
 * A wrong code is not an error: the ledger counts it, and this returns
 * `released = false` with the attempts left. At 0 speed-up is locked and the
 * hold runs its full 24 hours ([VarnirErrorCode.HOLD_SPEEDUP_LOCKED] on the
 * next try). A code that is not even the right shape (16 characters, no
 * 0/1/I/L/O) is refused here with [VarnirErrorCode.HOLD_CODE_INVALID] and
 * costs no attempt.
 */
fun VarnirClient.speedUpTransfer(holdId: String, code: String): SpeedUpResult {
    if (!WithdrawalHolds.isPlausibleCode(code)) {
        throw VarnirException(
            VarnirErrorCode.HOLD_CODE_INVALID,
            "That is not a speed-up code: it is 16 letters and digits (no 0, 1, I, L or O), exactly as in the hold email. " +
                "Nothing was sent, so no attempt was used.",
        )
    }
    if (!signsWithOwnerKey("speedUpTransfer")) {
        throw VarnirException(
            VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED,
            "Speeding up a held payment needs the identity's owner key (stake 100) as well as the code. " +
                "This client signs with another key. Wait for the hold to end, or use the owner key.",
        )
    }
    val hold = requireActiveHold(holdId, "speedUpTransfer")
    if (hold.attemptsLeft <= 0) {
        throw VarnirException(
            VarnirErrorCode.HOLD_SPEEDUP_LOCKED,
            "Speed-up is locked for hold $holdId after too many wrong codes. " +
                "It will be released at ${hold.until}, or can still be cancelled.",
        )
    }
    // A ledger hold credits its recipient on release, so the contract needs
    // that identity as an output ($o.recipient) - read off the hold stream.
    var recipient: String? = null
    // Decision D3: a hold still holding the payer's tenancy fee (`tenantFee`, state "held") pays it
    // to the payer's shard on release, so the release names that shard as `$o.tenant` and enters at
    // that tenancy family's node (the parent's for a sub-tenancy, read from the shard's copy).
    var feeShard: String? = null
    var entryTenant: String? = null
    if (hold.kind == "l2") {
        val doc = readStreamDocOrThrow(holdId)
        val tf = Json.obj(doc, "tenantFee")
        val hex64 = Regex("^[0-9a-f]{64}$")
        val tfShard = Json.str(tf, "shard")
        val tfTenant = Json.str(tf, "tenantId")
        if (Json.str(tf, "state") == "held" && tfShard != null && hex64.matches(tfShard) && tfTenant != null && hex64.matches(tfTenant)) {
            feeShard = tfShard
            val parent = try {
                Json.str(Json.obj(readStreamDocOrThrow(tfShard), "copy"), "parentId")
            } catch (_: Exception) {
                null
            }
            entryTenant = if (parent != null && Regex("^[0-9a-fA-F]{64}$").matches(parent)) parent.lowercase() else tfTenant
        }
        // A held payment of an invoice (payinvoice) is released with the invoice's streams as
        // outputs ($o.wallet, $o.invoice, $o.invoiceTenant); this call does not name them, so
        // refuse before an attempt is spent.
        if (WithdrawalHolds.heldInvoiceWallet(doc) != null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "Hold $holdId is a payment of an invoice, and speedUpTransfer cannot release one. " +
                    "Nothing was sent, so no attempt was used. Wait for the hold to end, or cancel it with cancelHeldTransfer.",
            )
        }
        recipient = doc?.let { Json.str(it, "to") }
        if (recipient == null) {
            throw VarnirException(VarnirErrorCode.NOT_FOUND, "Hold $holdId does not name its recipient.")
        }
    }

    val output = JsonObject().put("hold", JsonObject().put("\$stream", holdId))
    if (recipient != null) output.put("recipient", JsonObject().put("\$stream", recipient))
    if (recipient != null && feeShard != null) output.put("tenant", JsonObject().put("\$stream", feeShard))
    val response = submitHoldTx(
        "holdrelease", "speedUpTransfer",
        // The code rides on `$i.owner.code`, normalised the way Varnir.Recovery
        // normalises a guardian code (the contract normalises again).
        JsonObject().put(
            "owner",
            JsonObject().put("\$stream", identity).put("code", WithdrawalHolds.normaliseCode(code)),
        ),
        output,
        entryTenant,
    )
    val umid = Json.str(response, "\$umid")!!

    // The outcome from `$responses` (the contract returns `{hold}` with the new
    // state and failedAttempts, a wrong code included); otherwise read the hold back.
    val after = WithdrawalHolds.holdFromResponses(response.get("\$responses"), hold.kind)
        ?: try {
            getTransferHold(holdId)
        } catch (_: Exception) {
            null
        }
    if (after != null && after.id == holdId) {
        if (after.state == TransferHoldState.RELEASED_EARLY || after.state == TransferHoldState.RELEASED) {
            forgetHold(holdId)
            return SpeedUpResult(umid, true, after.attemptsLeft)
        }
        return SpeedUpResult(umid, false, after.attemptsLeft)
    }
    // The read-back failed: the attempt is on the ledger either way. Report it
    // as not released and assume one attempt was used.
    return SpeedUpResult(umid, false, maxOf(0, hold.attemptsLeft - 1))
}

/**
 * Cancels a held payment: the amount (and a native withdrawal's gas hold) goes
 * back to this identity's balance and nothing is sent. Any key of the identity
 * that can move funds may cancel (not a read-only or off-ledger key) -
 * cancelling can only ever return money to its owner. Returns the umid.
 */
fun VarnirClient.cancelHeldTransfer(holdId: String): String {
    requireKey("cancelHeldTransfer")
    val hold = requireActiveHold(holdId, "cancelHeldTransfer")
    // `$o.hold`, as for holdrelease. The refund goes to `$i.owner`. A held ledger
    // payment of an invoice (payinvoice) also names the invoice's wallet as
    // `$o.wallet`, read off the hold stream: the contract requires it so the
    // reservation is cleared. Not yet proven live.
    val output = JsonObject().put("hold", JsonObject().put("\$stream", holdId))
    if (hold.kind == "l2") {
        WithdrawalHolds.heldInvoiceWallet(readStreamDocOrThrow(holdId))?.let {
            output.put("wallet", JsonObject().put("\$stream", it))
        }
    }
    val response = submitHoldTx(
        "holdcancel", "cancelHeldTransfer",
        // No amount/network/token/to - a cancel carries none, like void.
        JsonObject().put("owner", JsonObject().put("\$stream", identity)),
        output,
    )
    forgetHold(holdId)
    return Json.str(response, "\$umid")!!
}

/**
 * This identity's new-recipient protection setting, off its own stream: whether
 * it is on now, a pending turn-off, and the recipients it already counts as known.
 */
fun VarnirClient.getWithdrawalHoldSetting(): WithdrawalHoldSetting {
    val stream = requireStreamDoc(
        getIdentityStream(), "getWithdrawalHoldSetting: the stream state for '$identity'",
    )
    return WithdrawalHolds.readWithdrawalHoldSetting(stream)
}

/**
 * Turns new-recipient protection on or off, and says when that takes effect.
 * It is off until the owner turns it on. On takes effect at once, with any
 * fund-authority key (and cancels a pending turn-off). Off needs the OWNER key
 * and takes effect 24 hours later, with an email to the owner - so a stolen key
 * cannot switch it off and empty the wallet in the same minute.
 */
fun VarnirClient.setWithdrawalHold(enabled: Boolean): WithdrawalHoldChange {
    if (!enabled && !signsWithOwnerKey("setWithdrawalHold")) {
        throw VarnirException(
            VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED,
            "Turning new-recipient protection off needs the identity's owner key (stake 100). This client signs with another key.",
        )
    }
    val submittedAt = System.currentTimeMillis()
    val response = submitHoldTx(
        "holdconfig", "setWithdrawalHold",
        // `$i.owner.enabled` (a boolean; the contract refuses anything else).
        JsonObject().put("owner", JsonObject().put("\$stream", identity).put("enabled", enabled)),
        null,
    )
    val umid = Json.str(response, "\$umid")!!
    if (enabled) return WithdrawalHoldChange(umid, WithdrawalHolds.isoMillis(submittedAt))

    // The pending turn-off's time, from `$responses` (the contract returns
    // `{withdrawHold: {enabled, disableAt}, effectiveAt}`), else read back off
    // the identity stream, else estimated from the 24-hour delay.
    disableAtFromResponses(response.get("\$responses"))?.let { return WithdrawalHoldChange(umid, it) }
    val setting = try {
        getWithdrawalHoldSetting()
    } catch (_: Exception) {
        null
    }
    return WithdrawalHoldChange(
        umid,
        setting?.disableAt ?: WithdrawalHolds.isoMillis(submittedAt + WithdrawalHolds.DISABLE_DELAY_MS),
    )
}

private val HEX_ID = Regex("^[0-9a-fA-F]{64}$")

/**
 * Teaches the protection the recipients this identity has already paid, so
 * paying them again is not held. Pass the `l1.sign` stream ids of past
 * successful withdrawals, and optionally the umids of past ledger transfers
 * ([ledgerTransferUmids]). The ledger checks each one itself - that it was this
 * identity's, and that it succeeded - so a wrong or foreign id is skipped,
 * never trusted. Sent in batches of 20. `added` is how many new recipients were
 * learned.
 */
@JvmOverloads
fun VarnirClient.learnKnownAddresses(
    signStreamIds: List<String>,
    ledgerTransferUmids: List<String> = emptyList(),
): LearnedAddresses {
    fun clean(ids: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (id in ids) {
            if (!HEX_ID.matches(id)) {
                throw VarnirException(VarnirErrorCode.VALIDATION, "learnKnownAddresses: \"$id\" is not a 64-character hex id.")
            }
            val lower = id.lowercase()
            if (lower !in out) out.add(lower)
        }
        return out
    }

    val signs = clean(signStreamIds)
    val umidsIn = clean(ledgerTransferUmids)
    if (signs.size + umidsIn.size == 0) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "learnKnownAddresses: pass at least one id.")
    }
    requireKey("learnKnownAddresses")

    val before = try {
        getWithdrawalHoldSetting()
    } catch (_: Exception) {
        null
    }
    val items = signs.map { "sign" to it } + umidsIn.map { "umid" to it }
    val umids = mutableListOf<String>()
    var reported = 0
    var allReported = true
    for (i in items.indices step WithdrawalHolds.LEARN_BATCH) {
        val batch = items.subList(i, minOf(i + WithdrawalHolds.LEARN_BATCH, items.size))
        val batchUmids = batch.filter { it.first == "umid" }.map { it.second }
        val reads = JsonObject()
        // `$r.sign<N>` for l1.sign streams: the contract reads every `$r`
        // label matching /^sign\d+$/, up to 20 items together with `umids`.
        batch.filter { it.first == "sign" }.forEachIndexed { n, item -> reads.put("sign$n", item.second) }

        val owner = JsonObject().put("\$stream", identity)
        if (batchUmids.isNotEmpty()) {
            // Past ledger transfers named by umid: the contract reads each
            // `${umid}:umid` document and skips any that raised a proposal or
            // was held and not released. Absent when there are none.
            val array = JsonArray()
            for (umid in batchUmids) array.add(umid)
            owner.put("umids", array)
        }

        // `$r` is the learn batch's own streams here, not the empty `$r` the other hold entries carry.
        val tx = JsonObject()
            .put("\$contract", config.contractRef("cryptoTransfer"))
            .put("\$namespace", config.namespace)
            .put("\$entry", "holdlearn")
            .put("\$i", JsonObject().put("owner", owner))
            .put("\$r", reads)
        Transactions.stampExpiry(tx)
        val response = submit(tx, identity)
        val umid = Json.str(response, "\$umid") ?: throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "The ledger accepted the learnKnownAddresses but returned no transaction id to track it by.",
        )
        umids.add(umid)
        val added = addedFromResponses(response.get("\$responses"))
        if (added == null) allReported = false else reported += added
    }
    var added = reported
    if (!allReported) {
        val after = try {
            getWithdrawalHoldSetting()
        } catch (_: Exception) {
            null
        }
        added = if (before != null && after != null) maxOf(0, after.known.size - before.known.size) else reported
    }
    return LearnedAddresses(umids.last(), umids, added)
}

/** holdlearn's `returnToRemote` - an `{added: n}` object among `$responses`. Null when absent. */
private fun addedFromResponses(responses: JsonElement?): Int? {
    if (responses == null || !responses.isJsonArray) return null
    for (r in responses.asJsonArray) {
        if (!r.isJsonObject) continue
        val added = r.asJsonObject.get("added")
        if (added != null && added.isJsonPrimitive && added.asJsonPrimitive.isNumber) return added.asInt
    }
    return null
}

/** holdconfig's `returnToRemote` - `{withdrawHold: {enabled, disableAt?}, effectiveAt}`. Null when absent. */
private fun disableAtFromResponses(responses: JsonElement?): String? {
    if (responses == null || !responses.isJsonArray) return null
    for (r in responses.asJsonArray) {
        if (!r.isJsonObject) continue
        val record = r.asJsonObject
        val value = record.get("effectiveAt")?.takeIf { !it.isJsonNull }
            ?: Json.obj(record, "withdrawHold").get("disableAt")
        if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString &&
            WithdrawalHolds.parseIso(value.asString) != null
        ) return value.asString
    }
    return null
}
