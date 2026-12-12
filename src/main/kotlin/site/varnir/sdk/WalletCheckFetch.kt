package site.varnir.sdk

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.math.BigInteger
import java.net.URI

// The wallet-check chain reader: reads a TRON address's recent history from
// TronGrid, from the SDK host's own IP, keyless, and builds the upload
// `POST /api/check` takes. A port of `wallet-check-fetch.ts`, itself a copy of
// the scanner's browser reader, kept equivalent in what it uploads: the backend
// validates the upload strictly and spot-checks it against the chain, so the
// readers must agree.
//
// TronGrid's keyless limit held about 1 request a second per IP when measured
// (2026-10-23), then a 2-second suspension (and 403s when hammered), so every
// request goes through one pacer that never starts more than `maxRps` requests
// in any second, and 429/403/5xx answers back off and retry.
//
// Token names and symbols are dropped here and never uploaded (they are a
// prompt-injection channel). A hard time budget (20 s Basic, 60 s Deep) returns
// whatever was read, flagged `partial: true`.

/** The chains a wallet check reads. [TRON_NILE] is Tron's testnet (drills). */
enum class WalletCheckChain(val wire: String) {
    TRON("tron"),
    TRON_NILE("tron-nile"),
    ;

    /** The USDT contract on this chain (Nile's test USDT for drills). */
    val usdt: String
        get() = when (this) {
            TRON -> "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"
            TRON_NILE -> "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf"
        }

    /** TronGrid's origin for this chain. */
    val trongridBase: String
        get() = when (this) {
            TRON -> "https://api.trongrid.io"
            TRON_NILE -> "https://nile.trongrid.io"
        }

    companion object {
        fun fromWire(value: String): WalletCheckChain? = entries.firstOrNull { it.wire == value }
    }
}

/** Basic reads 30 days; Deep dive reads 90 days. */
enum class WalletCheckDepth(val wire: String) {
    BASIC("basic"),
    DEEP("deep"),
    ;

    companion object {
        fun fromWire(value: String): WalletCheckDepth? = entries.firstOrNull { it.wire == value }
    }
}

/** One answer to a [WalletCheckFetch] GET. [body] is the parsed JSON, or null when the answer was not 2xx or not JSON. */
class WalletCheckHttpResponse(val ok: Boolean, val status: Int, val body: JsonElement?)

/** The GET the chain reader needs: a URL and optional headers. A network failure throws. */
fun interface WalletCheckFetch {
    fun get(url: String, headers: Map<String, String>): WalletCheckHttpResponse
}

/** What phase the chain read is in, for [CheckWalletOptions.onProgress]. */
data class WalletCheckProgress(val phase: String, val requests: Int, val page: Int)

/** Pacing and page caps for the chain read; the defaults suit TronGrid's keyless limit. */
data class WalletCheckFetchOptions(
    /** Hard cap: never more than this many request starts in any second. */
    val maxRps: Int = 3,
    /** The pace the read starts at (never above maxRps). */
    val startRps: Int = 1,
    /** The pace falls to this after rate-limit answers. */
    val minRps: Int = 1,
    /** Extra spacing on top of the 1 s window, for network jitter. */
    val rpsMarginMs: Long = 50,
    val budgetBasicMs: Long = 20_000,
    val budgetDeepMs: Long = 60_000,
    val windowDaysBasic: Int = 30,
    val windowDaysDeep: Int = 90,
    val transferPagesBasic: Int = 10,
    val transferPagesDeep: Int = 100,
    val txPagesBasic: Int = 3,
    val txPagesDeep: Int = 20,
    val pageSize: Int = 200,
    val maxRetries: Int = 3,
    /** TronGrid suspends for 2 s; a retry at exactly 2 s was still refused live. */
    val backoffMs: Long = 2_500,
    /** Counterparty accounts read on a Deep dive (the 30-day top 5 are always included). */
    val counterpartiesDeep: Int = 20,
    /** Top counterparties of the 30-day slice, read on both depths so the score matches. */
    val sliceCounterparties: Int = 5,
)

/** The chain reader's clock and sleeper, injectable for tests. */
internal class WalletCheckClock(
    val now: () -> Long = { System.currentTimeMillis() },
    val sleep: (Long) -> Unit = { Thread.sleep(it) },
)

/** Thrown when the caller cancelled the check ([CheckWalletOptions.isCancelled], or an interrupt). Carries the ref once one was quoted. */
class WalletCheckCancelledException(val ref: String?) : RuntimeException("The check was cancelled.")

private class OutOfTime : RuntimeException()

private const val DAY_MS = 86_400_000L
private const val SCORE_WINDOW_MS = 30 * DAY_MS
private const val B58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
private val HEX_TXID = Regex("^[0-9a-f]{64}$")
private val TRON_HEX = Regex("^41[0-9a-fA-F]{40}$")
private val DIGITS = Regex("^(0|[1-9][0-9]{0,39})$")
private val SIG_HEX = Regex("^[0-9a-fA-F]{130}$")
private val CONTRACT_TYPE = Regex("^[A-Za-z]{1,64}$")

internal val checkGson = GsonBuilder().disableHtmlEscaping().create()

/** The base58 string for [payload] with a double-SHA-256 checksum appended (a TRON/BTC address). */
internal fun base58checkEncode(payload: ByteArray): String {
    val sha = java.security.MessageDigest.getInstance("SHA-256")
    val checksum = sha.digest(sha.digest(payload)).copyOfRange(0, 4)
    val full = payload + checksum
    var n = BigInteger(1, full)
    val sb = StringBuilder()
    val fiftyEight = BigInteger.valueOf(58)
    while (n.signum() > 0) {
        val qr = n.divideAndRemainder(fiftyEight)
        sb.append(B58[qr[1].toInt()])
        n = qr[0]
    }
    for (b in full) {
        if (b.toInt() == 0) sb.append('1') else break
    }
    return sb.reverse().toString()
}

/** True for a well-formed TRON base58check address (`T...`, 34 characters, version byte 0x41, valid checksum). */
fun isTronAddress(address: String?): Boolean {
    if (address == null || address.length != 34 || address[0] != 'T') return false
    return try {
        val payload = Bitcoin.base58checkDecode(address)
        payload.size == 21 && payload[0] == 0x41.toByte()
    } catch (_: Exception) {
        false
    }
}

/** "41..." hex (42 chars) to base58check. Throws on malformed hex. */
internal fun tronHexToBase58(hex: String): String {
    require(TRON_HEX.matches(hex)) { "not a TRON hex address" }
    val lower = hex.lowercase()
    return base58checkEncode(ByteArray(21) { lower.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
}

private fun toTron(v: JsonElement?): String? {
    if (v == null || !v.isJsonPrimitive || !v.asJsonPrimitive.isString) return null
    val s = v.asString
    if (isTronAddress(s)) return s
    if (TRON_HEX.matches(s)) return tronHexToBase58(s)
    return null
}

/** A safe non-negative integer as a string, or a digit string of up to 40 digits, else null. */
private fun digits(v: JsonElement?): String? {
    if (v == null || !v.isJsonPrimitive) return null
    val p = v.asJsonPrimitive
    if (p.isNumber) {
        val d = p.asBigDecimal
        return if (d.signum() >= 0 && d.stripTrailingZeros().scale() <= 0 && d <= java.math.BigDecimal(9007199254740991L)) d.toBigInteger().toString() else null
    }
    if (p.isString && DIGITS.matches(p.asString)) return p.asString
    return null
}

private fun safeLong(v: JsonElement?): Long? {
    if (v == null || !v.isJsonPrimitive || !v.asJsonPrimitive.isNumber) return null
    val d = v.asBigDecimal
    if (d.stripTrailingZeros().scale() > 0) return null
    val l = d.toBigInteger()
    return if (l.abs() <= BigInteger.valueOf(9007199254740991L)) l.toLong() else null
}

private fun obj(v: JsonElement?): JsonObject? = if (v != null && v.isJsonObject) v.asJsonObject else null

private fun transferRow(txid: String, ts: Long, token: String, from: String, to: String, amount: String): JsonObject =
    JsonObject().apply {
        addProperty("txid", txid); addProperty("ts", ts); addProperty("token", token)
        addProperty("from", from); addProperty("to", to); addProperty("amount", amount)
    }

private fun normaliseTransfer(row: JsonElement, address: String, from: Long, to: Long): JsonObject? {
    val r = obj(row) ?: return null
    if (r.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "Transfer") return null
    val txid = r.get("transaction_id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.lowercase() ?: ""
    val ts = safeLong(r.get("block_timestamp"))
    val token = toTron(obj(r.get("token_info"))?.get("address"))
    val f = toTron(r.get("from"))
    val t = toTron(r.get("to"))
    val amount = digits(r.get("value"))
    if (!HEX_TXID.matches(txid) || ts == null || ts < from || ts > to) return null
    if (token == null || f == null || t == null || amount == null || (f != address && t != address)) return null
    return transferRow(txid, ts, token, f, t, amount)
}

private fun normaliseTx(row: JsonElement, address: String, from: Long, to: Long): JsonObject? {
    val r = obj(row) ?: return null
    val rawData = obj(r.get("raw_data")) ?: return null
    val contracts = rawData.get("contract")
    if (contracts == null || !contracts.isJsonArray) return null
    val c = obj(contracts.asJsonArray.firstOrNull()) ?: return null
    val type = c.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    if (type == null || !CONTRACT_TYPE.matches(type)) return null
    val value = obj(obj(c.get("parameter"))?.get("value")) ?: JsonObject()
    val txid = r.get("txID")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.lowercase() ?: ""
    val ts = safeLong(r.get("block_timestamp"))
    if (!HEX_TXID.matches(txid) || ts == null || ts < from || ts > to) return null
    if (toTron(value.get("owner_address")) != address) return null
    val dest = when (type) {
        "TransferContract" -> toTron(value.get("to_address"))
        "TriggerSmartContract" -> toTron(value.get("contract_address"))
        else -> null
    }
    val signatures = JsonArray()
    r.get("signature")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString && SIG_HEX.matches(it.asString) }
        ?.take(5)?.forEach { signatures.add(it.asString.lowercase()) }
    val ret = r.get("ret")?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.let { obj(it)?.get("contractRet") }
    return JsonObject().apply {
        addProperty("txid", txid)
        addProperty("ts", ts)
        addProperty("type", type)
        addProperty("from", address)
        add("to", if (dest != null) JsonPrimitive(dest) else JsonNull.INSTANCE)
        add("amount_sun", if (type == "TransferContract") digits(value.get("amount"))?.let { JsonPrimitive(it) } ?: JsonNull.INSTANCE else JsonNull.INSTANCE)
        addProperty("ok", ret != null && ret.isJsonPrimitive && ret.asJsonPrimitive.isString && ret.asString == "SUCCESS")
        add("signatures", signatures)
    }
}

private fun normalisePermission(v: JsonElement?, id: Int): JsonObject? {
    val p = obj(v) ?: return null
    val keysEl = p.get("keys")
    if (keysEl == null || !keysEl.isJsonArray) return null
    val keys = JsonArray()
    for (k in keysEl.asJsonArray) {
        val ko = obj(k) ?: continue
        val address = toTron(ko.get("address")) ?: continue
        val weight = safeLong(ko.get("weight")) ?: continue
        if (weight < 1) continue
        keys.add(JsonObject().apply { addProperty("address", address); addProperty("weight", weight) })
    }
    if (keys.size() == 0) return null
    val thresholdRaw = safeLong(p.get("threshold"))
    val threshold = if (thresholdRaw != null && thresholdRaw >= 1) thresholdRaw else 1L
    val pid = safeLong(p.get("id")) ?: id.toLong()
    val limited = JsonArray()
    keys.take(5).forEach { limited.add(it) }
    return JsonObject().apply { addProperty("id", pid); addProperty("threshold", threshold); add("keys", limited) }
}

private fun selfPermission(address: String, id: Int): JsonObject = JsonObject().apply {
    addProperty("id", id); addProperty("threshold", 1)
    add("keys", JsonArray().apply { add(JsonObject().apply { addProperty("address", address); addProperty("weight", 1) }) })
}

private fun normaliseAccount(a: JsonElement?, address: String, usdt: String): JsonObject {
    val acc = obj(a)
    if (acc == null) {
        return JsonObject().apply {
            addProperty("activated", false); add("create_time", JsonNull.INSTANCE)
            addProperty("balance_sun", "0"); addProperty("usdt_balance", "0")
            add("owner", JsonNull.INSTANCE); add("active", JsonArray()); add("last_before_window", JsonNull.INSTANCE)
        }
    }
    val owner = normalisePermission(acc.get("owner_permission"), 0) ?: selfPermission(address, 0)
    val active = JsonArray()
    acc.get("active_permission")?.takeIf { it.isJsonArray }?.asJsonArray?.forEachIndexed { i, p ->
        if (active.size() < 8) normalisePermission(p, 2 + i)?.let { active.add(it) }
    }
    var usdtBalance = "0"
    acc.get("trc20")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { entry ->
        val e = obj(entry)
        if (e != null && e.has(usdt)) usdtBalance = digits(e.get(usdt)) ?: "0"
    }
    val createTime = safeLong(acc.get("create_time"))
    return JsonObject().apply {
        addProperty("activated", true)
        add("create_time", if (createTime != null && createTime > 0) JsonPrimitive(createTime) else JsonNull.INSTANCE)
        addProperty("balance_sun", digits(acc.get("balance")) ?: "0")
        addProperty("usdt_balance", usdtBalance)
        add("owner", owner)
        add("active", if (active.size() > 0) active else JsonArray().apply { add(selfPermission(address, 2)) })
        add("last_before_window", JsonNull.INSTANCE)
    }
}

/** True when the account has more than one key on its owner or any active permission (the Deep dive signer add-on applies). */
internal fun isMultiKeyAccount(account: JsonObject): Boolean {
    fun keyCount(p: JsonElement?) = obj(p)?.get("keys")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
    if (keyCount(account.get("owner")) > 1) return true
    return account.get("active")?.takeIf { it.isJsonArray }?.asJsonArray?.any { keyCount(it) > 1 } == true
}

/** A Deep dive's price size for the transfers the read found (decision D1: up to 1,000 small, up to 5,000 medium, else large). */
internal fun walletCheckSize(upload: JsonObject): String {
    val n = upload.get("transfers").asJsonArray.size()
    return if (n <= 1_000) "small" else if (n <= 5_000) "medium" else "large"
}

private fun topCounterparties(rows: List<JsonObject>, address: String, n: Int): List<String> {
    val counts = LinkedHashMap<String, Int>()
    for (t in rows) {
        val from = t.get("from").asString
        val cp = if (from == address) t.get("to").asString else from
        if (cp == address) continue
        counts[cp] = (counts[cp] ?: 0) + 1
    }
    return counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(n)
        .map { it.key }
}

private fun pickCounterparties(
    transfers: List<JsonObject>,
    address: String,
    to: Long,
    depth: WalletCheckDepth,
    opt: WalletCheckFetchOptions,
): List<String> {
    val sliceFrom = to - SCORE_WINDOW_MS
    val out = topCounterparties(transfers.filter { it.get("ts").asLong >= sliceFrom }, address, opt.sliceCounterparties).toMutableList()
    if (depth == WalletCheckDepth.DEEP) {
        for (cp in topCounterparties(transfers, address, opt.counterpartiesDeep)) if (cp !in out) out.add(cp)
    }
    val cap = maxOf(opt.sliceCounterparties, if (depth == WalletCheckDepth.DEEP) opt.counterpartiesDeep else opt.sliceCounterparties)
    return out.take(cap)
}

/**
 * Reads [address]'s history for a [depth] check and returns the upload (the
 * exact JSON `POST /api/check` takes under `upload`). Throws only when the
 * account itself cannot be read.
 */
internal fun fetchTronUpload(
    address: String,
    depth: WalletCheckDepth,
    chain: WalletCheckChain,
    fetch: WalletCheckFetch,
    clock: WalletCheckClock,
    options: WalletCheckFetchOptions,
    isCancelled: () -> Boolean,
    onProgress: ((WalletCheckProgress) -> Unit)?,
): JsonObject {
    require(isTronAddress(address)) { "Not a TRON address." }
    val base = chain.trongridBase
    val usdt = chain.usdt
    val deep = depth == WalletCheckDepth.DEEP
    val started = clock.now()
    val deadline = started + (if (deep) options.budgetDeepMs else options.budgetBasicMs)
    val to = started
    val from = to - (if (deep) options.windowDaysDeep else options.windowDaysBasic) * DAY_MS
    val maxTransferPages = if (deep) options.transferPagesDeep else options.transferPagesBasic
    val maxTxPages = if (deep) options.txPagesDeep else options.txPagesBasic
    val starts = mutableListOf<Long>()
    var requests = 0
    // Starts at startRps and halves on each 429/403, down to minRps. A 429
    // costs 2.5 s or more, so starting slow is faster.
    var rate = minOf(options.startRps, options.maxRps).toDouble()
    var partial = false
    var truncated = false

    fun checkAbort() {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw WalletCheckCancelledException(null)
    }

    fun doSleep(ms: Long) {
        try {
            clock.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw WalletCheckCancelledException(null)
        }
    }

    /** Waits until a request may start without breaking maxRps, within the budget. */
    fun pace() {
        while (true) {
            checkAbort()
            val t = clock.now()
            if (t >= deadline) throw OutOfTime()
            // Two rules: never maxRps starts in any (1 s + margin) window, and an
            // even gap between starts (bursting tripped the keyless limiter live).
            val recent = starts.filter { it > t - 1000 - options.rpsMarginMs }
            val last = starts.lastOrNull()
            val gap = 1000.0 / rate + options.rpsMarginMs
            val waitWindow = if (recent.size < options.maxRps) 0.0 else recent[recent.size - options.maxRps] + 1000.0 + options.rpsMarginMs - t
            val waitGap = if (last == null) 0.0 else last + gap - t
            val wait = maxOf(waitWindow, waitGap)
            if (wait <= 0) {
                starts.add(t)
                return
            }
            if (t + wait >= deadline) throw OutOfTime()
            doSleep(maxOf(1L, Math.ceil(wait).toLong()))
        }
    }

    /** One GET with pacing and back-off. Null on a non-retryable failure. */
    fun get(url: String, phase: String, page: Int): JsonObject? {
        var attempt = 0
        while (true) {
            pace()
            var status = 0
            var body: JsonElement? = null
            try {
                val res = fetch.get(url, emptyMap())
                status = res.status
                if (res.ok) body = res.body
            } catch (e: WalletCheckCancelledException) {
                throw e
            } catch (_: Exception) {
                status = 0 // network error: retry
            }
            requests += 1
            onProgress?.invoke(WalletCheckProgress(phase, requests, page))
            checkAbort()
            if (status in 200..299) return obj(body)
            if (status == 429 || status == 403) rate = maxOf(options.minRps.toDouble(), rate / 2)
            val retryable = status == 0 || status == 429 || status == 403 || status >= 500
            if (!retryable || attempt >= options.maxRetries) return null
            val wait = options.backoffMs * (1L shl attempt)
            if (clock.now() + wait >= deadline) throw OutOfTime()
            doSleep(wait)
            attempt++
        }
    }

    fun sameHost(next: JsonElement?): Boolean {
        if (next == null || !next.isJsonPrimitive || !next.asJsonPrimitive.isString) return false
        return try {
            val a = URI(next.asString)
            val b = URI(base)
            a.scheme == b.scheme && a.host == b.host && a.port == b.port
        } catch (_: Exception) {
            false
        }
    }

    fun nextLink(body: JsonObject): JsonElement? = obj(obj(body.get("meta"))?.get("links"))?.get("next")
    fun hasNext(body: JsonObject): Boolean = obj(obj(body.get("meta"))?.get("links"))?.has("next") == true

    // 1. The account. Without it nothing can be said, so failure is an error.
    val accountBody = try {
        get("$base/v1/accounts/$address", "account", 1)
    } catch (_: OutOfTime) {
        throw IllegalStateException("Couldn't read the account in time.")
    }
    val accountData = accountBody?.get("data")
    if (accountBody == null || accountData == null || !accountData.isJsonArray) {
        throw IllegalStateException("Couldn't read the account from TronGrid.")
    }
    val account = normaliseAccount(accountData.asJsonArray.firstOrNull(), address, usdt)

    val transfers = mutableListOf<JsonObject>()
    val outgoing = mutableListOf<JsonObject>()
    val counterparties = JsonObject()

    try {
        // 2. USDT transfers in the window, newest first.
        var url: String? = "$base/v1/accounts/$address/transactions/trc20?limit=${options.pageSize}&contract_address=$usdt&min_timestamp=$from"
        val seen = HashSet<String>()
        var page = 1
        while (url != null) {
            if (page > maxTransferPages) {
                truncated = true
                break
            }
            val body = get(url, "transfers", page)
            val data = body?.get("data")
            if (body == null || data == null || !data.isJsonArray) {
                partial = true
                break
            }
            for (row in data.asJsonArray) {
                val t = normaliseTransfer(row, address, from, to) ?: continue
                val key = "${t.get("txid").asString}|${t.get("token").asString}|${t.get("from").asString}|${t.get("to").asString}|${t.get("amount").asString}"
                if (!seen.add(key)) continue
                transfers.add(t)
            }
            if (!hasNext(body)) {
                url = null
            } else if (sameHost(nextLink(body))) {
                url = nextLink(body)!!.asString
            } else {
                partial = true
                url = null
            }
            page++
        }

        // 3. Lifetime fact: the newest USDT transfer before the window.
        val before = get(
            "$base/v1/accounts/$address/transactions/trc20?limit=1&contract_address=$usdt&max_timestamp=${from - 1}",
            "before-window", 1,
        )
        val beforeData = before?.get("data")
        if (before != null && beforeData != null && beforeData.isJsonArray) {
            val ts = safeLong(obj(beforeData.asJsonArray.firstOrNull())?.get("block_timestamp"))
            account.add("last_before_window", if (ts != null && ts < from) JsonPrimitive(ts) else JsonNull.INSTANCE)
        } else {
            partial = true
        }

        // 4. Native transactions sent by the address.
        url = "$base/v1/accounts/$address/transactions?only_from=true&limit=${options.pageSize}&min_timestamp=$from"
        val seenTx = HashSet<String>()
        page = 1
        while (url != null) {
            if (page > maxTxPages) {
                truncated = true
                break
            }
            val body = get(url, "txs", page)
            val data = body?.get("data")
            if (body == null || data == null || !data.isJsonArray) {
                partial = true
                break
            }
            for (row in data.asJsonArray) {
                val t = normaliseTx(row, address, from, to) ?: continue
                if (!seenTx.add(t.get("txid").asString)) continue
                outgoing.add(t)
            }
            if (!hasNext(body)) {
                url = null
            } else if (sameHost(nextLink(body))) {
                url = nextLink(body)!!.asString
            } else {
                partial = true
                url = null
            }
            page++
        }

        // 5. One level of counterparty accounts.
        transfers.sortByDescending { it.get("ts").asLong }
        for (cp in pickCounterparties(transfers, address, to, depth, options)) {
            val body = get("$base/v1/accounts/$cp", "counterparties", 1)
            val data = body?.get("data")
            if (body == null || data == null || !data.isJsonArray) {
                partial = true
                continue
            }
            val a = data.asJsonArray.firstOrNull()
            val ct = if (a != null && a.isJsonObject) safeLong(a.asJsonObject.get("create_time")) else null
            counterparties.add(
                cp,
                JsonObject().apply {
                    addProperty("activated", a != null && a.isJsonObject)
                    add("create_time", if (ct != null && ct > 0 && ct <= to) JsonPrimitive(ct) else JsonNull.INSTANCE)
                },
            )
        }
    } catch (_: OutOfTime) {
        partial = true
    }

    transfers.sortByDescending { it.get("ts").asLong }
    outgoing.sortByDescending { it.get("ts").asLong }
    return JsonObject().apply {
        addProperty("v", 1)
        addProperty("chain", chain.wire)
        addProperty("address", address)
        addProperty("depth", depth.wire)
        addProperty("fetched_at", clock.now())
        add("window", JsonObject().apply { addProperty("from", from); addProperty("to", to) })
        add("account", account)
        add("transfers", JsonArray().apply { transfers.forEach { add(it) } })
        add("outgoing_txs", JsonArray().apply { outgoing.forEach { add(it) } })
        add("counterparties", counterparties)
        addProperty("truncated", truncated)
        addProperty("partial", partial)
    }
}
