package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.activeledger.sdk.json.JsonObject as LedgerObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.URI
import java.nio.charset.StandardCharsets

// Wallet check ("Check this wallet") for the SDK: the flow behind
// [VarnirClient.checkWallet] and its companions, the typed result, the typed
// errors, and strict parsing of every answer. A port of `wallet-check.ts`.
//
// Spec: the check-wallet design. The wire
// contract is documented in https://docs.varnir.site/sdk/wallet-check.
//
// The flow ([runWalletCheck]): validate -> quote (owner-signed GET
// /api/check/quote) -> maxPrice guard -> read the chain here, from this host's
// IP (WalletCheckFetch.kt; the signed /api/check/chain proxy when TronGrid
// rate-limits) -> Deep: quote again at the size the read found -> maxPrice
// guard -> sign and submit the Varnir.Plans holdService hold with the
// identity's own key (skipped while the check is free) -> POST /api/check ->
// the typed result.
//
// The ref is the idempotency key. The quote issues it; the hold and the run
// both carry it. The ledger treats the same hold for the same ref as a no-op,
// and the backend answers a repeat of a ref with the stored result, never a
// second charge. So a call that failed after the quote is retried by passing
// its `ref` back: `checkWallet(CheckWalletOptions(address, ref = e.ref))`.
//
// The score is never computed here. The backend computes it; the SDK checks
// only that the answer agrees with itself and carries it.
//
// NOT PINNED: `checkWallet` is pinned only up to its first request (the quote,
// by requests.json). Everything past it is transcribed from wallet-check.ts and
// wallet-check-fetch.ts and covered by WalletCheckFlowTest: option validation,
// the missing-Plans-ids refusal, a retry with a ref re-pricing its own ref's
// terms, a new Deep dive quoting small/single-key first and again at the size
// and signer count the read found, the maxPrice refusal (unless free), the
// TronGrid read with its signed proxy fallback (429/403/network error), the
// holdService transaction, `POST /api/check` with its hold_missing retries, the
// 202/pendingCharge mapping and cancellation. The quote, list, get, share and
// revoke calls and every refusal mapping ARE pinned (results.json).

/**
 * Shown under every score and in every answer, verbatim. The backend sends it
 * on each result; this copy is for display before a result exists.
 */
const val WALLET_CHECK_DISCLAIMER: String =
    "The Safety Score is an internal indicator, not a regulated risk rating or financial advice. " +
        "It is worked out automatically from public blockchain data that your device read, and it can be " +
        "incomplete or wrong. Check for yourself before you send money."

/** How many transfers the read found, as a Deep dive's price size: up to 1,000 small, up to 5,000 medium, else large. */
enum class WalletCheckSize(val wire: String) {
    SMALL("small"), MEDIUM("medium"), LARGE("large");

    companion object {
        fun fromWire(value: String): WalletCheckSize? = entries.firstOrNull { it.wire == value }
    }
}

/** What to do after a [WalletCheckException]. */
enum class WalletCheckRetry(val wire: String) {
    /** Retry with the same ref; never charges twice. */
    SAME_REF("same-ref"),

    /** Start again without a ref (nothing was charged). */
    NEW_QUOTE("new-quote"),

    /** Wait ([WalletCheckException.retryAfterMs] when known), then retry. */
    LATER("later"),

    /** Not retryable as is (fund the account, change plan, fix the request). */
    NEVER("never"),
}

/**
 * A wallet-check failure. The [code] says what kind ([VarnirErrorCode.CHECK_NOT_ENABLED],
 * [VarnirErrorCode.INSUFFICIENT_CREDITS], [VarnirErrorCode.QUOTE_EXPIRED],
 * [VarnirErrorCode.HOLD_REJECTED], [VarnirErrorCode.PRICE_TOO_HIGH],
 * [VarnirErrorCode.UPLOAD_REJECTED], [VarnirErrorCode.RATE_LIMITED],
 * [VarnirErrorCode.CHARGE_PENDING], [VarnirErrorCode.CHECK_UNAVAILABLE]); the
 * rest is the server's own detail and retry guidance.
 *
 * [retryable] here means "retry with the same ref (or after the wait)": the ref
 * makes the resend safe. The base rule (node unreachable only) is about
 * resending signed bytes, which this is not.
 */
open class WalletCheckException(
    code: VarnirErrorCode,
    message: String,
    /** The HTTP status, when the backend answered. */
    val status: Int? = null,
    /** The backend's own `error` code (e.g. `quote_expired`), or a client-side one (`malformed_response`, `ledger`, `network`). */
    val serverCode: String? = null,
    /** The idempotency key of the attempt, once a quote was issued. */
    val ref: String? = null,
    val retry: WalletCheckRetry = WalletCheckRetry.NEVER,
    val retryAfterMs: Long? = null,
    /** The backend's validation errors or spot-check reasons, for [VarnirErrorCode.UPLOAD_REJECTED]. */
    val reasons: List<String> = emptyList(),
) : VarnirException(code, message) {
    override val retryable: Boolean get() = retry == WalletCheckRetry.SAME_REF || retry == WalletCheckRetry.LATER
}

/** The quote is above `maxPrice`. Refused before anything was held or charged. */
class PriceTooHighException(val price: Int, val maxPrice: Int, ref: String? = null) : WalletCheckException(
    VarnirErrorCode.PRICE_TOO_HIGH,
    "This check costs $price credits, above your maxPrice of $maxPrice. Nothing was charged.",
    ref = ref,
)

/**
 * The report is stored but the charge is still being taken (HTTP 202). The
 * report is in [result]. Retry with the same ref: the backend retries the
 * capture and answers the same result, never charging twice.
 */
class ChargePendingException(val result: WalletCheckResult, status: Int? = null, ref: String? = null) : WalletCheckException(
    VarnirErrorCode.CHARGE_PENDING,
    "The check ${result.id} is done, but the charge is still being taken. Retry with the same ref.",
    status = status,
    ref = ref,
    retry = WalletCheckRetry.SAME_REF,
) {
    val id: String get() = result.id
}

/** A price for one check, and the ref to sign into its hold. */
data class WalletCheckQuote(
    val depth: WalletCheckDepth,
    val size: WalletCheckSize,
    val multisig: Boolean,
    val premium: Boolean,
    /** Always `"check"`. */
    val service: String,
    /** The Varnir.Plans price keys, in the order the hold signs them. */
    val priceKeys: List<String>,
    val breakdown: List<Pair<String, Int>>,
    /** Credits. */
    val price: Int,
    /** The most one check may cost (`check.maxCredits`). */
    val cap: Int,
    /** The idempotency key; see [CheckWalletOptions.ref]. */
    val ref: String,
    /** The latest ms the hold may be placed (the hold's signed `notAfter`). */
    val notAfter: Long,
    val holdMs: Long,
    /** Whether this check would be free (no hold); null when unknown. */
    val freeEligible: Boolean?,
    /** Why it is not free: basic-only, plan, locked, used, busy or ip. */
    val freeReason: String?,
    /** When `used`: the first ms of next month. */
    val freeNextAt: Long?,
    val disclaimer: String,
)

/**
 * One wallet check's result.
 *
 * [score] is the Safety Score, 0-100 (null when there is not enough history),
 * worked out by the backend. **It is an internal indicator, not a regulated
 * risk rating or financial advice**: it comes from public chain data this host
 * read, and it can be incomplete or wrong. Show [disclaimer]
 * ([WALLET_CHECK_DISCLAIMER]) wherever you show the score.
 */
data class WalletCheckResult(
    /** The report id (32 hex): what [getWalletCheck] / [shareWalletCheck] take. */
    val id: String,
    /** The report the backend wrote, as JSON (the score and disclaimer in it were inserted by code, not by a model). */
    val report: JsonObject,
    val score: Int?,
    /** established | normal | unusual | caution, or null. */
    val band: String?,
    /** Served from a stored result for the same address (still charged the quoted price). */
    val cached: Boolean,
    /** A stored result past the fresh window. */
    val older: Boolean,
    /** When the chain data behind the report was read (ms). */
    val checkedAt: Long?,
    /** The report's depth (a Deep result may answer a Basic request). */
    val depth: WalletCheckDepth,
    val requestedDepth: WalletCheckDepth,
    /** Credits charged (0 when free). */
    val price: Int,
    val charged: Boolean,
    val free: Boolean,
    val chargePending: Boolean,
    /** The spot checks against the chain all passed (current balance, newest transfer, permissions only). */
    val verified: Boolean,
    val verificationNote: String?,
    val disclaimer: String,
    /** The ref this check ran under (its idempotency key). Absent on [getWalletCheck]. */
    val ref: String?,
    /** [getWalletCheck] only: whether a share link is on. */
    val shared: Boolean?,
)

/** One row of "my checks". */
data class WalletCheckSummary(
    val id: String,
    val chain: WalletCheckChain,
    val address: String,
    val depth: WalletCheckDepth,
    val requestedDepth: WalletCheckDepth,
    val score: Int?,
    val band: String?,
    /** Credits charged. */
    val credits: Int,
    val free: Boolean,
    val cached: Boolean,
    val shared: Boolean,
    /** `charged`, `free` or `charge_pending`. */
    val status: String,
    val checkedAt: Long?,
    val createdAt: Long,
)

/** A page of "my checks", newest first. */
data class WalletCheckPage(
    val items: List<WalletCheckSummary>,
    /** Pass to [listWalletChecks] as `cursor` for the next page; null on the last. */
    val nextCursor: String?,
)

/** A check's share link. */
data class WalletCheckShare(
    val id: String,
    /** Shown once: only its hash is stored. A new share replaces the old link. */
    val token: String,
    val url: String,
    val sharedAt: Long,
)

/** The options of [VarnirClient.quoteWalletCheck]. */
data class QuoteWalletCheckOptions(
    /** Default basic. */
    val depth: WalletCheckDepth = WalletCheckDepth.BASIC,
    /** Deep only; default small. */
    val size: WalletCheckSize = WalletCheckSize.SMALL,
    /** Deep only: the signer-recovery add-on (multi-key accounts). */
    val multisig: Boolean = false,
    /** Deep only: the premium-model add-on. */
    val premium: Boolean = false,
)

/** What [VarnirClient.checkWallet] reports while it runs. */
data class CheckWalletProgress(
    /** `quote`, `read`, `hold` or `check`. */
    val stage: String,
    val ref: String? = null,
    val credits: Int? = null,
    /** The chain read's own progress, when [stage] is `read`. */
    val read: WalletCheckProgress? = null,
)

/** The options of [VarnirClient.checkWallet]. */
data class CheckWalletOptions @JvmOverloads constructor(
    /** The TRON address to check (base58check, `T...`). Validated before anything is sent. */
    val address: String,
    val chain: WalletCheckChain = WalletCheckChain.TRON,
    /** Default basic (30 days). Deep reads 90 days and needs a paid plan. When [ref] is given, the ref's own depth wins. */
    val depth: WalletCheckDepth? = null,
    /** Deep dive only: write the report with the premium model (an add-on price). */
    val premium: Boolean? = null,
    /** Skip any stored result and write a new report. */
    val refresh: Boolean? = null,
    /**
     * The most credits this check may cost. Refused with [PriceTooHighException]
     * before the chain is read (and again before the hold, after a Deep dive's
     * re-quote), so nothing is held or charged. Omit for no limit.
     */
    val maxPrice: Int? = null,
    /**
     * The idempotency key: the `ref` of an earlier attempt (every error after
     * the quote carries it as [WalletCheckException.ref]). Retrying with it never
     * charges twice. Omit for a new check.
     */
    val ref: String? = null,
    val onProgress: ((CheckWalletProgress) -> Unit)? = null,
    /** Cancels the check: polled between steps, and a thread interrupt also cancels. Before the hold nothing is charged. */
    val isCancelled: () -> Boolean = { false },
    /** The GET used for TronGrid reads (default: this client's transport). */
    val fetch: WalletCheckFetch? = null,
    /** Pacing and page caps for the chain read; the defaults suit TronGrid's keyless limit. */
    val fetchOptions: WalletCheckFetchOptions = WalletCheckFetchOptions(),
)

// -- strict parsing ----------------------------------------------------------

private val HEX32 = Regex("^[0-9a-f]{32}$")
private val HEX64 = Regex("^[0-9a-f]{64}$")

/** The ref format the backend issues (the scanner's check-api/ref.ts). */
private val REF = Regex("^c1\\.([bd])([sml])([01])([01])\\.([0-9a-z]{1,11})\\.([A-Za-z0-9_-]{22})\\.([A-Za-z0-9_-]{22})$")
private val CURSOR = Regex("^[0-9]{1,16}\\.[0-9a-f]{32}$")
private val PRICE_KEY = Regex("^check\\.[a-z0-9.]{1,40}$")
private val BAND = Regex("^[a-z][a-z-]{0,31}$")
private val SHARE_TOKEN = Regex("^[A-Za-z0-9_-]{43}$")
private const val MAX_SAFE = 9007199254740991L

private fun malformed(what: String, ref: String? = null) = WalletCheckException(
    VarnirErrorCode.CHECK_UNAVAILABLE,
    "The server answered $what in an unexpected shape.",
    serverCode = "malformed_response",
    ref = ref,
    retry = WalletCheckRetry.SAME_REF,
)

private fun isObj(v: JsonElement?) = v != null && v.isJsonObject
private fun prim(v: JsonElement?) = if (v != null && v.isJsonPrimitive) v.asJsonPrimitive else null
private fun isBool(v: JsonElement?) = prim(v)?.isBoolean == true
private fun isStrValue(v: JsonElement?, max: Int = 2000) = prim(v)?.isString == true && v!!.asString.length <= max
private fun longOf(v: JsonElement?): Long? {
    val p = prim(v) ?: return null
    if (!p.isNumber) return null
    val d = p.asBigDecimal
    if (d.stripTrailingZeros().scale() > 0) return null
    val b = d.toBigInteger()
    return if (b.abs() <= java.math.BigInteger.valueOf(MAX_SAFE)) b.toLong() else null
}
private fun isCount(v: JsonElement?) = longOf(v)?.let { it >= 0 } == true
private fun isMs(v: JsonElement?) = longOf(v)?.let { it > 0 } == true
private fun isScore(v: JsonElement?) = longOf(v)?.let { it in 0..100 } == true
private fun isBand(v: JsonElement?) = prim(v)?.isString == true && BAND.matches(v!!.asString)
private fun isNull(v: JsonElement?) = v == null || v.isJsonNull
private fun isNullOr(v: JsonElement?, test: (JsonElement?) -> Boolean) = v != null && (v.isJsonNull || test(v))
private fun depthOf(v: JsonElement?): WalletCheckDepth? =
    if (prim(v)?.isString == true) WalletCheckDepth.fromWire(v!!.asString) else null
private fun chainOf(v: JsonElement?): WalletCheckChain? =
    if (prim(v)?.isString == true) WalletCheckChain.fromWire(v!!.asString) else null

private fun str(o: JsonObject, name: String): String? = o.get(name)?.takeIf { prim(it)?.isString == true }?.asString

/** What a backend-issued ref prices, read from its public part (`c1.<code>.<notAfter base36>.<nonce>.<mac>`), or null. */
internal class ParsedRef(val depth: WalletCheckDepth, val size: WalletCheckSize, val multisig: Boolean, val premium: Boolean, val notAfter: Long)

internal fun parseCheckRef(ref: String): ParsedRef? {
    val m = REF.matchEntire(ref) ?: return null
    val notAfter = try {
        java.lang.Long.parseLong(m.groupValues[5], 36)
    } catch (_: NumberFormatException) {
        return null
    }
    if (notAfter > MAX_SAFE) return null
    return ParsedRef(
        depth = if (m.groupValues[1] == "b") WalletCheckDepth.BASIC else WalletCheckDepth.DEEP,
        size = when (m.groupValues[2]) {
            "s" -> WalletCheckSize.SMALL
            "m" -> WalletCheckSize.MEDIUM
            else -> WalletCheckSize.LARGE
        },
        multisig = m.groupValues[3] == "1",
        premium = m.groupValues[4] == "1",
        notAfter = notAfter,
    )
}

internal fun parseQuote(body: JsonElement?, asked: QuoteWalletCheckOptions): WalletCheckQuote {
    if (body == null || !body.isJsonObject) throw malformed("the quote")
    val b = body.asJsonObject
    val keysEl = b.get("priceKeys")
    val breakdownEl = b.get("breakdown")
    val ok = str(b, "depth") == asked.depth.wire &&
        str(b, "size") == asked.size.wire &&
        isBool(b.get("multisig")) && b.get("multisig").asBoolean == asked.multisig &&
        isBool(b.get("premium")) && b.get("premium").asBoolean == asked.premium &&
        str(b, "service") == "check" &&
        keysEl != null && keysEl.isJsonArray && keysEl.asJsonArray.size() in 1..8 &&
        keysEl.asJsonArray.all { prim(it)?.isString == true && PRICE_KEY.matches(it.asString) } &&
        breakdownEl != null && breakdownEl.isJsonArray && breakdownEl.asJsonArray.size() == keysEl.asJsonArray.size() &&
        breakdownEl.asJsonArray.withIndex().all { (i, x) ->
            isObj(x) && prim(x.asJsonObject.get("key"))?.isString == true &&
                x.asJsonObject.get("key").asString == keysEl.asJsonArray[i].asString && isCount(x.asJsonObject.get("credits"))
        } &&
        isCount(b.get("price")) && longOf(b.get("price"))!! >= 1 &&
        breakdownEl.asJsonArray.sumOf { longOf(it.asJsonObject.get("credits"))!! } == longOf(b.get("price")) &&
        isCount(b.get("cap")) && longOf(b.get("price"))!! <= longOf(b.get("cap"))!! &&
        prim(b.get("ref"))?.isString == true && REF.matches(b.get("ref").asString) &&
        isMs(b.get("notAfter")) && isMs(b.get("holdMs")) &&
        isNullOr(b.get("freeEligible")) { isBool(it) } &&
        isNullOr(b.get("freeReason")) { isStrValue(it, 32) } &&
        isNullOr(b.get("freeNextAt")) { isMs(it) } &&
        isStrValue(b.get("disclaimer")) && b.get("disclaimer").asString.isNotEmpty()
    if (!ok) throw malformed("the quote")
    val priceKeys = keysEl.asJsonArray.map { it.asString }
    val ref = parseCheckRef(b.get("ref").asString)
    // The ref must price what the quote says it prices.
    if (ref == null || ref.depth != asked.depth || ref.size != asked.size || ref.multisig != asked.multisig || ref.premium != asked.premium) {
        throw malformed("the quote")
    }
    if (asked.depth == WalletCheckDepth.BASIC && priceKeys != listOf("check.basic")) throw malformed("the quote")
    if (asked.depth == WalletCheckDepth.DEEP && priceKeys[0] != "check.deep.${asked.size.wire[0]}") throw malformed("the quote")
    return WalletCheckQuote(
        depth = asked.depth,
        size = asked.size,
        multisig = asked.multisig,
        premium = asked.premium,
        service = "check",
        priceKeys = priceKeys,
        breakdown = breakdownEl.asJsonArray.map { it.asJsonObject.get("key").asString to longOf(it.asJsonObject.get("credits"))!!.toInt() },
        price = longOf(b.get("price"))!!.toInt(),
        cap = longOf(b.get("cap"))!!.toInt(),
        ref = b.get("ref").asString,
        notAfter = longOf(b.get("notAfter"))!!,
        holdMs = longOf(b.get("holdMs"))!!,
        freeEligible = b.get("freeEligible").takeIf { !it.isJsonNull }?.asBoolean,
        freeReason = b.get("freeReason").takeIf { !it.isJsonNull }?.asString,
        freeNextAt = b.get("freeNextAt").takeIf { !it.isJsonNull }?.let { longOf(it) },
        disclaimer = b.get("disclaimer").asString,
    )
}

private fun isReport(r: JsonElement?): Boolean {
    if (!isObj(r)) return false
    val o = r!!.asJsonObject
    val s = o.get("score")
    val w = o.get("writer")
    val v = o.get("verification")
    return longOf(o.get("v")) == 1L &&
        chainOf(o.get("chain")) != null &&
        isTronAddress(str(o, "address")) &&
        depthOf(o.get("depth")) != null &&
        isMs(o.get("generatedAt")) &&
        isCount(o.get("engineVersion")) &&
        isObj(s) &&
        isNullOr(s!!.asJsonObject.get("value")) { isScore(it) } &&
        s.asJsonObject.get("band").let { it != null && (it.isJsonNull || (isObj(it) && isBand(it.asJsonObject.get("id")))) } &&
        s.asJsonObject.get("signals")?.isJsonArray == true &&
        s.asJsonObject.get("top3")?.isJsonArray == true &&
        isObj(w) &&
        isObj(w!!.asJsonObject.get("walletType")) &&
        isStrValue(w.asJsonObject.get("headline"), 400) &&
        w.asJsonObject.get("facts")?.isJsonArray == true &&
        w.asJsonObject.get("patterns")?.isJsonArray == true &&
        w.asJsonObject.get("changes")?.isJsonArray == true &&
        w.asJsonObject.get("caveats")?.isJsonArray == true &&
        isObj(v) &&
        isCount(v!!.asJsonObject.get("spotChecks")) &&
        isCount(v.asJsonObject.get("passed")) &&
        isBool(v.asJsonObject.get("verified")) &&
        isStrValue(o.get("disclaimer")) && o.get("disclaimer").asString.isNotEmpty()
}

/** Parses a check answer (POST /api/check, GET /api/check/report/:id). [address] pins which address the report must be about. */
internal fun parseResult(body: JsonElement?, address: String? = null, ref: String? = null, owner: Boolean = false): WalletCheckResult {
    fun bad() = malformed("the check", ref)
    if (body == null || !body.isJsonObject) throw bad()
    val b = body.asJsonObject
    val ok = prim(b.get("id"))?.isString == true && HEX32.matches(b.get("id").asString) &&
        isReport(b.get("report")) &&
        isNullOr(b.get("score")) { isScore(it) } &&
        isNullOr(b.get("band")) { isBand(it) } &&
        isBool(b.get("cached")) && isBool(b.get("older")) &&
        isNullOr(b.get("checkedAt")) { isMs(it) } &&
        depthOf(b.get("depth")) != null && depthOf(b.get("requestedDepth")) != null &&
        isCount(b.get("price")) &&
        isBool(b.get("charged")) && isBool(b.get("free")) && isBool(b.get("chargePending")) && isBool(b.get("verified")) &&
        (b.get("verificationNote") == null || isStrValue(b.get("verificationNote"), 400)) &&
        b.get("share")?.isJsonNull == true &&
        isStrValue(b.get("disclaimer")) && b.get("disclaimer").asString.isNotEmpty() &&
        (!owner || isBool(b.get("shared")))
    if (!ok) throw bad()
    val report = b.get("report").asJsonObject
    // The answer must agree with itself: the score and band the backend put in
    // the report are the ones it serves, and the report is about this address.
    val reportScore = report.getAsJsonObject("score")
    val reportBand = reportScore.get("band")?.takeIf { it.isJsonObject }?.asJsonObject?.get("id")?.asString
    if (reportScore.get("value") != b.get("score") || reportBand != b.get("band").takeIf { !it.isJsonNull }?.asString ||
        report.get("depth") != b.get("depth")
    ) throw bad()
    if (address != null && str(report, "address") != address) throw bad()
    val free = b.get("free").asBoolean
    val charged = b.get("charged").asBoolean
    val price = longOf(b.get("price"))!!
    if ((free && price != 0L) || (charged && free)) throw bad()
    return WalletCheckResult(
        id = b.get("id").asString,
        report = report,
        score = b.get("score").takeIf { !it.isJsonNull }?.asInt,
        band = b.get("band").takeIf { !it.isJsonNull }?.asString,
        cached = b.get("cached").asBoolean,
        older = b.get("older").asBoolean,
        checkedAt = b.get("checkedAt").takeIf { !it.isJsonNull }?.let { longOf(it) },
        depth = depthOf(b.get("depth"))!!,
        requestedDepth = depthOf(b.get("requestedDepth"))!!,
        price = price.toInt(),
        charged = charged,
        free = free,
        chargePending = b.get("chargePending").asBoolean,
        verified = b.get("verified").asBoolean,
        verificationNote = str(b, "verificationNote"),
        disclaimer = b.get("disclaimer").asString,
        ref = ref,
        shared = if (owner) b.get("shared").asBoolean else null,
    )
}

internal fun parsePage(body: JsonElement?, limit: Int): WalletCheckPage {
    if (body == null || !body.isJsonObject) throw malformed("the list")
    val b = body.asJsonObject
    val itemsEl = b.get("items")
    if (itemsEl == null || !itemsEl.isJsonArray || itemsEl.asJsonArray.size() > limit) throw malformed("the list")
    val cursor = b.get("nextCursor")
    if (!isNullOr(cursor) { prim(it)?.isString == true && CURSOR.matches(it!!.asString) }) throw malformed("the list")
    val items = itemsEl.asJsonArray.map { row ->
        val o = if (isObj(row)) row.asJsonObject else throw malformed("the list")
        val status = str(o, "status")
        val ok = prim(o.get("id"))?.isString == true && HEX32.matches(o.get("id").asString) &&
            chainOf(o.get("chain")) != null && isTronAddress(str(o, "address")) &&
            depthOf(o.get("depth")) != null && depthOf(o.get("requestedDepth")) != null &&
            isNullOr(o.get("score")) { isScore(it) } &&
            isNullOr(o.get("band")) { isBand(it) } &&
            isCount(o.get("credits")) && isBool(o.get("free")) && isBool(o.get("cached")) && isBool(o.get("shared")) &&
            (status == "charged" || status == "free" || status == "charge_pending") &&
            isNullOr(o.get("checkedAt")) { isMs(it) } && isMs(o.get("createdAt"))
        if (!ok) throw malformed("the list")
        WalletCheckSummary(
            id = o.get("id").asString,
            chain = chainOf(o.get("chain"))!!,
            address = o.get("address").asString,
            depth = depthOf(o.get("depth"))!!,
            requestedDepth = depthOf(o.get("requestedDepth"))!!,
            score = o.get("score").takeIf { !it.isJsonNull }?.asInt,
            band = o.get("band").takeIf { !it.isJsonNull }?.asString,
            credits = longOf(o.get("credits"))!!.toInt(),
            free = o.get("free").asBoolean,
            cached = o.get("cached").asBoolean,
            shared = o.get("shared").asBoolean,
            status = status!!,
            checkedAt = o.get("checkedAt").takeIf { !it.isJsonNull }?.let { longOf(it) },
            createdAt = longOf(o.get("createdAt"))!!,
        )
    }
    return WalletCheckPage(items, cursor!!.takeIf { !it.isJsonNull }?.asString)
}

internal fun parseShare(body: JsonElement?, id: String): WalletCheckShare {
    val o = if (isObj(body)) body!!.asJsonObject else throw malformed("the share link")
    val url = str(o, "url")
    val ok = str(o, "id") == id &&
        str(o, "token")?.let { SHARE_TOKEN.matches(it) } == true &&
        url != null && url.length <= 512 && (url.startsWith("http://") || url.startsWith("https://")) &&
        isMs(o.get("sharedAt"))
    if (!ok) throw malformed("the share link")
    return WalletCheckShare(id, o.get("token").asString, url!!, longOf(o.get("sharedAt"))!!)
}

// -- errors ------------------------------------------------------------------

/** The typed error for a backend refusal. */
internal fun walletCheckFailure(status: Int, body: JsonElement?, ref: String? = null, retryAfterMs: Long? = null): VarnirException {
    val b = if (isObj(body)) body!!.asJsonObject else JsonObject()
    val code = str(b, "error") ?: "unknown"
    val message = str(b, "message") ?: str(b, "error") ?: "The check service answered HTTP $status."
    fun e(c: VarnirErrorCode, retry: WalletCheckRetry, reasons: List<String> = emptyList(), after: Long? = null) =
        WalletCheckException(c, message, status, code, ref, retry, after, reasons)
    if (status == 429) {
        return e(VarnirErrorCode.RATE_LIMITED, if (ref != null) WalletCheckRetry.SAME_REF else WalletCheckRetry.LATER, after = retryAfterMs)
    }
    when (code) {
        "paused" -> return e(VarnirErrorCode.CHECK_NOT_ENABLED, WalletCheckRetry.LATER)
        "not_enabled", "not_allowed", "plan_not_allowed" -> return e(VarnirErrorCode.CHECK_NOT_ENABLED, WalletCheckRetry.NEVER)
        "busy" -> return e(VarnirErrorCode.CHECK_UNAVAILABLE, WalletCheckRetry.LATER)
        "quote_expired", "hold_expired", "hold_settled", "ref_used", "bad_ref" ->
            return e(VarnirErrorCode.QUOTE_EXPIRED, WalletCheckRetry.NEW_QUOTE)
        "hold_missing" -> return e(VarnirErrorCode.HOLD_REJECTED, WalletCheckRetry.SAME_REF)
        "hold_mismatch", "payment_failed" -> return e(VarnirErrorCode.HOLD_REJECTED, WalletCheckRetry.NEW_QUOTE)
        "invalid_upload", "data_mismatch", "too_large" -> {
            val list = (b.get("reasons")?.takeIf { it.isJsonArray } ?: b.get("errors")?.takeIf { it.isJsonArray })
                ?.asJsonArray?.filter { prim(it)?.isString == true }?.map { it.asString }?.take(10) ?: emptyList()
            return e(VarnirErrorCode.UPLOAD_REJECTED, WalletCheckRetry.NEW_QUOTE, list)
        }
        "in_progress" -> return e(VarnirErrorCode.CHECK_UNAVAILABLE, WalletCheckRetry.SAME_REF)
    }
    if (status == 400 || code == "bad_price") return VarnirException(VarnirErrorCode.VALIDATION, message)
    if (status == 401) return VarnirException(VarnirErrorCode.NOT_OWNER, message)
    if (status == 404) return VarnirException(VarnirErrorCode.NOT_FOUND, message)
    if (status == 409 && code == "not_shareable") return VarnirException(VarnirErrorCode.VALIDATION, message)
    return e(VarnirErrorCode.CHECK_UNAVAILABLE, WalletCheckRetry.SAME_REF)
}

/** The typed error for a Varnir.Plans holdService refusal (or a ledger outage). */
internal fun holdFailure(e: Throwable, ref: String): Throwable {
    if (e !is VarnirException) return e
    if (e.code == VarnirErrorCode.NODE_UNREACHABLE) {
        // The hold may or may not have landed; the same ref is a no-op if it did.
        return WalletCheckException(VarnirErrorCode.CHECK_UNAVAILABLE, e.message ?: "", serverCode = "ledger", ref = ref, retry = WalletCheckRetry.SAME_REF)
    }
    val m = (e.message ?: "").lowercase()
    fun mk(c: VarnirErrorCode, retry: WalletCheckRetry) = WalletCheckException(c, e.message ?: "", serverCode = "ledger", ref = ref, retry = retry)
    if (m.contains("not enough credits")) return mk(VarnirErrorCode.INSUFFICIENT_CREDITS, WalletCheckRetry.NEVER)
    if (m.contains("is switched off") || m.contains("is not open to the")) return mk(VarnirErrorCode.CHECK_NOT_ENABLED, WalletCheckRetry.NEVER)
    if (m.contains("hold request expired") || m.contains("too far ahead") || m.contains("do not match the current price")) {
        return mk(VarnirErrorCode.QUOTE_EXPIRED, WalletCheckRetry.NEW_QUOTE)
    }
    if (m.contains("holds may be open at once")) return mk(VarnirErrorCode.RATE_LIMITED, WalletCheckRetry.LATER)
    return mk(VarnirErrorCode.HOLD_REJECTED, WalletCheckRetry.NEW_QUOTE)
}

// -- the flow ----------------------------------------------------------------

/** What the flow needs from the client: kept narrow so the client keeps its keys. */
internal class WalletCheckContext(
    val identity: String,
    val apiBaseUrl: String,
    val transport: Transport,
    /** X-Varnir-* headers from the identity's own key over `routeTag\ntimestamp\nbody`; check routes pass `METHOD path+query`. */
    val sign: (routeTag: String, bodyText: String) -> Map<String, String>,
    /** Signs and submits Varnir.Plans holdService; returns the umid, throws the ledger's refusal. */
    val submitHold: (service: String, priceKeys: List<String>, credits: Int, ref: String, notAfter: Long) -> String,
    /** Waits between "hold placed" and "backend sees it" retries. */
    val retryDelayMs: Long,
    val clock: WalletCheckClock = WalletCheckClock(),
)

internal class ApiReply(val status: Int, val body: JsonElement?, val retryAfterMs: Long?)

private fun parseJsonOrNull(text: String): JsonElement? = try {
    JsonParser.parseString(text).takeIf { !it.isJsonNull || text.trim() == "null" }
} catch (_: Exception) {
    null
}

/** One call to the check API. A network failure becomes a [WalletCheckException] carrying [ref]. */
internal fun checkApi(ctx: WalletCheckContext, method: String, path: String, body: String? = null, ref: String? = null): ApiReply {
    val bodyText = body ?: ""
    val headers = LinkedHashMap<String, String>()
    if (body != null) headers["content-type"] = "application/json"
    // Signed over this request's own method, path and query, exactly as sent
    // (the backend recomputes it), so a signature cannot be replayed against
    // another report or read.
    headers.putAll(ctx.sign("$method $path", bodyText))
    val answer = try {
        ctx.transport.apiExchange(method, ctx.apiBaseUrl.trimEnd('/') + path, headers, body, Transport.DEFAULT_TIMEOUT)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw WalletCheckCancelledException(ref)
    } catch (e: Exception) {
        throw WalletCheckException(
            VarnirErrorCode.CHECK_UNAVAILABLE,
            "Couldn't reach the check service: ${e.message ?: e}",
            serverCode = "network",
            ref = ref,
            retry = WalletCheckRetry.SAME_REF,
        )
    }
    val retryAfter = answer.retryAfter?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() }
    return ApiReply(answer.status, parseJsonOrNull(answer.body), retryAfter)
}

private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

internal fun quoteWalletCheckFlow(ctx: WalletCheckContext, asked: QuoteWalletCheckOptions): WalletCheckQuote {
    if (asked.depth == WalletCheckDepth.BASIC && (asked.multisig || asked.premium || asked.size != WalletCheckSize.SMALL)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "Size, signer recovery and the premium model are Deep dive options.")
    }
    val q = StringBuilder("depth=").append(asked.depth.wire)
    if (asked.depth == WalletCheckDepth.DEEP) {
        q.append("&size=").append(asked.size.wire)
        q.append("&multisig=").append(if (asked.multisig) "1" else "0")
        q.append("&premium=").append(if (asked.premium) "1" else "0")
    }
    q.append("&identity=").append(encode(ctx.identity))
    val answer = checkApi(ctx, "GET", "/api/check/quote?$q")
    if (answer.status != 200) throw walletCheckFailure(answer.status, answer.body, null, answer.retryAfterMs)
    return parseQuote(answer.body, asked)
}

/** Parses a URL query into ordered pairs (decoded). */
private fun queryPairs(query: String?): MutableList<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    if (query.isNullOrEmpty()) return out
    for (part in query.split('&')) {
        if (part.isEmpty()) continue
        val i = part.indexOf('=')
        val k = URLDecoder.decode(if (i < 0) part else part.substring(0, i), StandardCharsets.UTF_8)
        val v = if (i < 0) "" else URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8)
        out.add(k to v)
    }
    return out
}

private fun setParam(pairs: MutableList<Pair<String, String>>, key: String, value: String) {
    val first = pairs.indexOfFirst { it.first == key }
    if (first < 0) {
        pairs.add(key to value)
    } else {
        pairs[first] = key to value
        pairs.removeAll { it.first == key && it !== pairs[first] && pairs.indexOf(it) != first }
    }
}

/**
 * Wraps the TronGrid fetch: on a 429/403 or a network error from TronGrid, this
 * and every later read go through the backend's signed proxy
 * (`GET /api/check/chain/...`), whose next-page links are turned back into
 * TronGrid ones so the reader's same-host rule still holds.
 */
internal fun withProxyFallback(ctx: WalletCheckContext, direct: WalletCheckFetch, chain: WalletCheckChain): WalletCheckFetch {
    val base = chain.trongridBase
    var viaProxy = false
    val proxy = WalletCheckFetch { url, _ ->
        val u = URI(url)
        val pairs = queryPairs(u.rawQuery)
        setParam(pairs, "identity", ctx.identity)
        if (chain != WalletCheckChain.TRON) setParam(pairs, "chain", chain.wire)
        val path = "/api/check/chain${u.rawPath}?" + pairs.joinToString("&") { "${encode(it.first)}=${encode(it.second)}" }
        val answer = ctx.transport.apiExchange(
            "GET", ctx.apiBaseUrl.trimEnd('/') + path, ctx.sign("GET $path", ""), null, Transport.DEFAULT_TIMEOUT,
        )
        if (answer.status !in 200..299) return@WalletCheckFetch WalletCheckHttpResponse(false, answer.status, null)
        val body = parseJsonOrNull(answer.body)
        val links = body?.takeIf { it.isJsonObject }?.asJsonObject?.get("meta")?.takeIf { it.isJsonObject }
            ?.asJsonObject?.get("links")?.takeIf { it.isJsonObject }?.asJsonObject
        val next = links?.get("next")
        if (links != null && next != null && prim(next)?.isString == true) {
            try {
                val n = URI(next.asString)
                val prefix = "/api/check/chain/"
                if (n.rawPath.startsWith(prefix)) {
                    val nextPairs = queryPairs(n.rawQuery)
                    nextPairs.removeAll { it.first == "chain" || it.first == "identity" }
                    val query = if (nextPairs.isEmpty()) "" else "?" + nextPairs.joinToString("&") { "${encode(it.first)}=${encode(it.second)}" }
                    links.addProperty("next", "$base/${n.rawPath.substring(prefix.length)}$query")
                } else {
                    links.remove("next")
                }
            } catch (_: Exception) {
                links.remove("next")
            }
        }
        WalletCheckHttpResponse(true, answer.status, body)
    }
    return WalletCheckFetch { url, headers ->
        if (!viaProxy) {
            try {
                val res = direct.get(url, headers)
                if (res.status != 429 && res.status != 403) return@WalletCheckFetch res
            } catch (e: WalletCheckCancelledException) {
                throw e
            } catch (_: Exception) {
                // a network error from TronGrid: fall through to the proxy
            }
            viaProxy = true
        }
        proxy.get(url, headers)
    }
}

private fun validateCheckOptions(opts: CheckWalletOptions) {
    fun fail(m: String): Nothing = throw VarnirException(VarnirErrorCode.VALIDATION, "checkWallet: $m")
    if (!isTronAddress(opts.address)) fail("address must be a TRON address (base58check, starts with T).")
    if (opts.maxPrice != null && opts.maxPrice < 1) fail("maxPrice must be a whole number of credits, 1 or more.")
    if (opts.ref != null) {
        val r = parseCheckRef(opts.ref) ?: fail("ref must be the ref of an earlier check (err.ref or result.ref).")
        if (opts.depth != null && r.depth != opts.depth) fail("ref was quoted for a ${r.depth.wire} check, not ${opts.depth.wire}.")
        if (opts.premium != null && r.premium != opts.premium) fail("ref was quoted with a different premium option.")
    }
    if (opts.premium == true && (opts.depth ?: WalletCheckDepth.BASIC) != WalletCheckDepth.DEEP) fail("premium is a Deep dive option.")
}

/** The whole wallet check; see this file's top comment. */
internal fun runWalletCheck(ctx: WalletCheckContext, defaultFetch: WalletCheckFetch, opts: CheckWalletOptions): WalletCheckResult {
    validateCheckOptions(opts)
    val maxPrice = opts.maxPrice
    val fromRef = opts.ref?.let { parseCheckRef(it) }
    val depth = fromRef?.depth ?: opts.depth ?: WalletCheckDepth.BASIC
    val premium = fromRef?.premium ?: opts.premium ?: false
    fun progress(p: CheckWalletProgress) = opts.onProgress?.invoke(p)
    fun checkAbort(ref: String? = null) {
        if (opts.isCancelled() || Thread.currentThread().isInterrupted) throw WalletCheckCancelledException(ref)
    }
    checkAbort()

    fun guard(price: Int, ref: String? = null) {
        if (maxPrice != null && price > maxPrice) throw PriceTooHighException(price, maxPrice, ref)
    }

    // 1. Quote. A retry prices its own ref's request; a new Deep dive guesses
    //    small and single-key first, so an obviously-too-expensive check is
    //    refused before the chain is read.
    progress(CheckWalletProgress("quote"))
    val first = if (fromRef != null) {
        QuoteWalletCheckOptions(fromRef.depth, fromRef.size, fromRef.multisig, fromRef.premium)
    } else {
        QuoteWalletCheckOptions(depth, WalletCheckSize.SMALL, false, premium)
    }
    var quote = quoteWalletCheckFlow(ctx, first)
    if (fromRef == null && quote.freeEligible != true) guard(quote.price)
    checkAbort()

    // 2. Read the chain from this host.
    val upload = try {
        fetchTronUpload(
            opts.address, depth, opts.chain,
            withProxyFallback(ctx, opts.fetch ?: defaultFetch, opts.chain),
            ctx.clock, opts.fetchOptions, opts.isCancelled,
        ) { p -> progress(CheckWalletProgress("read", read = p)) }
    } catch (e: WalletCheckCancelledException) {
        throw WalletCheckCancelledException(opts.ref)
    } catch (e: Exception) {
        throw WalletCheckException(
            VarnirErrorCode.CHECK_UNAVAILABLE, e.message ?: "Couldn't read the chain.",
            serverCode = "chain_read", ref = opts.ref, retry = WalletCheckRetry.SAME_REF,
        )
    }
    checkAbort(opts.ref)

    // 3. A new Deep dive is priced by what the read found.
    if (fromRef == null && depth == WalletCheckDepth.DEEP) {
        val size = WalletCheckSize.fromWire(walletCheckSize(upload))!!
        val multisig = isMultiKeyAccount(upload.getAsJsonObject("account"))
        if (size != quote.size || multisig != quote.multisig) {
            quote = quoteWalletCheckFlow(ctx, QuoteWalletCheckOptions(depth, size, multisig, premium))
        }
    }
    val ref = opts.ref ?: quote.ref
    val notAfter = fromRef?.notAfter ?: quote.notAfter

    var held = false
    fun hold() {
        guard(quote.price, ref)
        checkAbort(ref)
        progress(CheckWalletProgress("hold", ref = ref, credits = quote.price))
        try {
            ctx.submitHold("check", quote.priceKeys, quote.price, ref, notAfter)
        } catch (e: Exception) {
            val mapped = holdFailure(e, ref)
            // A retry whose ref was already captured or released: the run's stored
            // answer (or its refusal) is the backend's to give.
            if (!(fromRef != null && e is VarnirException && Regex("was already settled", RegexOption.IGNORE_CASE).containsMatchIn(e.message ?: ""))) {
                throw mapped
            }
        }
        held = true
    }

    // 4. The hold (skipped while free; a retry posts first and holds only if it must).
    if (fromRef == null && quote.freeEligible != true) hold()

    // 5. Run. A missing hold is placed once; a just-placed hold may take a
    //    moment to be visible to the backend's ledger read.
    val bodyObject = JsonObject().apply {
        addProperty("owner", ctx.identity)
        addProperty("depth", depth.wire)
        addProperty("ref", ref)
        add("upload", upload)
        if (opts.refresh != null) addProperty("refresh", opts.refresh)
    }
    val bodyText = checkGson.toJson(bodyObject)
    var attempt = 0
    while (true) {
        checkAbort(ref)
        progress(CheckWalletProgress("check", ref = ref))
        val answer = checkApi(ctx, "POST", "/api/check", bodyText, ref)
        if (answer.status == 200 || answer.status == 202) {
            val result = parseResult(answer.body, opts.address, ref)
            if (answer.status == 202 || result.chargePending) throw ChargePendingException(result, answer.status, ref)
            return result
        }
        val missing = answer.status == 409 && isObj(answer.body) && str(answer.body!!.asJsonObject, "error") == "hold_missing"
        if (missing && !held) {
            hold()
            // The reference's `for (attempt = 0; ; attempt++)` counts this pass too.
            attempt++
            continue
        }
        if (missing && attempt < 3) {
            try {
                ctx.clock.sleep(ctx.retryDelayMs * (attempt + 1))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw WalletCheckCancelledException(ref)
            }
            attempt++
            continue
        }
        throw walletCheckFailure(answer.status, answer.body, ref, answer.retryAfterMs)
    }
}

internal fun listWalletChecksFlow(ctx: WalletCheckContext, limit: Int, cursor: String?): WalletCheckPage {
    if (limit < 1 || limit > 50) throw VarnirException(VarnirErrorCode.VALIDATION, "listWalletChecks: limit must be 1 to 50.")
    if (cursor != null && !CURSOR.matches(cursor)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "listWalletChecks: cursor must be a nextCursor from an earlier page.")
    }
    val q = StringBuilder("identity=").append(encode(ctx.identity)).append("&limit=").append(limit)
    if (cursor != null) q.append("&cursor=").append(encode(cursor))
    val answer = checkApi(ctx, "GET", "/api/check/reports?$q")
    if (answer.status != 200) throw walletCheckFailure(answer.status, answer.body, null, answer.retryAfterMs)
    return parsePage(answer.body, limit)
}

private fun requireCheckId(id: String, method: String) {
    if (!HEX32.matches(id)) throw VarnirException(VarnirErrorCode.VALIDATION, "$method: id must be a check id (32 hex).")
}

internal fun getWalletCheckFlow(ctx: WalletCheckContext, id: String): WalletCheckResult? {
    requireCheckId(id, "getWalletCheck")
    val answer = checkApi(ctx, "GET", "/api/check/report/$id?identity=${encode(ctx.identity)}")
    if (answer.status == 404) return null
    if (answer.status != 200) throw walletCheckFailure(answer.status, answer.body, null, answer.retryAfterMs)
    val result = parseResult(answer.body, owner = true)
    if (result.id != id) throw malformed("the check")
    return result
}

internal fun shareWalletCheckFlow(ctx: WalletCheckContext, id: String): WalletCheckShare {
    requireCheckId(id, "shareWalletCheck")
    val answer = checkApi(ctx, "POST", "/api/check/report/$id/share", checkGson.toJson(JsonObject().apply { addProperty("owner", ctx.identity) }))
    if (answer.status != 200) throw walletCheckFailure(answer.status, answer.body, null, answer.retryAfterMs)
    return parseShare(answer.body, id)
}

internal fun revokeWalletCheckShareFlow(ctx: WalletCheckContext, id: String) {
    requireCheckId(id, "revokeWalletCheckShare")
    val answer = checkApi(ctx, "DELETE", "/api/check/report/$id/share?identity=${encode(ctx.identity)}")
    if (answer.status != 200) throw walletCheckFailure(answer.status, answer.body, null, answer.retryAfterMs)
    val b = answer.body
    if (!isObj(b) || str(b!!.asJsonObject, "id") != id || b.asJsonObject.get("shared")?.let { isBool(it) && !it.asBoolean } != true) {
        throw malformed("the share change")
    }
}

/** Whether `plans` and `plansConfig` are both set (64 hex): checks can sign their hold on this network. */
internal fun plansConfigured(plans: String?, plansConfig: String?): Boolean =
    plans != null && HEX64.matches(plans) && plansConfig != null && HEX64.matches(plansConfig)

// -- client methods ----------------------------------------------------------

private fun VarnirClient.walletCheckContext(method: String): WalletCheckContext {
    requireKey(method)
    // Checks are owner-only (spec 11): the hold is a Varnir.Plans owner entry,
    // so both it and every check request are signed with the identity's own
    // onboarding key, never an attached scoped key.
    val own = ownKeyPair()!!
    return WalletCheckContext(
        identity = identity,
        apiBaseUrl = config.apiBaseUrl,
        transport = transport,
        sign = { routeTag, bodyText -> apiKeyAuthHeaders(routeTag, bodyText, own) },
        submitHold = { service, priceKeys, credits, ref, notAfter ->
            val owner = LedgerObject().put("\$stream", identity).put("service", service)
            val keys = io.activeledger.sdk.json.JsonArray()
            for (k in priceKeys) keys.add(k)
            owner.put("priceKeys", keys).put("credits", credits).put("ref", ref).put("notAfter", notAfter)
            val tx = LedgerObject()
                .put("\$contract", contractRef(config.contract("plans")))
                // Exactly what Varnir.Plans runHoldService reads off `$i.owner`.
                .put("\$namespace", config.namespace)
                .put("\$entry", "holdService")
                .put("\$i", LedgerObject().put("owner", owner))
                .put("\$o", LedgerObject())
                .put("\$r", LedgerObject().put("config", config.contract("plansConfig")))
            Transactions.stampExpiry(tx)
            val response = submit(tx, identity)
            Json.str(response, "\$umid") ?: throw VarnirException(
                VarnirErrorCode.CONTRACT_REJECTED, "The ledger accepted the credit hold but returned no transaction id.",
            )
        },
        retryDelayMs = walletCheckRetryDelayMs,
        clock = walletCheckClock,
    )
}

/** Refuses before anything is sent when this network has no Plans ids to sign a hold against. */
private fun VarnirClient.requirePlans() {
    if (!plansConfigured(config.contracts["plans"], config.contracts["plansConfig"])) {
        throw WalletCheckException(
            VarnirErrorCode.CHECK_NOT_ENABLED,
            "Wallet checks are not set up for this network: the network config's contracts need plans and plansConfig " +
                "(Varnir.Plans and its config stream).",
        )
    }
}

/**
 * Checks a TRON wallet before you pay it: reads its recent history from this
 * host (TronGrid, keyless, paced; the scanner's signed proxy when TronGrid
 * rate-limits), pays for the check with a Varnir.Plans credit hold signed by
 * this identity's own key, and returns the report the backend writes, with its
 * Safety Score.
 *
 * Steps: validate the address (base58check) -> quote -> refuse if above
 * `maxPrice` -> read the chain -> (Deep) re-quote at the size found -> refuse if
 * above `maxPrice` -> sign and submit the hold (not for a free check) ->
 * `POST /api/check` -> the result. Nothing is charged unless the report is
 * stored; a failed check releases its hold.
 *
 * **Idempotent by `ref`.** Every error after the quote carries
 * [WalletCheckException.ref]; `checkWallet(CheckWalletOptions(address, ref = e.ref))`
 * resumes that same check and never charges twice.
 *
 * Errors: [WalletCheckException] (with the codes [VarnirErrorCode.CHECK_NOT_ENABLED],
 * [VarnirErrorCode.INSUFFICIENT_CREDITS], [VarnirErrorCode.QUOTE_EXPIRED],
 * [VarnirErrorCode.HOLD_REJECTED], [VarnirErrorCode.UPLOAD_REJECTED],
 * [VarnirErrorCode.RATE_LIMITED], [VarnirErrorCode.CHECK_UNAVAILABLE]),
 * [PriceTooHighException], [ChargePendingException] (carries the result), each
 * with `retry` guidance; [VarnirErrorCode.VALIDATION] for bad options, before
 * anything is sent. A cancelled check throws [WalletCheckCancelledException].
 *
 * The Safety Score is an internal indicator, not a regulated risk rating or
 * financial advice; show `result.disclaimer` with it.
 */
fun VarnirClient.checkWallet(options: CheckWalletOptions): WalletCheckResult {
    if (options.isCancelled()) throw WalletCheckCancelledException(null)
    requirePlans()
    val ctx = walletCheckContext("checkWallet")
    val defaultFetch = WalletCheckFetch { url, headers ->
        val answer = ctx.transport.apiExchange("GET", url, headers, null, Transport.DEFAULT_TIMEOUT)
        WalletCheckHttpResponse(answer.status in 200..299, answer.status, if (answer.status in 200..299) parseJsonOrNull(answer.body) else null)
    }
    return runWalletCheck(ctx, defaultFetch, options)
}

/** The price of a check and its ref, without reading the chain or holding anything. Owner-signed, so it says whether the check would be free. */
@JvmOverloads
fun VarnirClient.quoteWalletCheck(options: QuoteWalletCheckOptions = QuoteWalletCheckOptions()): WalletCheckQuote =
    quoteWalletCheckFlow(walletCheckContext("quoteWalletCheck"), options)

/** "My checks", newest first, without report bodies. Page with [WalletCheckPage.nextCursor]. */
@JvmOverloads
fun VarnirClient.listWalletChecks(limit: Int = 20, cursor: String? = null): WalletCheckPage =
    listWalletChecksFlow(walletCheckContext("listWalletChecks"), limit, cursor)

/** One of this identity's checks with its report, or null when there is none (another identity's check is null too). */
fun VarnirClient.getWalletCheck(id: String): WalletCheckResult? = getWalletCheckFlow(walletCheckContext("getWalletCheck"), id)

/** Turns a check's share link on (a new link replaces the old). The token is returned once. Only verified, complete reports can be shared. */
fun VarnirClient.shareWalletCheck(id: String): WalletCheckShare = shareWalletCheckFlow(walletCheckContext("shareWalletCheck"), id)

/** Turns a check's share link off. */
fun VarnirClient.revokeWalletCheckShare(id: String) = revokeWalletCheckShareFlow(walletCheckContext("revokeWalletCheckShare"), id)
