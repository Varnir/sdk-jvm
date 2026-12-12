package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import java.time.OffsetDateTime

/**
 * Where a hold stands.
 *
 * - [HELD]: nothing has gone out yet; cancel or speed-up still possible.
 * - [RELEASED_EARLY]: the owner redeemed the emailed code with the owner key.
 * - [RELEASED]: `until` has passed. Implicit on the ledger (its state still
 *   says `held`); worked out from the clock.
 * - [CANCELLED]: the full amount (and a native withdrawal's gas hold) went back
 *   to the sender's balance.
 */
enum class TransferHoldState(val wire: String) {
    HELD("held"),
    RELEASED_EARLY("released-early"),
    CANCELLED("cancelled"),
    RELEASED("released"),
}

/**
 * A payment the ledger accepted and debited, but is holding for 24 hours
 * because it is this identity's first payment to that recipient. See
 * [SendResult.hold].
 */
data class TransferHold(
    /** The hold's own stream id: what [speedUpTransfer] and [cancelHeldTransfer] take. */
    val id: String,
    /** ISO instant the hold ends by itself, on the ledger's consensus clock. */
    val until: String,
    val state: TransferHoldState,
    /** Always `"new-address"` today. */
    val reason: String = "new-address",
    /**
     * Whether the owner was emailed the cancel link and speed-up code: `true`
     * once the gateway recorded the send, `null` when not known yet (the email
     * goes out a few seconds after the send).
     */
    val emailed: Boolean?,
    /** `"l1"` for an on-chain withdrawal, `"l2"` for a transfer on the Varnir ledger. */
    val kind: String,
    /** Wrong speed-up codes left before speed-up locks for good (5 in all). */
    val attemptsLeft: Int,
)

/** The protection setting as read off the identity stream (`withdrawHold`). See [VarnirClient.getWithdrawalHoldSetting]. */
data class WithdrawalHoldSetting(
    /** Whether new recipients are held right now. */
    val enabled: Boolean,
    /** When a turn-off takes effect, while it is still pending; else null. */
    val disableAt: String?,
    /** Whether the identity has ever written a setting. `false` means the default (off) applies. */
    val configured: Boolean,
    /** The known-recipient keys that are settled - not a pending entry still inside its own hold. */
    val known: List<String>,
)

/**
 * The new-recipient withdrawal hold (the new-recipient hold design): the
 * pure parsing and key rules behind [TransferHold]. No I/O here.
 *
 * Every shape is the one `Varnir.CryptoTransfer` writes. The contract is inert
 * until its kill switch is turned on; until then nothing on the ledger carries
 * a `hold`, so every parser answers null and no caller's behaviour changes.
 * Ported from `withdrawal-hold.ts`.
 */
object WithdrawalHolds {
    /** Hold length: the contract's HOLDMS. */
    const val HOLD_MS: Long = 24L * 60 * 60 * 1000

    /** How long turning the protection off takes: the contract's HOLDDISABLEDELAYMS. */
    const val DISABLE_DELAY_MS: Long = 24L * 60 * 60 * 1000

    /** Wrong speed-up codes before speed-up locks: the contract's HOLDMAXATTEMPTS. */
    const val MAX_ATTEMPTS: Int = 5

    /** Items per `holdlearn` transaction: the contract's HOLDLEARNMAX. */
    const val LEARN_BATCH: Int = 20

    /** The speed-up code's shape: 16 characters from Varnir.Recovery's alphabet (no 0/1/I/L/O). */
    @JvmField
    val CODE_PATTERN: Regex = Regex("^[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{16}$")

    private val EVM_ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    private val WHITESPACE_OR_DASH = Regex("[\\s-]")

    /** Upper-cased, spaces and dashes removed - the normalisation Varnir.Recovery applies to a guardian code. */
    @JvmStatic
    fun normaliseCode(code: String): String = code.uppercase().replace(WHITESPACE_OR_DASH, "")

    /** Whether a code could possibly be right. One that fails this is never sent, so it never costs an attempt. */
    @JvmStatic
    fun isPlausibleCode(code: String): Boolean = CODE_PATTERN.matches(normaliseCode(code))

    /**
     * The network half of a known-recipient key: Varnir.CryptoTransfer's own
     * `canonicalNetwork()`, copied (TRX-NILE and niles are one network).
     */
    @JvmStatic
    fun holdKeyNetwork(network: String): String = when (val lower = network.lowercase()) {
        "trx-nile", "niles" -> "niles"
        "trx-shasta", "shasta" -> "shasta"
        else -> lower
    }

    /**
     * The `withdrawHold.known` key for an L1 address: `network:address`, with
     * an EVM address lower-cased and anything else kept exactly (the address
     * is trimmed first).
     */
    @JvmStatic
    fun withdrawalHoldKey(network: String, address: String): String {
        val trimmed = address.trim()
        val addr = if (EVM_ADDRESS.matches(trimmed)) trimmed.lowercase() else trimmed
        return "${holdKeyNetwork(network)}:$addr"
    }

    /** The `withdrawHold.known` key for a Varnir identity paid on the ledger. */
    @JvmStatic
    fun ledgerHoldKey(identity: String): String = "ledger:${identity.lowercase()}"

    private val ISO_MILLIS: java.time.format.DateTimeFormatter =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)

    /** An epoch-ms instant as `new Date(ms).toISOString()` renders it: UTC, always three fraction digits. */
    internal fun isoMillis(ms: Long): String = ISO_MILLIS.format(java.time.Instant.ofEpochMilli(ms))

    /** Epoch ms of an ISO instant, or null when it is not one. */
    internal fun parseIso(value: String): Long? = try {
        OffsetDateTime.parse(value).toInstant().toEpochMilli()
    } catch (_: Exception) {
        try {
            java.time.Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    private fun isoOrNull(value: JsonElement?): String? {
        if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
        val text = value.asString
        if (text.isEmpty()) return null
        return if (parseIso(text) == null) null else text
    }

    private fun stringOrNull(parent: GsonObject, name: String): String? {
        val value = parent.get(name) ?: return null
        return if (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotEmpty()) value.asString else null
    }

    /**
     * Reads a raw `hold` block into a [TransferHold], or null when it is not one.
     *
     * The contract's block is `{id, kind, reason, key, at, until, state,
     * failedAttempts, codeHash?, cancelHash?, notify?: {claimedBy, claimedAt,
     * sentAt?, resendId?}, ...}`. Fails safe: an unknown `state` reads as
     * `held`, never as released, so a shape change can only make a payment look
     * less settled than it is.
     */
    @JvmStatic
    @JvmOverloads
    fun parseTransferHold(
        raw: JsonElement?,
        fallbackId: String? = null,
        fallbackKind: String? = null,
        now: Long = System.currentTimeMillis(),
    ): TransferHold? {
        if (raw == null || !raw.isJsonObject) return null
        val hold = raw.asJsonObject
        val until = isoOrNull(hold.get("until")) ?: return null
        val id = stringOrNull(hold, "id") ?: stringOrNull(hold, "stream") ?: fallbackId
        if (id.isNullOrEmpty()) return null

        val state = when (stringOrNull(hold, "state")) {
            "cancelled" -> TransferHoldState.CANCELLED
            "released-early" -> TransferHoldState.RELEASED_EARLY
            "released" -> TransferHoldState.RELEASED
            // "released" is implicit on the ledger: the state stays "held" and
            // the consensus clock passing `until` is what lets the release through.
            else -> if ((parseIso(until) ?: Long.MAX_VALUE) <= now) TransferHoldState.RELEASED else TransferHoldState.HELD
        }

        val notify = hold.get("notify")
        val emailed = if (notify != null && notify.isJsonObject && stringOrNull(notify.asJsonObject, "sentAt") != null) true else null

        val failedElement = hold.get("failedAttempts")
        val failed = if (failedElement != null && failedElement.isJsonPrimitive && failedElement.asJsonPrimitive.isNumber) {
            failedElement.asDouble.takeIf { it.isFinite() } ?: 0.0
        } else {
            0.0
        }
        val kindWire = stringOrNull(hold, "kind")
        val kind = if (kindWire == "l1" || kindWire == "l2") kindWire else (fallbackKind ?: "l1")
        return TransferHold(
            id = id,
            until = until,
            state = state,
            reason = "new-address",
            emailed = emailed,
            kind = kind,
            attemptsLeft = maxOf(0, MAX_ATTEMPTS - maxOf(0, Math.floor(failed).toInt())),
        )
    }

    /**
     * Which kind of hold a stream document is: an `l1.presign` carries the
     * withdrawal's `toAddress`/`wallet`; an `l2.hold` carries neither. The
     * contract also writes `hold.kind`, which [parseTransferHold] prefers.
     */
    @JvmStatic
    fun holdKindOfDoc(doc: JsonElement?): String {
        if (doc == null || !doc.isJsonObject) return "l2"
        val o = doc.asJsonObject
        fun isString(name: String) = o.get(name)?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString } == true
        return if (isString("toAddress") || isString("wallet") || isString("preSignedStream")) "l1" else "l2"
    }

    /**
     * The invoice wallet a held ledger payment of an invoice reserves, or null
     * for any other hold. A held `payinvoice` (Varnir.CryptoTransfer) records
     * `invoice: {id, wallet, key, tenantId}` on its `l2.hold` stream, and the
     * contract refuses a cancel or release of that hold unless it names this
     * wallet as `$o.wallet`. Ported from `heldInvoiceWallet` in withdrawal-hold.ts.
     */
    @JvmStatic
    fun heldInvoiceWallet(doc: JsonElement?): String? {
        if (doc == null || !doc.isJsonObject) return null
        val invoice = doc.asJsonObject.get("invoice")
        if (invoice == null || !invoice.isJsonObject) return null
        val wallet = invoice.asJsonObject.get("wallet")
        if (wallet == null || !wallet.isJsonPrimitive || !wallet.asJsonPrimitive.isString) return null
        return wallet.asString.ifEmpty { null }
    }

    /**
     * The hold a transaction's `$responses` report, if any.
     *
     * Looks one level into each response, and into arrays (two deep), for an
     * object with a `hold` block; the block always carries its own `id`.
     * Without one, the caller falls back to reading the streams the
     * transaction created.
     */
    @JvmStatic
    @JvmOverloads
    fun holdFromResponses(responses: JsonElement?, kind: String, now: Long = System.currentTimeMillis()): TransferHold? {
        if (responses == null || !responses.isJsonArray) return null
        fun visit(value: JsonElement?, depth: Int): TransferHold? {
            if (value == null || depth > 2) return null
            if (value.isJsonArray) {
                for (item in value.asJsonArray) visit(item, depth + 1)?.let { return it }
                return null
            }
            if (!value.isJsonObject) return null
            val record = value.asJsonObject
            val hold = record.get("hold")
            if (hold != null && hold.isJsonObject) {
                parseTransferHold(hold, stringOrNull(record, "id"), kind, now)?.let { return it }
            }
            return null
        }
        for (response in responses.asJsonArray) visit(response, 0)?.let { return it }
        return null
    }

    /**
     * Reads `withdrawHold` off an identity stream document.
     *
     * A turn-off is written as `{enabled: false, disableAt}` and applies only
     * from `disableAt`: still in the future -> on now, off from then; passed, or
     * `enabled: false` with none -> off. Off until turned on: an absent block, or
     * one without `enabled: true` (holdlearn alone writes one), reads as off.
     */
    @JvmStatic
    @JvmOverloads
    fun readWithdrawalHoldSetting(stream: JsonElement?, now: Long = System.currentTimeMillis()): WithdrawalHoldSetting {
        val block = (stream as? GsonObject ?: stream?.takeIf { it.isJsonObject }?.asJsonObject)
            ?.get("withdrawHold")?.takeIf { it.isJsonObject }?.asJsonObject
        val known = mutableListOf<String>()
        val knownMap = block?.get("known")?.takeIf { it.isJsonObject }?.asJsonObject
        if (knownMap != null) {
            for ((key, entry) in knownMap.entrySet()) {
                val until = if (entry.isJsonObject) isoOrNull(entry.asJsonObject.get("until")) else null
                // A pending entry becomes known only once its own hold has run out.
                if (until == null || (parseIso(until) ?: Long.MAX_VALUE) <= now) known.add(key)
            }
        }
        if (block == null) return WithdrawalHoldSetting(false, null, false, known)
        val disableAt = isoOrNull(block.get("disableAt"))
        if (disableAt != null) {
            val pending = (parseIso(disableAt) ?: Long.MIN_VALUE) > now
            return WithdrawalHoldSetting(pending, if (pending) disableAt else null, true, known)
        }
        val enabled = block.get("enabled")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
        return WithdrawalHoldSetting(enabled, null, true, known)
    }
}
