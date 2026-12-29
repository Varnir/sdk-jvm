package site.varnir.sdk

/**
 * A scripted transport, so client behaviour can be tested without a network.
 *
 * What is under test here - failover order, and reading an outcome out of a 200
 * body - is exactly what a live network makes hard to reproduce: you cannot ask
 * a healthy four-node testnet to have one node lag a revision behind on demand.
 * So the measured response shapes are replayed from fixtures instead.
 *
 * Substituting [walk] rather than the JDK's `HttpClient` keeps the real
 * [Transport] logic in the test path: parsing, the commit rule and the failover
 * loop all still run. Only the bytes on the wire are scripted.
 */
internal class FakeTransport(
    private val respond: (path: String, body: String?) -> String,
) : Transport() {

    /** Every URL this transport was asked for, in order. */
    val requests = mutableListOf<String>()

    /** Every request body it was given, in order. */
    val bodies = mutableListOf<String>()

    /** Hosts whose URL contains any of these fail as if unreachable. */
    var downHosts: List<String> = emptyList()

    /**
     * Set by [sequenced]: one scripted answer per [sendOnce] call, in order,
     * instead of the [downHosts]/[respond] pair above. Drives the shared
     * `failover.json` vectors, whose cases are exactly these three answer
     * kinds ("transport" throws, "unreadable" returns a non-JSON body,
     * "body" returns the given JSON with the given HTTP status - a node can
     * answer with a non-2xx status AND a valid, parseable rejection body,
     * which [Transport.sendOnce] does not distinguish from a 200 (it returns
     * only the body text, same as the JDK `HttpClient` never throwing on a
     * non-2xx response) per node.
     */
    private var answerSequence: List<Triple<String, String?, Int?>>? = null
    /** How many [sequenced] answers were consumed - one per node request. */
    var answerIndex = 0
        private set

    /**
     * Scripts [walkChecked] per host attempt - e.g. `VarnirClient.send`'s
     * wallet-by-address lookup, the one caller that needs an HTTP status
     * rather than just a body. Invoked once per base URL, in the order
     * [walkChecked] tries them, so a test can model a DIFFERENT outcome per
     * gateway (a 404 from the first, a 200 from the second, and so on).
     * Throw from the lambda to simulate a genuine per-host transport
     * failure (no HTTP response at all) rather than a status. Defaults to
     * `(200, "{}")` on every host.
     */
    var checkedRespond: ((baseUrl: String, path: String) -> Pair<Int, String>)? = null

    /** Every (baseUrl, path) [walkChecked] attempted, in order - every host tried, not just the winning one. */
    val checkedCalls = mutableListOf<Pair<String, String>>()

    /**
     * Mirrors [Transport.walkChecked]'s own fixed rule: a non-2xx is worth
     * trying the next host for, and only the LAST host's outcome (status or
     * exception) is what's reported once every host has been tried. Kept in
     * lockstep with the production override deliberately - this is exactly
     * what a test double for it needs to exercise.
     */
    override fun walkChecked(baseUrls: List<String>, path: String): Pair<Int, String> {
        if (baseUrls.isEmpty()) {
            throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "no hosts configured for this network")
        }

        var lastResponse: Pair<Int, String>? = null
        var lastError: Exception? = null

        for (baseUrl in baseUrls) {
            checkedCalls.add(baseUrl to path)
            try {
                val (status, body) = checkedRespond?.invoke(baseUrl, path) ?: (200 to "{}")
                if (status in 200..299) return status to body
                lastResponse = status to body
                lastError = null
            } catch (exception: Exception) {
                lastError = exception
                lastResponse = null
            }
        }

        lastResponse?.let { return it }
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "none of the ${baseUrls.size} hosts answered $path: ${lastError?.message}",
            cause = lastError,
        )
    }

    /**
     * Mirrors [walk]'s per-host loop body for a SINGLE host, since
     * [Transport.sendToAnyNode] now loops the node list itself and calls
     * this once per node rather than delegating the whole failover to
     * [walk]. Kept in lockstep deliberately: down-host simulation, and
     * recording every attempted URL plus the body only on the winning
     * attempt, exactly as [walk] already does.
     */
    override fun sendOnce(baseUrl: String, path: String, body: String): String {
        answerSequence?.let { seq ->
            // `status` (the vector's HTTP status for a "body" answer) is
            // carried through but deliberately unused here: sendOnce returns
            // only the body text, exactly like the JDK HttpClient's own
            // response, which is read regardless of a non-2xx status.
            val (kind, json, _) = seq[answerIndex++]
            return when (kind) {
                "transport" -> throw VarnirException(
                    VarnirErrorCode.NODE_UNREACHABLE, "simulated transport failure",
                )
                "unreadable" -> json ?: "<html>502</html>"
                else -> json!!
            }
        }

        requests.add(baseUrl + path)
        if (downHosts.any { baseUrl.contains(it) }) {
            throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "simulated failure for $baseUrl")
        }
        bodies.add(body)
        return respond(path, body)
    }

    /**
     * Scripts [postStream] (the node reads): given the node and the exact
     * request body, the HTTP status and body text it answers, or throws for a
     * node that cannot be reached. Null means nothing scripted: every node
     * reads as unreachable.
     */
    var streamHandler: ((baseUrl: String, body: String) -> Pair<Int, String>)? = null

    /** Every (node, body) [postStream] was asked, in arrival order. Node reads run in parallel, so this is thread-safe. */
    val streamCalls: MutableList<Pair<String, String>> = java.util.concurrent.CopyOnWriteArrayList()

    override fun postStream(baseUrl: String, body: String, timeout: java.time.Duration): Pair<Int, String> {
        streamCalls.add(baseUrl to body)
        val handler = streamHandler ?: throw java.io.IOException("no stream handler scripted for $baseUrl")
        return handler(baseUrl, body)
    }

    /** One scanner-API POST made through [apiPostStatus] - the payout-speed record. */
    data class ApiCall(val url: String, val headers: Map<String, String>, val body: String, val timeout: java.time.Duration)

    /** Every [apiPostStatus] call, in order. */
    val apiCalls = mutableListOf<ApiCall>()

    /**
     * The answers [apiPostStatus] gives, in order: an HTTP status, or null for
     * a network error (thrown). The last one repeats. Defaults to one 200.
     */
    var apiReplies: List<Int?> = listOf(200)

    override fun apiPostStatus(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeout: java.time.Duration,
    ): Int {
        apiCalls.add(ApiCall(url, LinkedHashMap(headers), body, timeout))
        val reply = apiReplies[minOf(apiCalls.size - 1, apiReplies.size - 1)]
            ?: throw java.io.IOException("scanner down (simulated)")
        return reply
    }

    override fun walk(baseUrls: List<String>, path: String, body: String?): String {
        if (baseUrls.isEmpty()) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE, "no hosts configured for this network"
            )
        }

        var last: String? = null
        for (baseUrl in baseUrls) {
            requests.add(baseUrl + path)
            if (downHosts.any { baseUrl.contains(it) }) {
                last = "simulated failure for $baseUrl"
                continue
            }
            body?.let { bodies.add(it) }
            return respond(path, body)
        }

        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "none of the ${baseUrls.size} hosts answered $path: $last",
        )
    }

    companion object {
        /** Answers everything with one body. */
        fun always(json: String) = FakeTransport { _, _ -> json }

        /** Answers by path fragment, for a client that makes several calls. */
        fun byPath(vararg routes: Pair<String, String>) = FakeTransport { path, _ ->
            routes.firstOrNull { path.contains(it.first) }?.second ?: "{}"
        }

        /**
         * A transport that answers each successive [sendOnce] call from a scripted list, and every gateway read with
         * [read]. See [answerSequence].
         */
        fun sequenced(answers: List<Triple<String, String?, Int?>>, read: String = "{}"): FakeTransport {
            val transport = FakeTransport { _, _ -> read }
            transport.answerSequence = answers
            return transport
        }
    }

    /** A client wired to this transport, pointed at the testnet config. */
    fun client(identity: String = "id0", privateKey: String? = null) =
        VarnirClient(identity = identity, privateKey = privateKey, transport = this)
}
