package site.varnir.sdk

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Whether tag-free tenancy fees (`tenantFeeFromIdentity` on Varnir.CryptoTransfer) are on, read from the public ledger
 * nodes. Port of the TypeScript SDK's `src/tag-free-switch.ts` (shared vectors `pay-invoice-mb.json` `switchReads`).
 *
 * The switch is contract data: each node serves `<CryptoTransfer id>:data` to `POST /a/stream`, the switch at
 * `data.tenantFeeFromIdentity`; the contract reads it as on only when `enabled` is exactly `true`. Contract data is
 * node-local and the ledger decides by majority, so this answers ON only when MORE THAN HALF of the configured nodes
 * each serve a document with `enabled == true`. Anything else is OFF: a node that does not answer, times out, answers
 * too much, serves no such document, or reads off; no nodes configured; a contract id that is not 64 hex. A node
 * listed twice (the same URL) is asked and counted once.
 *
 * Never throws. Answers are cached per (contract id, node list) for [CACHE_MS], in memory only; a read no node
 * answered is OFF, cached for [FAILED_CACHE_MS] only. `fresh = true` skips the cached answer and asks the nodes now (a
 * signer's last check before signing); it still fails closed and still stores what it read.
 */
object TagFreeSwitch {
    /** How long an answer (ON or OFF) is reused before the nodes are asked again. */
    const val CACHE_MS: Long = 120_000
    /** How long a read that no node answered (OFF) is reused: short, so a recovered node set is read again soon. */
    const val FAILED_CACHE_MS: Long = 30_000
    /** Per-node wait for the switch read; the nodes are asked at once, so this bounds the whole read. */
    const val TIMEOUT_MS: Long = 5_000

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val cache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    /** Forgets every cached answer (tests, or a caller that must read afresh). */
    @JvmStatic
    fun clearCache() = cache.clear()

    /** One node's reply (null: no answer): whether it serves the `:data` document with the switch exactly on. */
    private fun readsOn(reply: List<JsonElement>?, dataId: String): Boolean = try {
        val doc = reply?.firstOrNull { d ->
            d.isJsonObject && d.asJsonObject.get("_id")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == dataId } == true
        }?.asJsonObject
        val data = doc?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val sw = data?.get("tenantFeeFromIdentity")?.takeIf { it.isJsonObject }?.asJsonObject
        val enabled = sw?.get("enabled")
        enabled != null && enabled.isJsonPrimitive && enabled.asJsonPrimitive.isBoolean && enabled.asBoolean
    } catch (_: Throwable) {
        false
    }

    /** One node asked: its reply array, or null for no answer (any failure, a non-2xx, junk, or too much). */
    private fun ask(transport: Transport, node: String, body: String, timeoutMs: Long): List<JsonElement>? = try {
        val (status, text) = transport.postStream(node, body, Duration.ofMillis(timeoutMs))
        if (status !in 200..299) {
            null
        } else {
            val count = NodeRead.countValues(text)
            if (count == null || count > NodeRead.MAX_VALUES) null
            else NodeRead.parseStrict(text)?.takeIf { it.isJsonArray }?.asJsonArray?.toList()
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * True only when more than half of [nodes] serve `<cryptoTransferId>:data` with `tenantFeeFromIdentity.enabled`
     * exactly `true` (see the object doc). Cached; never throws; fails closed (false).
     */
    @JvmStatic
    @JvmOverloads
    fun readFromNodes(
        transport: Transport,
        nodes: List<String>,
        cryptoTransferId: String?,
        fresh: Boolean = false,
        timeoutMs: Long = TIMEOUT_MS,
        now: () -> Long = { System.currentTimeMillis() },
    ): Boolean = try {
        // One vote per node: the same URL listed twice is asked once and counted once.
        val unique = nodes.distinct()
        if (cryptoTransferId == null || !HEX64.matches(cryptoTransferId) || unique.isEmpty()) {
            false
        } else {
            val key = "$cryptoTransferId|${unique.joinToString(",")}"
            val hit = cache[key]
            if (hit != null && now() < hit.second && !fresh) {
                hit.first
            } else {
                val dataId = "$cryptoTransferId:data"
                val body = GsonObject().apply { add("\$streams", JsonArray().also { it.add(dataId) }) }.toString()
                val pool = Executors.newFixedThreadPool(unique.size) { r -> Thread(r, "varnir-tag-free-switch").apply { isDaemon = true } }
                val replies = try {
                    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                    unique.map { node -> pool.submit(Callable { ask(transport, node, body, timeoutMs) }) }.map { f ->
                        try {
                            f.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                        } catch (_: Throwable) {
                            f.cancel(true)
                            null
                        }
                    }
                } finally {
                    pool.shutdownNow()
                }
                if (replies.all { it == null }) {
                    // No node answered at all: OFF, remembered only briefly.
                    cache[key] = false to now() + FAILED_CACHE_MS
                    false
                } else {
                    val on = replies.count { readsOn(it, dataId) } * 2 > unique.size
                    cache[key] = on to now() + CACHE_MS
                    on
                }
            }
        }
    } catch (_: Throwable) {
        false
    }
}
