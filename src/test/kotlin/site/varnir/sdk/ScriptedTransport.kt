package site.varnir.sdk

import java.io.IOException
import java.time.Duration

/** One scripted answer: an HTTP status, the body text and any response headers. */
internal data class Reply(val status: Int, val text: String, val headers: Map<String, String> = emptyMap())

/** One request this client issued, as the shared vectors describe it. */
internal data class Seen(
    val verb: String,
    /** `gateway`, `api` or `ledger` (a ledger submit). */
    val base: String,
    val path: String,
    val body: String?,
    /** Request header NAMES (never values), as the request vectors record them. */
    val headerNames: List<String>,
    /** `X-Varnir-Api-Key`'s value, for the requests that record which key signs. */
    val apiKeyHeader: String? = null,
)

/**
 * A scripted transport for the shared request and result vectors.
 *
 * Every gateway and API request is recorded, one entry per host tried (so a
 * failover walk shows as one request per gateway - the results vectors count
 * them). A GET with no scripted answer is a DEAD gateway: it is recorded and
 * the next host is tried, exactly like a refused connection. Ledger submits
 * are answered by [ledgerHandler] (the scripted queue by default); one with no
 * answer is a dead node.
 *
 * Substituting the transport's seams, not the JDK client, keeps the real
 * failover, parsing and commit rules in the test path.
 */
internal class ScriptedTransport(
    private val apiBase: String,
    /** GET (and DELETE) answers by path, in order; the last repeats. */
    private val reads: Map<String, List<Reply>> = emptyMap(),
    /** Gateway and API POST/PUT answers by path. */
    private val posts: Map<String, List<Reply>> = emptyMap(),
    ledger: List<String> = emptyList(),
    /** Overrides the ledger queue: given the submitted body, the answer, or null for a dead node. */
    private val ledgerHandler: ((String) -> String?)? = null,
    /** Overrides the gateway answer for a path, before [reads]: a status and body, or null to defer. */
    private val gatewayOverride: ((String) -> Reply?)? = null,
) : Transport() {

    val seen = mutableListOf<Seen>()

    /** The node base URL of every ledger submit, in order (the entry-node routing checks read it). */
    val ledgerBases = mutableListOf<String>()
    private val counters = HashMap<String, Int>()
    private val ledgerQueue = ArrayDeque(ledger)

    /** The signing public key's header value names, mapped to the labels the vectors use. */
    var apiKeyLabels: Map<String, String> = emptyMap()

    private fun next(table: Map<String, List<Reply>>, kind: String, path: String): Reply? {
        val queue = table[path] ?: return null
        val index = counters.merge("$kind $path", 1, Int::plus)!! - 1
        return queue[minOf(index, queue.size - 1)]
    }

    private fun reply(verb: String, path: String): Reply? {
        gatewayOverride?.invoke(path)?.let { return it }
        return if (verb == "POST" || verb == "PUT") next(posts, verb, path) else next(reads, "GET", path)
    }

    /**
     * One gateway host's answer. Scripted here, below [walk] and [walkChecked],
     * so the real walking rules (a GET moves on at a 5xx, a POST never moves
     * on because of a status) are what the vectors test.
     */
    override fun gatewayExchange(baseUrl: String, suffix: String, body: String?): Pair<Int, String> {
        val verb = if (body == null) "GET" else "POST"
        seen.add(Seen(verb, "gateway", suffix, body, if (body != null) listOf("content-type") else emptyList()))
        val r = reply(verb, suffix) ?: throw IOException("simulated failure for $baseUrl")
        return r.status to r.text
    }

    override fun sendOnce(baseUrl: String, path: String, body: String): String {
        seen.add(Seen("POST", "ledger", path, body, listOf("content-type")))
        ledgerBases.add(baseUrl)
        val answer = if (ledgerHandler != null) ledgerHandler.invoke(body) else ledgerQueue.removeFirstOrNull()
        return answer ?: throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "simulated failure for $baseUrl")
    }

    /**
     * A node read (an on-ledger transfer's own-stream read, tag-free fees B7): recorded as the reference's fetch stub
     * records it (a gateway-path POST; its fetch adds the User-Agent itself, so only these two names), then no answer
     * from that node, as the reference's recorder answers it.
     */
    override fun postStream(baseUrl: String, body: String, timeout: Duration): Pair<Int, String> {
        seen.add(Seen("POST", "gateway", "/a/stream", body, listOf("Accept", "Content-Type")))
        throw IOException("recorded")
    }

    override fun apiExchange(method: String, url: String, headers: Map<String, String>, body: String?, timeout: Duration): ApiAnswer {
        val path = url.removePrefix(apiBase.trimEnd('/'))
        val keyHeader = headers["X-Varnir-Api-Key"]
        seen.add(
            Seen(
                method, "api", path, body,
                headers.keys.sorted(),
                keyHeader?.let { apiKeyLabels[it] ?: it },
            ),
        )
        val r = reply(method, path) ?: throw IOException("simulated failure for $url")
        return ApiAnswer(r.status, r.text, r.headers["retry-after"])
    }

    override fun apiPostStatus(url: String, headers: Map<String, String>, body: String, timeout: Duration): Int {
        val path = url.removePrefix(apiBase.trimEnd('/'))
        seen.add(Seen("POST", "api", path, body, headers.keys.sorted(), headers["X-Varnir-Api-Key"]?.let { apiKeyLabels[it] ?: it }))
        return 200
    }
}
