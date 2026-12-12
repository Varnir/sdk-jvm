package site.varnir.sdk

import com.google.gson.JsonObject as GsonObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** The partition key a chain's own coin lives under, as opposed to a token. */
const val NATIVE_TOKEN_KEY = "#native"

/** A token the network credits, from the on-ledger registry. */
data class VarnirToken(
    val network: String,
    val address: String,
    val symbol: String?,
    val decimals: Int?,
    /** The registry's `enabled` flag; null when the entry carries none. `false` behaves as if absent. */
    val enabled: Boolean? = null,
)

/**
 * One partition's balance.
 *
 * [raw] is authoritative: it is exactly what the ledger stores, in smallest
 * units. [amount] is a convenience rendering at the token's decimals and is
 * null when the decimals are unknown - which is deliberate. Guessing a scale
 * would display a number wrong by orders of magnitude, and a balance is exactly
 * the place that must not happen.
 */
data class VarnirBalance(
    val network: String,
    val token: String,
    val raw: String,
    val symbol: String? = null,
    val decimals: Int? = null,
    val amount: String? = null,
    /**
     * Raw smallest units committed to THIS identity's OWN open resting orders on
     * this partition. ADVISORY ONLY (the contract guarantees fund safety
     * regardless). `"0"` when there are none - or when the open-orders fetch
     * failed (see [reservedKnown]).
     */
    val reserved: String = "0",
    /** Raw smallest units spendable now = [raw] - [reserved], floored at 0. */
    val available: String = raw,
    /** False when the open-orders fetch failed, so [reserved] defaulted to `"0"` and [available] to [raw]. */
    val reservedKnown: Boolean = false,
    /** Raw smallest units held by this identity's APPROVED orders on this partition. */
    val held: String = "0",
) {
    val isNative: Boolean get() = token == NATIVE_TOKEN_KEY
}

/** What a key attached to an identity is allowed to do. */
enum class KeyRole {
    OFFLEDGER, PROPOSER, VERIFIER, DUAL, READONLY, OWNER
}

/**
 * Which settlement path [VarnirClient.send] should take. Default [AUTO].
 *
 * - [AUTO]   settle on the ledger (no L1 gas) when the recipient is a Varnir
 *   identity, or an address of a Varnir wallet whose owner can still be
 *   credited; otherwise fall back to the L1 path. A lookup outage, or a
 *   wallet whose owner was recovered to a successor identity, also falls
 *   back here - [AUTO] never blocks a payment on the ledger route not being
 *   available.
 * - [L1]     always withdraw over the chain, exactly as [VarnirClient.send]
 *   always did before this existed. The address lookup is never attempted.
 * - [LEDGER] only ever settle on the ledger; refuses
 *   ([VarnirErrorCode.VALIDATION], nothing sent) rather than fall back to
 *   L1, including on a lookup failure or a recovered-identity refusal.
 */
enum class Settlement { AUTO, L1, LEDGER }

/**
 * How quickly an L1 withdrawal should go out - [VarnirClient.send]'s `speed`.
 * Applies only to L1 withdrawals; a send that settles on the ledger ignores it.
 * The entries are in the order a picker should show them (slowest and
 * cheapest first), so [PAYOUT_SPEEDS] / `entries` can be listed as-is.
 *
 * - [ECONOMY]  out within 24 hours. The default ([DEFAULT]) when omitted.
 * - [STANDARD] out within an hour.
 * - [INSTANT]  out straight away, on its own.
 *
 * **Payout speeds are not built on the network yet**: every withdrawal still
 * goes out immediately and is charged at the Standard rate. The choice is
 * recorded for when batching ships - see [SendResult.speed] and
 * [SendResult.speedRecorded] for what a result says about it.
 *
 * Never part of the signed transaction: it does not change the `$tx`, the
 * umid or the repeat-payment fingerprint.
 */
enum class PayoutSpeed(
    /** The lowercase value Varnir's API and the other SDKs use (`"economy"` etc.). */
    @JvmField val wire: String,
) {
    ECONOMY("economy"),
    STANDARD("standard"),
    INSTANT("instant");

    override fun toString(): String = wire

    companion object {
        /** What an L1 withdrawal gets when no speed is passed. */
        @JvmField
        val DEFAULT: PayoutSpeed = ECONOMY

        /**
         * The speed named by its wire value - for a speed that arrives as a
         * string (a form field, a config file, another service's JSON).
         * Exact and case-sensitive, like the reference: `"ECONOMY"` is refused.
         *
         * @throws VarnirException [VarnirErrorCode.VALIDATION] for anything
         *   that is not one of [PAYOUT_SPEEDS]'s wire values.
         */
        @JvmStatic
        fun fromWire(value: String?): PayoutSpeed =
            entries.firstOrNull { it.wire == value } ?: throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "speed must be one of: ${entries.joinToString(", ") { it.wire }} " +
                    "(got ${if (value == null) "null" else "\"$value\""}). Nothing was sent.",
            )
    }
}

/** Every [PayoutSpeed], slowest and cheapest first - the reference's `PAYOUT_SPEEDS`. */
@JvmField
val PAYOUT_SPEEDS: List<PayoutSpeed> = PayoutSpeed.entries.toList()

/** An authority on an identity, as the ledger stores it. */
data class LedgerKey(
    val publicKey: String,
    val keyType: String,
    val stake: Int,
    val label: String?,
    val umid: String?,
    /** Absolute ISO instant this key stops being able to sign, or null. */
    val expire: String?,
    val scopes: List<String>,
    val policy: GsonObject?,
) {
    /**
     * Whether this key owns the identity.
     *
     * Exact 100, not `>=`. A legacy read-only key carries stake 9000 and is
     * emphatically not an owner.
     */
    val isOwner: Boolean get() = stake == 100

    /**
     * Whether this key has lapsed.
     *
     * **A key with no [expire] NEVER expires** - it fails OPEN, matching the
     * Activeledger engine, because almost every authority on every network
     * predates the field and failing closed would report every identity as
     * locked out.
     *
     * This is the exact OPPOSITE of [TransferProposal.isExpired], where a
     * missing `expiresAt` means already expired (fail CLOSED), because an
     * undated proposal is precisely the unbounded pre-authorisation that
     * control exists to stop.
     *
     * Both are correct. **Do not reconcile them.** Copying either onto the
     * other silently disarms a security control, and the result looks like
     * working code.
     */
    val isExpired: Boolean
        get() {
            val deadline = expire ?: return false
            val at = parseInstant(deadline)
                // Unparseable. The engine treats this as not-expired (NaN loses
                // every comparison), so this does too - being stricter here
                // than the thing that actually enforces would report a key dead
                // that still signs.
                ?: return false
            // `<=`, not `<`: an expiry equal to now is already past, matching
            // the engine's own comparison.
            return !at.isAfter(Instant.now())
        }
}

/** A transfer held for a co-signature. **No money has moved.** */
/** The stored recipient of a held on-ledger transfer. */
data class ProposalRecipient(
    val stream: String,
    val wallet: String?,
    val toAddress: String?,
)

/** The invoice a `payinvoice` proposal pays: its id and the wallet it is paid to, as stored at the raise. */
data class ProposalInvoice(val id: String, val wallet: String)

/** A proposal's escrowed tenancy fee, as stored at the raise (`tenantFee`). */
data class ProposalTenantFee(
    val state: String,
    val shard: String,
    val tenantId: String? = null,
    val fee: String? = null,
    val asset: String? = null,
)

data class TransferProposal(
    val id: String,
    val umid: String?,
    val request: GsonObject,
    val approvedBy: String?,
    val approvedAt: String?,
    val proposedBy: String?,
    val voidedBy: String?,
    val voidedAt: String?,
    val expiresAt: String?,
    /**
     * `"transfer"` for an on-ledger transfer, `"payinvoice"` for an invoice paid from the balance
     * ([payInvoice]), `"sign"` for an L1 withdrawal.
     */
    val entry: String? = null,
    /**
     * Who an on-ledger transfer credits, as stored at the raise. The contract
     * restores it on confirm. Null on a withdrawal, and on a transfer proposal
     * raised before the ledger stored a recipient - void and resubmit that one.
     */
    val recipient: ProposalRecipient? = null,
    /**
     * The shard a co-sign raise holds this proposal's tenancy fee for, in
     * escrow (`tenantFee.state` "held"): [confirmTransfer] names it as
     * `$o.tenant`, as the ledger requires. Null when none is held.
     */
    val tenantFeeShard: String? = null,
    /**
     * The tenancy fee a co-sign raise holds in escrow (tag-free tenancy fees on): `state` "held" until the confirm
     * pays it to `shard` ("paid") or a void or expiry refunds it. For an invoice payment (M-B, a member's tagged
     * payment) it is the payer's own tenancy fee. Null when the proposal records none.
     */
    val tenantFee: ProposalTenantFee? = null,
    /**
     * The invoice an invoice-payment (`payinvoice`) proposal pays, as the ledger stored it at the raise.
     * [confirmTransfer] names both again (`$o.invoice`, `$o.wallet`), as the ledger requires. Null on any other
     * entry; a `payinvoice` proposal without it cannot be confirmed (void it and pay again).
     */
    val invoice: ProposalInvoice? = null,
) {
    /**
     * Whether this proposal can still be confirmed.
     *
     * **A proposal with no [expiresAt] is ALREADY EXPIRED** - it fails CLOSED.
     * An undated proposal is precisely the unbounded pre-authorisation this
     * control exists to stop: confirming a proposal SKIPS the spending-policy
     * check, so a stale one is a pre-approved payment at the original amount
     * and recipient that ignores whatever limits the key has now.
     *
     * This is the OPPOSITE of [LedgerKey.isExpired], which fails OPEN. Both are
     * correct. Do not reconcile them.
     */
    val isExpired: Boolean
        get() {
            val deadline = expiresAt ?: return true
            // Unparseable is not evidence it is live, and this guards a
            // payment. Fail closed.
            val at = parseInstant(deadline) ?: return true
            return !at.isAfter(Instant.now())
        }

    /** Single-use: consumed by being confirmed, or retired by being voided. */
    val isSettled: Boolean get() = !approvedBy.isNullOrEmpty() || !voidedBy.isNullOrEmpty()
}

/**
 * What a send did - and it did not necessarily move money.
 *
 * Over the key's co-sign threshold the ledger records a PROPOSAL instead of
 * executing. That is a SUCCESS carrying a hold, not an error: nothing is thrown
 * and a umid comes back, so code that treats "did not throw" as "money moved"
 * reports a payment that has not happened.
 *
 * That is not hypothetical - it is a bug this project shipped once, in the
 * agent server, and it is why [settled] exists rather than leaving callers to
 * check [proposal] for themselves.
 */
data class SendResult(
    val umid: String,
    val proposal: TransferProposal? = null,
    /**
     * Which settlement path [VarnirClient.send] actually took: `"ledger"`
     * when the recipient was a Varnir identity or an address of a Varnir
     * wallet (moved by [VarnirClient.transferOnLedger], no L1 gas), `"l1"`
     * when it went out over the chain (the pre-existing withdrawal path).
     * Null when called directly on [VarnirClient.transferOnLedger] - only
     * [VarnirClient.send]'s own result is guaranteed to carry this.
     */
    val settledOn: String? = null,
    /**
     * The payout speed this L1 withdrawal asked for: the `speed` passed to
     * [VarnirClient.send], or [PayoutSpeed.ECONOMY] when it was omitted. Set
     * only on an L1 withdrawal that actually went out - null on a ledger
     * settlement (no payout to speed up) and on a [proposal] (nothing went
     * out; the speed is not carried into the proposal, and confirming it
     * records none).
     *
     * Not acted on yet: every withdrawal goes out immediately and is charged
     * at the Standard rate whatever this says. See [PayoutSpeed].
     */
    val speed: PayoutSpeed? = null,
    /**
     * Whether Varnir's API stored the speed choice. Set only when the caller
     * passed `speed` explicitly - an omitted speed is the default and is not
     * sent anywhere, so this stays null. `true` when the API answered 2xx
     * (including "already recorded": the first choice for a umid wins).
     * `false` when it could not be recorded: the API was unreachable or
     * refused it, or this client's key is not the identity's own onboarding
     * key (the route accepts only that key).
     *
     * **`false` never means the send failed.** The money already moved; only
     * the record of a preference nothing charges on yet is missing.
     */
    val speedRecorded: Boolean? = null,
    /**
     * Set when the send named this identity's tenancy shard: a tenant-tagged
     * [VarnirClient.transferOnLedger], or a member-paid L1 withdrawal (W2: the
     * tenancy's `rates.withdrawal` fee goes to the shard). The shard the fee
     * was written to and the quote (the fee is charged on top of the amount,
     * in the same asset). Null when it went untagged.
     */
    val tenant: TenantTagInfo? = null,
    /**
     * Set when the ledger accepted and debited the payment but is holding it
     * for 24 hours because it is this identity's first payment to that
     * recipient. Nothing has gone out yet: [speedUpTransfer] or
     * [cancelHeldTransfer] act on [TransferHold.id]; [waitForTransfer] refuses
     * to poll a held payment.
     */
    val hold: TransferHold? = null,
) {
    /** True only when the money actually moved. */
    val settled: Boolean get() = proposal == null

    /** True when it is waiting for a co-signature. NOTHING HAS MOVED. */
    val held: Boolean get() = proposal != null
}

/** A transfer waiting for a co-signature. */
data class PendingApproval(
    val id: String,
    val umid: String,
    val network: String?,
    val token: String?,
    val amount: String?,
    val to: String?,
    val at: String?,
    /** Read off the proposal itself, not the identity's summary. */
    val expiresAt: String?,
    /** Fails CLOSED when undated. */
    val isExpired: Boolean,
)

/** An L1 wallet assigned to an identity. */
data class VarnirWallet(
    val id: String,
    val address: String,
    val chain: String,
    val symbol: String,
    val keyMethod: String,
)

/** A wallet's balance as the CHAIN reports it, not as the ledger does. */
data class VarnirWalletL1Balance(
    val wallet: VarnirWallet,
    val raw: String?,
    val amount: String?,
)

/**
 * A freshly raised invoice.
 *
 * From [createInvoice] (an invoice on the ledger) every field is filled; from [createScannerInvoice] only [id],
 * [path], [url] and [wallets] (the wallets created for it when it was raised with [NewInvoiceWallets] - their
 * address is what the payer pays into).
 *
 * For a ledger invoice, [wallets] is its one wallet, [address] is where the payer pays and [chain] the chain
 * alias (`"niles"`). [token] is `"#native"` or the token's address as the ledger keys it. [amount] is what the
 * invoice asks as a human decimal and [rawAmount] in raw units: when the asked amount was already open on the
 * wallet and `onAmountTaken = "next_free"` allowed it, this is the NEXT FREE amount, not the one asked for,
 * [amountAdjusted] says so, and the payer must pay exactly it. [walletId] and [expiresAt] (ms since the epoch)
 * are the invoice's wallet stream id and expiry; [umid] is the `create` transaction that made it (the invoice id
 * derives from it).
 *
 * [registered] is whether the scanner holds the display copy (name, description, reference, webhook URL). False
 * means the invoice EXISTS on the ledger and is payable, but the scanner would not take its display copy:
 * [registrationError] says why; fix it and call [registerInvoice] (never create the invoice again).
 */
data class VarnirInvoice @JvmOverloads constructor(
    val id: String,
    val path: String,
    val url: String,
    val wallets: List<VarnirWallet>? = null,
    val address: String? = null,
    val chain: String? = null,
    val token: String? = null,
    val amount: String? = null,
    val rawAmount: String? = null,
    val amountAdjusted: Boolean = false,
    val walletId: String? = null,
    val expiresAt: Long? = null,
    val umid: String? = null,
    val registered: Boolean = true,
    val registrationError: String? = null,
    /** A tenancy (member-signed) invoice: the tenancy, the member's shard and the fee terms signed into it. */
    val tenant: VarnirInvoiceTenant? = null,
)

/** The tenancy a member-signed invoice belongs to: its id, the member's shard and the fee terms signed into it. */
data class VarnirInvoiceTenant(val id: String, val shardId: String, val fees: InvoiceFees)

/** A cancelled invoice: its id and the `cancel` transaction. */
data class VarnirInvoiceCancel(val id: String, val umid: String?)

/**
 * An invoice paid from a ledger balance ([payInvoice]). [held] is true when the new-recipient hold took the payment
 * (debited and reserved; [holdId] is what `cancelHeldTransfer` takes, [holdUntil] when it ends by itself). A
 * [proposal] means the payment was over a co-sign or treasury threshold: nothing moved.
 */
data class VarnirInvoicePayment(
    val invoiceId: String,
    val umid: String,
    val held: Boolean,
    val holdId: String? = null,
    val holdUntil: String? = null,
    val proposal: TransferProposal? = null,
    /**
     * About the most the invoice's tenancy takes from the amount (`s`, the invoice's snapshot terms; "0" for a hub or
     * malformed invoice). The ledger takes the lower of the snapshot and the tenancy's current rule, so usually less.
     * The merchant receives amount - s.
     */
    val serviceFee: String = "0",
    /** The payer's own tenancy fee `t`, debited on top of the amount (the tag's maxFee; "0" for an untagged payer). */
    val payerFee: String = "0",
    /** The tenancy shards the payment writes: `invoice` (the creator's) and `payer` (the member payer's own), when any. */
    val shardIds: Map<String, String> = emptyMap(),
)

/** How [payInvoice] treats a payer that belongs to a tenancy. */
enum class PayInvoiceAsMember {
    /** The default: a member pays tagged with its tenancy (decisions 2026-11-29). */
    ALLOW,

    /** For a surface that cannot name a tenancy or show a member's fee: a live member signs nothing and gets a refusal. */
    REFUSE,
}

/** What the scanner answered when it took the display copy of a ledger invoice: its id and its pay-page path. */
data class VarnirInvoiceRegistration(val id: String?, val path: String?)

/**
 * Brand-new wallets for one invoice - see `createInvoice(newWallets, ...)`.
 * One wallet per chain in [chains] (e.g. `listOf("sep", "niles")`); a chain
 * named twice, by alias or ledger code, gets one. [keyMethod] is as in
 * `createWallet`.
 */
data class NewInvoiceWallets @JvmOverloads constructor(
    val chains: List<String>,
    val keyMethod: String = "standard",
)

/** An invoice as the scanner stores it, with its paid state. */
data class VarnirInvoiceRecord(
    val id: String,
    val name: String?,
    val amount: String?,
    val currency: String?,
    val paid: Boolean,
    val createdAt: String?,
    val reference: String?,
)

/**
 * This identity's webhook configuration.
 *
 * [secret] is generated once, the first time any callback URL is set for this
 * identity, and then kept indefinitely: changing the URL later does NOT rotate
 * it, so a receiver's verification code does not have to change every time the
 * URL does.
 */
data class VarnirWebhookSettings(val callbackUrl: String?, val secret: String?)

/**
 * What is known about an L1 deposit.
 *
 * **`unknown` is not proof the deposit never happened.** It means neither
 * signal answered yes: Varnir has not credited it AND no configured pull
 * provider could find it. A chain with no provider configured always lands
 * here.
 */
data class VarnirDepositStatus(
    val chain: String,
    val txHash: String,
    val status: String,
    val umid: String?,
    val userStream: String?,
)

/**
 * Parse an absolute instant, tolerating a missing zone by reading it as UTC.
 *
 * A zone-less value is a real mistake - the ledger's own nodes would each read
 * it as their own local time - but that is refused where a key's expiry is
 * WRITTEN, not where one is read back. Refusing to read it here would make an
 * already-attached bad key unreadable rather than visibly wrong.
 */
private fun parseInstant(value: String): Instant? = try {
    OffsetDateTime.parse(value).toInstant()
} catch (_: DateTimeParseException) {
    try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        try {
            java.time.LocalDateTime.parse(value).toInstant(java.time.ZoneOffset.UTC)
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
