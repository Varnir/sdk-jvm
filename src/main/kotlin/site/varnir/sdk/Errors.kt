package site.varnir.sdk

/**
 * The error taxonomy: stable codes, ported from `chain-client`'s `errors.ts`.
 *
 * See the SDK core contract, section 6.
 *
 * **The codes are the portable contract; the English strings are not.** The
 * ledger rejects with prose, and that prose is matched here exactly once so
 * callers in any language branch on [VarnirErrorCode] rather than on text. A
 * caller that regex-matches a message has written code that breaks the moment
 * someone improves the wording.
 *
 * **Branch order is load-bearing.** Several messages would match more than one
 * rule, so the first match wins by design and the sequence below is copied from
 * the reference deliberately. Reordering it is a behaviour change, not a
 * tidy-up, and the shared vectors pin it.
 */
enum class VarnirErrorCode {
    INSUFFICIENT_BALANCE,
    NOT_OWNER,
    ALREADY_SETTLED,
    EXPIRED,
    TREASURY_GATED,
    CONTRACT_REJECTED,
    NOT_FOUND,
    VALIDATION,
    NODE_UNREACHABLE,
    POLICY_PER_TX_EXCEEDED,
    POLICY_ASSET_DENIED,
    POLICY_RECIPIENT_DENIED,
    POLICY_PERIOD_CAP_EXCEEDED,
    POLICY_COSIGN_REQUIRED,
    SCOPE_DENIED,

    /**
     * An identical payment (same sender, asset, raw amount, recipient and
     * ref) committed within the last 10 minutes. Not blindly retryable:
     * resend with `repeat: true` (owner key only) or a different ref. See
     * [VarnirException.priorUmid] and [VarnirException.priorAt].
     */
    REPEAT_PAYMENT,

    /**
     * The transaction COMMITTED ([VarnirException.committedUmid]) but what it
     * created could not be read back in time, so whether it moved money or is
     * held for co-sign is not known yet. Never resend: confirm first.
     */
    OUTCOME_UNKNOWN,

    /** The account's plan refused this (a gateway's plan_limit answer, e.g. past its wallet cap). */
    PLAN_LIMIT,

    /**
     * A tenant-tagged [VarnirClient.transferOnLedger] was refused client-side:
     * this identity holds no membership record for the tenant (or it was
     * revoked). Join the tenant first. Nothing was signed or sent.
     */
    TENANT_NOT_MEMBER,

    /** No longer raised: there is no membership lease (2026-11-30). Kept for code that matches on it. */
    TENANT_MEMBERSHIP_EXPIRED,

    /**
     * The tenant signs every transfer (`live` signing), so its tenant key
     * must sign the shard: send through the tenant gateway. Nothing was sent.
     */
    TENANT_NEEDS_GATEWAY,

    /**
     * The tenant master, a sub-tenant's parent or this identity's own stream
     * could not be read from the ledger nodes (not found, or fewer than
     * `nodeReadQuorum` nodes agreed). Never means "not a member". Retry.
     */
    TENANT_READ_FAILED,

    /**
     * An outgoing transaction named an identity that social recovery has
     * since tombstoned. [VarnirException.newIdentity] is its successor.
     */
    IDENTITY_RECOVERED,

    /**
     * The payment is held by the new-recipient protection: it is this
     * identity's first payment to that recipient and nothing has gone out yet.
     * [VarnirException.holdUntil] says when the hold ends by itself;
     * [VarnirException.holdId] (when known) is what [speedUpTransfer] and
     * [cancelHeldTransfer] take.
     */
    WITHDRAWAL_HELD,

    /** The speed-up code is not a code at all (wrong shape). Nothing was sent, no attempt used. */
    HOLD_CODE_INVALID,

    /** Five wrong speed-up codes: speed-up is locked and the hold runs its full 24 hours. */
    HOLD_SPEEDUP_LOCKED,

    /** Speeding up a hold, or turning the protection off, needs the identity's owner key (stake 100). */
    HOLD_OWNER_KEY_REQUIRED,

    /** The hold is no longer `held`: it was already released or cancelled. */
    HOLD_NOT_ACTIVE,

    // Wallet check (see WalletCheck.kt): thrown as WalletCheckException, which
    // carries the server's own code, the ref and retry guidance.

    /** Checks are off: paused, not on this network, not on this plan, or no Plans ids configured. */
    CHECK_NOT_ENABLED,

    /** The credit balance cannot cover the hold. Nothing was charged. */
    INSUFFICIENT_CREDITS,

    /** The quote (its ref or its hold) is past its window, or the price moved. Start again without the ref. */
    QUOTE_EXPIRED,

    /** The hold was refused or does not match, or the payment could not be taken. Nothing was charged. */
    HOLD_REJECTED,

    /** The quote is above `maxPrice`. Refused before anything was held or charged. */
    PRICE_TOO_HIGH,

    /** The backend refused the chain data this host read. Nothing was charged. */
    UPLOAD_REJECTED,

    /** Too many requests (per IP, per identity, daily limit, or TronGrid through the proxy). */
    RATE_LIMITED,

    /** The report is stored but the charge is still being taken. Retry with the same ref. */
    CHARGE_PENDING,

    /** The service, the ledger or the network failed, or answered something malformed. Retry with the same ref. */
    CHECK_UNAVAILABLE,
}

/**
 * An error carrying a stable [VarnirErrorCode].
 *
 * @property policy true when the ledger refused because of a key's spend
 *   policy rather than for a balance or authority reason - which lets a caller
 *   tell "you are not allowed to move this much" from "you do not have this
 *   much".
 * @property retryable true when the same call may be made again without
 *   checking anything: [VarnirErrorCode.NODE_UNREACHABLE] from a read, or
 *   before anything was sent. Everything else is either terminal or needs the
 *   caller to change something first. False on
 *   [VarnirErrorCode.NODE_UNREACHABLE] from a submitted write: a node may have
 *   committed it and lost the reply, and calling again signs a new
 *   transaction, which can pay twice - see core contract section 7.
 * @property priorUmid set only when [code] is [VarnirErrorCode.REPEAT_PAYMENT]:
 *   the prior payment's umid, as named in the refusal message. Null otherwise.
 * @property priorAt set only when [code] is [VarnirErrorCode.REPEAT_PAYMENT]:
 *   the prior payment's ISO time, kept verbatim. Null otherwise.
 * @property committedUmid set only when [code] is
 *   [VarnirErrorCode.OUTCOME_UNKNOWN]: the transaction that committed but whose
 *   result was not yet readable. Null otherwise.
 */
open class VarnirException(
    val code: VarnirErrorCode,
    message: String,
    val policy: Boolean = false,
    cause: Throwable? = null,
    committedUmid: String? = null,
    holdId: String? = null,
    holdUntil: String? = null,
    planLimit: PlanLimitRefusal? = null,
) : RuntimeException(message, cause) {
    open val retryable: Boolean get() = code == VarnirErrorCode.NODE_UNREACHABLE && !repeatUnsafe

    private var repeatUnsafe = false

    /** Sets [retryable] on a transport failure, for the callers that know whether repeating the call is safe. */
    internal fun repeatSafe(safe: Boolean): VarnirException = apply { repeatUnsafe = !safe }

    val priorUmid: String?
    val priorAt: String?
    val committedUmid: String? = if (code == VarnirErrorCode.OUTCOME_UNKNOWN) committedUmid else null

    /** Set only when [code] is [VarnirErrorCode.IDENTITY_RECOVERED]: the successor identity id named in the message. */
    val newIdentity: String? =
        if (code == VarnirErrorCode.IDENTITY_RECOVERED) Errors.parseRecoveredIdentity(message) else null

    /** Set only when [code] is [VarnirErrorCode.WITHDRAWAL_HELD]: when the hold ends by itself (ISO), from the message or the hold. */
    val holdUntil: String? =
        if (code == VarnirErrorCode.WITHDRAWAL_HELD) holdUntil ?: Errors.parseHeldUntil(message) else null

    /** Set only when [code] is [VarnirErrorCode.PLAN_LIMIT]: which cap refused, the plan, and the count against the cap. */
    val planLimit: PlanLimitRefusal? = if (code == VarnirErrorCode.PLAN_LIMIT) planLimit else null

    /** Set only when [code] is [VarnirErrorCode.WITHDRAWAL_HELD] and the hold's id is known. */
    val holdId: String? = if (code == VarnirErrorCode.WITHDRAWAL_HELD) holdId else null

    /**
     * The next free amount (raw units) the SDK itself computed for an amount that is already open on the wallet:
     * set only on the refusal [createInvoice] throws for it. NEVER read off a node's message (a node could name any
     * number), so wrappers of a ledger message carry null.
     */
    var nextFreeAmount: String? = null
        internal set

    /**
     * Set when the failing call had claimed a wallet: its id. It is this identity's: use it ([createInvoice]: pass it
     * as `walletId`), never claim again. Null otherwise.
     */
    var walletId: String? = null
        internal set

    /**
     * Set by [createInvoice] on the `ALREADY_SETTLED` it throws when the retry token's create is already on the
     * ledger ("Transaction Exists") and its invoice is paid, cancelled or expired: that invoice's id. Null otherwise.
     */
    var invoiceId: String? = null
        internal set

    init {
        val prior = if (code == VarnirErrorCode.REPEAT_PAYMENT) Errors.parseRepeatRefusal(message) else null
        priorUmid = prior?.first
        priorAt = prior?.second
    }

    override fun toString(): String = "$code: $message"
}

object Errors {

    private val PERMISSION = Regex("""does not have the '.*' permission""")
    private val ALREADY = Regex("""already\s+(filled|settled|cancel)""")
    private val UNKNOWN_TOKEN = Regex("""unknown token .* network""")

    /**
     * Varnir.CryptoTransfer's repeat-guard refusal; captures the prior umid
     * and its ISO time. Matches the TypeScript reference's
     * `REPEAT_PAYMENT_PATTERN` exactly.
     */
    private val REPEAT_PAYMENT = Regex(
        """repeat payment: identical to (\S+) at (\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z)""",
        RegexOption.IGNORE_CASE,
    )

    /** The prior payment a REPEAT_PAYMENT refusal names, or null for any other message. */
    @JvmStatic
    fun parseRepeatRefusal(message: String?): Pair<String, String>? {
        val match = REPEAT_PAYMENT.find(message ?: "") ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    private val INVOICE_AMOUNT_TAKEN = Regex("""INVOICE_AMOUNT_TAKEN ([1-9][0-9]{0,29})\b""")

    /** The next free amount a `INVOICE_AMOUNT_TAKEN <n>` refusal names, or null for any other message. */
    @JvmStatic
    fun parseInvoiceAmountTaken(message: String?): String? =
        INVOICE_AMOUNT_TAKEN.find(message ?: "")?.groupValues?.get(1)

    /** Varnir.Recovery's `refuseRecoveredIdentity` rejection; captures the successor identity id. */
    private val IDENTITY_RECOVERED =
        Regex("""identity recovered\s*-\s*new identity is ([0-9a-f]{64})""", RegexOption.IGNORE_CASE)

    private val HELD_UNTIL = Regex(
        """(?:withdrawal|transfer|payment)\s+held\s+until\s+(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z)""",
        RegexOption.IGNORE_CASE,
    )

    /** The successor identity a recovered-identity refusal names, or null. */
    @JvmStatic
    fun parseRecoveredIdentity(message: String?): String? =
        IDENTITY_RECOVERED.find(message ?: "")?.groupValues?.get(1)

    /** The ISO release time a WITHDRAWAL_HELD refusal names, or null. */
    @JvmStatic
    fun parseHeldUntil(message: String?): String? = HELD_UNTIL.find(message ?: "")?.groupValues?.get(1)

    /**
     * Which hold code a rejection names, or null. Checked before every broader
     * bucket, as the reference does.
     */
    private fun classifyHold(m: String): VarnirErrorCode? {
        if (m.contains("hold_owner_key_required") ||
            Regex("""(speed-?up|holdrelease|release|turn\w* (?:it )?off|disabl\w*|holdconfig)[^.]{0,60}needs? the owner key""").containsMatchIn(m)
        ) return VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED
        if (m.contains("hold_speedup_locked") || Regex("""speed-?up (?:is )?locked""").containsMatchIn(m)) {
            return VarnirErrorCode.HOLD_SPEEDUP_LOCKED
        }
        if (m.contains("hold_code_invalid") ||
            Regex("""invalid (?:hold|speed-?up) code""").containsMatchIn(m) ||
            Regex("""(?:hold|speed-?up) code (?:is )?invalid""").containsMatchIn(m)
        ) return VarnirErrorCode.HOLD_CODE_INVALID
        if (m.contains("hold_not_active") ||
            Regex("""hold (?:is )?not active""").containsMatchIn(m) ||
            Regex("""hold (?:already|was already) (?:released|cancel)""").containsMatchIn(m)
        ) return VarnirErrorCode.HOLD_NOT_ACTIVE
        if (m.contains("withdrawal_held") || HELD_UNTIL.containsMatchIn(m) ||
            Regex("""withdrawal (?:is )?held""").containsMatchIn(m)
        ) return VarnirErrorCode.WITHDRAWAL_HELD
        return null
    }

    /**
     * Map a ledger rejection string to a stable code.
     *
     * Anything unrecognised becomes [VarnirErrorCode.CONTRACT_REJECTED] - the
     * honest answer, rather than a guess that sends a caller to fix the wrong
     * thing.
     */
    @JvmStatic
    fun classifyRejectionMessage(message: String?): VarnirErrorCode {
        val m = (message ?: "").lowercase()

        // IDENTITY_RECOVERED: an outgoing transaction named a tombstoned
        // identity. Checked first - its phrasing is unlike any other bucket.
        if (IDENTITY_RECOVERED.containsMatchIn(message ?: "")) return VarnirErrorCode.IDENTITY_RECOVERED

        // REPEAT_PAYMENT: the repeat-payment guard. Its sentence contains no
        // other bucket's phrase, so it is checked early and pinned - matching
        // the TypeScript reference's ordering.
        if (REPEAT_PAYMENT.containsMatchIn(message ?: "")) return VarnirErrorCode.REPEAT_PAYMENT

        // The new-recipient hold. Before ALREADY_SETTLED ("hold already
        // cancelled" would otherwise land in its `already cancel` match) and
        // before NOT_OWNER (the owner-key refusal is more specific).
        classifyHold(m)?.let { return it }

        // TREASURY_GATED before ALREADY_SETTLED: 'approval mismatched' would
        // otherwise read as a settled state when it is an authority problem.
        if ((m.contains("treasury") && m.contains("gated")) ||
            m.contains("approval mismatched") ||
            m.contains("cannot verify your own proposal") ||
            m.contains("verifier key cannot raise")
        ) return VarnirErrorCode.TREASURY_GATED

        if (m.contains("already filled") ||
            m.contains("already fully filled") ||
            m.contains("order already") ||
            m.contains("approved already") ||
            // The void lifecycle: a second void, and a confirm of a voided
            // proposal. Terminal in the same way 'approved already' is.
            m.contains("voided already") ||
            m.contains("proposal voided") ||
            m.contains("already signed") ||
            m.contains("already settled") ||
            ALREADY.containsMatchIn(m) ||
            // onboard is idempotent: an existing stream name is a success.
            m.contains("stream name exists")
        ) return VarnirErrorCode.ALREADY_SETTLED

        // Note the contract's own "to low" typo - matched as written.
        if (m.contains("part-balance") || m.contains("balance to low") || m.contains("balance too low")) {
            return VarnirErrorCode.INSUFFICIENT_BALANCE
        }

        // Policy rejections carry the code verbatim as the reject string, so
        // they are checked before the generic authority and fallback buckets.
        if (m.contains("policy_per_tx_exceeded")) return VarnirErrorCode.POLICY_PER_TX_EXCEEDED
        if (m.contains("policy_asset_denied")) return VarnirErrorCode.POLICY_ASSET_DENIED
        if (m.contains("policy_recipient_denied")) return VarnirErrorCode.POLICY_RECIPIENT_DENIED
        if (m.contains("policy_period_cap_exceeded")) return VarnirErrorCode.POLICY_PERIOD_CAP_EXCEEDED
        if (m.contains("policy_cosign_required")) return VarnirErrorCode.POLICY_COSIGN_REQUIRED

        if (m.contains("off-ledger key")) return VarnirErrorCode.NOT_OWNER

        if (m.contains("scope_denied") || PERMISSION.containsMatchIn(m)) {
            return VarnirErrorCode.SCOPE_DENIED
        }

        // BEFORE the NOT_OWNER block, and that placement is the point.
        // Activeledger 4.8.0 rejects a lapsed AUTHORITY with 1235 "Signature
        // Expired", distinct from the 1220 "Signature Incorrect" it raises for
        // a key that is not yours. Bucketing them together would tell a caller
        // "that is not your key" about a key that IS theirs and worked
        // yesterday - sending them to re-provision when they need to re-date.
        if (m.contains("signature expired")) return VarnirErrorCode.EXPIRED

        if (m.contains("stake permission") ||
            m.contains("incorrect signing key") ||
            m.contains("afx missing") ||
            m.contains("read-only and cannot") ||
            m.contains("no owner found") ||
            m.contains("no contract authority") ||
            m.contains("no authority to void") ||
            // The repeat-payment guard's override: only the stake-100 owner
            // key may set repeat:true.
            m.contains("repeat override needs the owner key")
        ) return VarnirErrorCode.NOT_OWNER

        if (m.contains("has expired") ||
            m.contains("order expired") ||
            m.contains("proposal expired") ||
            // scanner-web's REST refusal for an authority whose expiry is
            // present but unparseable. It is ABOUT expiry, so the generic
            // bucket would tell a caller nothing about why a key they believe
            // is live was refused.
            m.contains("expiry could not be read")
        ) return VarnirErrorCode.EXPIRED

        if (m.contains("is not a treasury proposal") ||
            m.contains("not a proposal") ||
            m.contains("proposal mismatched") ||
            UNKNOWN_TOKEN.containsMatchIn(m)
        ) return VarnirErrorCode.NOT_FOUND

        if (m.contains("is not in the token registry") ||
            m.contains("is missing \$stream") ||
            m.contains("must be a decimal integer") ||
            m.contains("decimal integer string") ||
            m.contains("missing proposal to void") ||
            // The repeat-payment guard's own malformed-input checks.
            m.contains("invalid repeat flag") ||
            m.contains("invalid payment ref")
        ) return VarnirErrorCode.VALIDATION

        return VarnirErrorCode.CONTRACT_REJECTED
    }
}
