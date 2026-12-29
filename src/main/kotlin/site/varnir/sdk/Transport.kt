package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * An HTTP-level failure from a single gateway GET (a non-2xx status),
 * carrying that status so a caller can tell "this gateway said 404" from any
 * other failure without inspecting [message]. Ported from `gateway-get.ts`'s
 * `GatewayHttpError`.
 *
 * Thrown only by [Transport.gatewayGetChecked] - [Transport.gatewayGet]
 * moves on to the next gateway on a 5xx but reads a 4xx body as ordinary
 * JSON, because most of what it reads (`/console/stream/...` etc.) answers
 * 200 even on a miss. Added for [VarnirClient.send]'s address-lookup routing,
 * which needs to distinguish "not a Varnir address" (404) from a real outage.
 */
class GatewayHttpException(
    val status: Int,
    message: String,
) : VarnirException(
    if (status == 404) VarnirErrorCode.NOT_FOUND else VarnirErrorCode.NODE_UNREACHABLE,
    message,
)

/**
 * The ledger received the transaction, understood it, and refused it.
 *
 * Distinct from a transport failure on purpose: a rejection is an **answer**,
 * and re-sending the identical bytes will earn the identical refusal. Only
 * transport failures are worth another host.
 */
class LedgerRejectionException(
    message: String,
    /** The full ledger response, for a caller that wants to inspect it. Empty when the answer was not a JSON object. */
    val raw: GsonObject,
    /**
     * True when, within the same [Transport.sendToAnyNode] call, an earlier
     * node failed at the transport level (timeout, dropped connection,
     * unreadable reply) before this node said no. That earlier node may have
     * COMMITTED the transaction and only lost the reply, in which case this
     * "rejection" is the next node refusing a duplicate or a now-stale
     * stream position - the money may already have moved. A caller must then
     * treat the outcome as unknown, not as a clean refusal it can edit and
     * retry.
     *
     * Also true, with no transport failure, for an answer that does not say
     * whether the transaction committed: "Result not confirmed",
     * "Transaction Expired", "Transaction Exists", "Could not check whether
     * ...", no commits with no errors, or a reply with no `$summary`.
     */
    val afterTransportFailure: Boolean = false,
    /**
     * The transaction to look up, when an undecided answer names it (the new
     * umid when the node resent it under one). Not finding it does not prove
     * that nothing committed.
     */
    val umid: String? = null,
    /** Every error the node gave, in its order. The message is one of them. */
    val errors: List<String> = listOf(message),
) : VarnirException(Errors.classifyRejectionMessage(message), message) {

    internal companion object {
        // The entry node's own answers that do not decide the transaction.
        // Matched from the start: a contract's refusal that merely quotes one
        // of them is still a refusal.
        private val NOT_CONFIRMED = Regex("^Result not confirmed\\b")
        private val UNDECIDED = Regex(
            "^(Transaction (Expired|Exists)\\b|Could not check whether [0-9a-f]{64} was already accepted\\b)",
        )
        private val RESENT_AS = Regex("\\(resent as ([0-9a-f]{64})\\)\\z")
        private val UMID = Regex("[0-9a-f]{64}")

        /** The umid an undecided answer names: the one the node resent the transaction under when it says so. */
        private fun umidNamed(error: String): String? =
            RESENT_AS.find(error)?.groupValues?.get(1) ?: UMID.find(error)?.value

        /**
         * The rejection for a node's answer in which nothing committed.
         *
         * Every error is read: an undecided one is the message wherever it is
         * in the list, so the code is never that of the refusal beside it (a
         * caller would act on that). The one exception is onboarding's "Stream
         * Name Exists": that name is taken whatever became of this transaction.
         */
        fun of(answer: JsonElement, hadTransportFailure: Boolean): LedgerRejectionException {
            val raw = if (answer.isJsonObject) answer.asJsonObject else GsonObject()
            val errors = Json.array(Json.obj(raw, "\$summary"), "errors").map { Json.text(it) }
            val undecided = errors.firstOrNull { NOT_CONFIRMED.containsMatchIn(it) }
                ?: errors.firstOrNull { UNDECIDED.containsMatchIn(it) }
            if (undecided != null) {
                val message = errors.firstOrNull { it.contains("Stream Name Exists", ignoreCase = true) } ?: undecided
                return LedgerRejectionException(message, raw, true, umidNamed(undecided), errors)
            }
            if (errors.isNotEmpty()) {
                return LedgerRejectionException(errors[0], raw, hadTransportFailure, null, errors)
            }
            val said = if (raw.get("\$summary")?.isJsonObject == true) {
                "the ledger answered no commits and no errors"
            } else {
                "the node answered without a result (${answer.toString().take(200)})"
            }
            return LedgerRejectionException("$said: the outcome is unknown", raw, true)
        }
    }
}

/** What [Transport.apiExchange] got back: the HTTP status, the body text and the `Retry-After` header, if any. */
class ApiAnswer(val status: Int, val body: String, val retryAfter: String? = null)

/**
 * HTTP to the gateways and the consensus nodes.
 *
 * Ported from `gateway-get.ts` and `send-to-any-node.ts`. See the SDK core
 * contract, section 8.
 *
 * **Failover walks the list, it does not retry the same host.** A gateway that
 * is down stays down for the length of a call; trying it twice wastes the
 * timeout budget the next, working host needs.
 *
 * **Failover is only safe because the signed bytes do not change.** A
 * transaction is signed once and the same bytes are offered to each node, so
 * the ledger's own deduplication sees one transaction however many nodes heard
 * it. That is NOT true of a caller-level retry, which rebuilds with a fresh
 * expiry and so a fresh umid - a different transaction, i.e. a double send.
 *
 * Uses `java.net.http`, in the JDK since 11, so the published artifact carries
 * no HTTP dependency of its own.
 */
open class Transport @JvmOverloads constructor(
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(DEFAULT_TIMEOUT)
        .build(),
    private val timeout: Duration = DEFAULT_TIMEOUT,
) {

    companion object {
        @JvmField
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(15)

        /** What the node reads send as `User-Agent` (see [postStream]). */
        const val USER_AGENT: String = "varnir-sdk-jvm/0.1"

        /** A node's reply is read through this cap (spec rule 2): a longer body is no answer. */
        const val MAX_NODE_BODY_BYTES: Int = 8 * 1024 * 1024

        private val WATCHDOG: java.util.concurrent.ScheduledThreadPoolExecutor =
            java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "varnir-read-watchdog").apply { isDaemon = true } }
                .apply { removeOnCancelPolicy = true }
    }

    /**
     * One gateway exchange: GET (when [body] is null) or POST `<baseUrl><suffix>`,
     * returning the HTTP status and the body text. A transport failure throws.
     * The single place [walk] and [walkChecked] touch the network, so a test
     * transport can script per-host answers here and still run their real
     * walking rules.
     */
    internal open fun gatewayExchange(baseUrl: String, suffix: String, body: String?): Pair<Int, String> {
        val builder = requestBuilder(baseUrl, suffix)
        if (body == null) {
            builder.GET()
        } else {
            builder.header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    /**
     * Try each host in turn; return the first answer.
     *
     * A GET moves on to the next host on a transport failure **or a 5xx**: the
     * gateway answers a fast 503 `{error: "Store unavailable"}` when its store
     * fails, and read as the answer that `error` would make a record look
     * missing and a balance look empty. Every host failing is
     * [VarnirErrorCode.NODE_UNREACHABLE]. A 4xx is still the answer, as
     * before: minigate reports its refusals inside the body.
     *
     * A POST never moves on because of a status: only a transport failure
     * does, as before. A gateway that answered a POST with an error may have
     * acted on it, and sending it again could act twice.
     *
     * @throws VarnirException [VarnirErrorCode.NODE_UNREACHABLE] when nobody answered.
     */
    internal open fun walk(baseUrls: List<String>, path: String, body: String?): String {
        if (baseUrls.isEmpty()) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE, "no hosts configured for this network"
            )
        }

        val suffix = normalisedSuffix(path)
        var last: Exception? = null

        for (baseUrl in baseUrls) {
            val (status, text) = try {
                gatewayExchange(baseUrl, suffix, body)
            } catch (exception: Exception) {
                last = exception
                continue
            }
            if (body == null && status >= 500) {
                last = java.io.IOException("$baseUrl responded $status")
                continue
            }
            // Otherwise the status is deliberately NOT checked. Activeledger
            // reports a refusal inside a 200 body, and a 4xx carrying an
            // answer is the caller's to read.
            return text
        }

        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "none of the ${baseUrls.size} hosts answered $suffix: ${last?.message}",
            cause = last,
        )
    }

    /**
     * POST [body] to a single node and return the raw response text.
     *
     * Extracted out of [sendToAnyNode] itself (which used to go through
     * [walk]) so the node loop there can tell a transport failure on THIS
     * node apart from an unreadable reply on THIS node, and thread that into
     * whether the answer that stops the loop came `afterTransportFailure`.
     * `internal open` so a test transport can script per-node outcomes (see
     * `FakeTransport`), the same way it already overrides [walk] and
     * [walkChecked].
     */
    internal open fun sendOnce(baseUrl: String, path: String, body: String): String {
        val request = requestBuilder(baseUrl, path)
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body()
    }

    /**
     * POST [body] to one scanner-API [url] with exactly [headers], and return
     * only the HTTP status. A transport failure (connect error, timeout)
     * throws; any status - 2xx or not - is returned for the caller to judge.
     * [timeout] bounds the whole attempt.
     *
     * Used by the best-effort payout-speed record, which needs the status and
     * nothing else. `internal open` so a test transport can script it, the
     * same way it overrides [walk], [walkChecked] and [sendOnce].
     */
    internal open fun apiPostStatus(url: String, headers: Map<String, String>, body: String, timeout: Duration): Int {
        val builder = HttpRequest.newBuilder().uri(URI.create(url)).timeout(timeout)
        for ((name, value) in headers) builder.header(name, value)
        val request = builder.POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    /**
     * One HTTP exchange with the scanner API (or any other plain HTTPS host):
     * [method] [url] with exactly [headers] and an optional [body]. A transport
     * failure (connect error, timeout) throws; any status - 2xx or not - is
     * returned for the caller to judge. `internal open` so a test transport can
     * script the scanner API, the same way it overrides [walk] and [sendOnce].
     */
    internal open fun apiExchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeout: Duration,
    ): ApiAnswer {
        val builder = HttpRequest.newBuilder().uri(URI.create(url)).timeout(timeout)
        for ((name, value) in headers) builder.header(name, value)
        if (body != null) builder.method(method, HttpRequest.BodyPublishers.ofString(body))
        else builder.method(method, HttpRequest.BodyPublishers.noBody())
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        if (response.body().length > MAX_NODE_BODY_BYTES) throw java.io.IOException("$url answered more than $MAX_NODE_BODY_BYTES bytes")
        return ApiAnswer(response.statusCode(), response.body(), response.headers().firstValue("retry-after").orElse(null))
    }

    /**
     * POST [body] to `<baseUrl>/a/stream` on ONE ledger node and return the
     * HTTP status with the body text. A transport failure throws (a timeout as
     * [java.net.http.HttpTimeoutException]); any status is returned for the
     * caller to judge. Used only by [NodeRead].
     *
     * Sends a `User-Agent` of its own: the testnet nodes sit behind
     * Cloudflare, which refuses some default agents with `403 error code:
     * 1010`. `internal open` so a test transport can script per-node answers.
     */
    internal open fun postStream(baseUrl: String, body: String, timeout: Duration): Pair<Int, String> {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + "/a/stream"))
            .timeout(timeout)
            .header("content-type", "application/json")
            .header("accept", "application/json")
            .header("user-agent", USER_AGENT)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        // One total deadline covers the headers AND the body. The body is read as a stream through a hard
        // cap, and a watchdog closes the stream at the deadline (closing it aborts the exchange and its
        // socket), so a node that sends forever or trickles cannot hold a thread, a connection or memory.
        val deadline = System.nanoTime() + timeout.toNanos()
        val future = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        val response = try {
            future.get(timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            throw java.net.http.HttpTimeoutException("request timed out")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            throw e
        }
        val stream = response.body()
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = WATCHDOG.schedule({
            timedOut.set(true)
            runCatching { stream.close() }
        }, maxOf(0L, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS)
        try {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (out.size() + n > MAX_NODE_BODY_BYTES) {
                    throw java.io.IOException("reply too large (over $MAX_NODE_BODY_BYTES bytes)")
                }
                out.write(buf, 0, n)
            }
            if (timedOut.get()) throw java.net.http.HttpTimeoutException("request timed out")
            return response.statusCode() to out.toString(Charsets.UTF_8)
        } catch (e: java.io.IOException) {
            if (timedOut.get()) throw java.net.http.HttpTimeoutException("request timed out")
            throw e
        } finally {
            watchdog.cancel(false)
            runCatching { stream.close() }
        }
    }

    /**
     * [sendToAnyNode], entering at the node [entryLabel] picks (see
     * [EntryNode]). Failover is [sendToAnyNode]'s own, over the nodes in the
     * label's rendezvous order. A lock refusal ("Busy Locks" / `IBL01`) is the
     * one rejection retried: the identical signed body is sent again after a
     * jittered wait, at most [attempts] sends in all, then the refusal is
     * thrown as it is. An unknown outcome (`afterTransportFailure`, which
     * includes "Transaction Exists") is never retried: a node may have
     * committed it.
     * Ported from `sendToStreamNode` in `entry-node.ts`.
     */
    fun sendToStreamNode(
        nodes: List<String>,
        signedBody: String,
        entryLabel: String,
        attempts: Int = 4,
        baseDelayMs: Long = 250,
        random: () -> Double = { Math.random() },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): GsonObject {
        val ordered = EntryNode.order(nodes, entryLabel.lowercase())
        var attempt = 1
        while (true) {
            try {
                return sendToAnyNode(ordered, signedBody)
            } catch (e: LedgerRejectionException) {
                val retry = !e.afterTransportFailure && EntryNode.isLockRefusal(e.message ?: "") && attempt < attempts
                if (!retry) throw e
                sleep(EntryNode.lockRetryDelayMs(attempt, baseDelayMs, random))
                attempt++
            }
        }
    }

    /** `baseUrl` + `suffix`, the one line [walk] and [walkChecked] both build a `GET` from. */
    private fun requestBuilder(baseUrl: String, suffix: String): HttpRequest.Builder =
        HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + suffix))
            .timeout(timeout)

    private fun normalisedSuffix(path: String): String = if (path.startsWith("/")) path else "/$path"

    /** GET from the first gateway that answers, parsed as JSON. */
    fun gatewayGet(gateways: List<String>, path: String): JsonElement =
        parse(walk(gateways, path, null), path)

    /**
     * Try each GET host in turn, returning the HTTP status alongside the body
     * - unlike [walk], which returns the body alone (Activeledger reports a
     * refusal inside a 200 body, so nothing else in this SDK has needed the
     * status itself). Used only where the status IS the answer, such as
     * [gatewayGetChecked].
     *
     * **Unlike [walk], any non-2xx response (not only a 5xx) is worth trying
     * the next host for**, exactly like `gateway-get.ts`'s own `gatewayGet`: a single
     * gateway's transient 404/5xx must not short-circuit the whole lookup on
     * a multi-gateway network. Only when EVERY host has been tried does this
     * return - a 2xx from any host wins immediately, otherwise the LAST
     * host's outcome (its status+body, or - if that last attempt could not
     * even complete - the transport exception) is what's reported. That
     * means an earlier host's non-2xx can be masked by a later host's
     * genuine transport failure, same as the TS reference: this is a
     * "what did we just try last" answer, not "the most informative failure
     * seen across the whole run".
     *
     * `internal open` so a test transport can script per-host outcomes (see
     * `FakeTransport`), the same way it already overrides [walk].
     */
    internal open fun walkChecked(baseUrls: List<String>, path: String): Pair<Int, String> {
        if (baseUrls.isEmpty()) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE, "no hosts configured for this network"
            )
        }

        val suffix = normalisedSuffix(path)
        var lastResponse: Pair<Int, String>? = null
        var lastError: Exception? = null

        for (baseUrl in baseUrls) {
            try {
                val response = gatewayExchange(baseUrl, suffix, null)
                if (response.first in 200..299) return response
                // A non-2xx: not a return-worthy answer, but not a transport
                // failure either. Recorded so it can still surface at the end
                // if no host ever answers 2xx - overwriting whichever outcome
                // (response or exception) the previous host left behind.
                lastResponse = response
                lastError = null
            } catch (exception: Exception) {
                lastError = exception
                lastResponse = null
            }
        }

        lastResponse?.let { return it }
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "none of the ${baseUrls.size} hosts answered $suffix: ${lastError?.message}",
            cause = lastError,
        )
    }

    /**
     * GET from the first gateway that answers, throwing [GatewayHttpException]
     * on a non-2xx response instead of reading it as ordinary content. Only
     * used where a caller needs to tell a specific status apart from the
     * body - currently [VarnirClient.send]'s 404-means-not-Varnir-address
     * routing lookup. Every other read in this SDK keeps using [gatewayGet].
     */
    fun gatewayGetChecked(gateways: List<String>, path: String): JsonElement {
        val (status, body) = walkChecked(gateways, path)
        if (status !in 200..299) {
            throw GatewayHttpException(status, "gateway $path responded $status")
        }
        return parse(body, path)
    }

    /** POST to the first gateway that answers, parsed as JSON. */
    fun gatewayPost(gateways: List<String>, path: String, body: String): JsonElement =
        parse(walk(gateways, path, body), path)

    /**
     * Offer one already-signed transaction to each node until one answers.
     *
     * [signedBody] is the exact serialised envelope that was signed. It is
     * passed as a String rather than re-serialised from an object, because
     * re-serialising is not guaranteed to reproduce the same bytes - and the
     * bytes ARE the signed message.
     *
     * @throws LedgerRejectionException the ledger refused (an answer).
     * @throws VarnirException nobody answered (not an answer).
     */
    fun sendToAnyNode(nodes: List<String>, signedBody: String): GsonObject {
        // Loops `nodes` itself rather than going through [walk], because a
        // later node's rejection must know whether an EARLIER node in this
        // same call failed at the transport level - a plain retry-the-list
        // helper has nowhere to carry that. A parsed answer (rejection or
        // commit) stops the loop immediately, exactly as before - it is
        // never retried against the next node, because every node in a
        // Varnir network reaches the same consensus, and resending a
        // rejected transaction's bytes is a known crash hazard on the live
        // network. Only a transport-level failure (connect error, timeout,
        // or an unreadable/non-JSON reply) moves on to the next node.
        var lastTransportError: Exception? = null
        var hadTransportFailure = false

        for (baseUrl in nodes) {
            val parsed: JsonElement
            try {
                val raw = sendOnce(baseUrl, "/", signedBody)
                // Gson reads an empty text as JSON null: an empty reply is no answer.
                if (raw.isBlank()) throw java.io.IOException("$baseUrl gave an empty reply")
                parsed = JsonParser.parseString(raw)
            } catch (exception: Exception) {
                lastTransportError = exception
                hadTransportFailure = true
                continue
            }

            // Activeledger reports a refusal inside a 200 body, so the HTTP
            // status is not the outcome. But the outcome is `$summary.commit`,
            // NOT the presence of `$summary.errors`, and confusing the two is a
            // double-send bug that has already been observed on a live
            // four-node network.
            //
            // A node lagging one revision behind votes no with "Input Stream
            // Position Incorrect" while the other three carry the transaction to
            // consensus. The response then contains BOTH an error and a commit.
            // Reading the error as a failure tells the caller nothing happened when
            // money HAS moved - and the natural response, a retry, moves it again.
            // Measured: same amount and destination, proposed twice 0.7s apart.
            //
            // The three shapes, measured rather than assumed:
            //   clean success     {total:3, vote:3, commit:1}            streams created
            //   genuine rejection {total:4, vote:0, commit:0, errors:4}  no streams
            //   committed anyway  {total:4, vote:3, commit:1, errors:1}  streams created
            //
            // `commit` counts nodes that committed and is 1 even on a clean success
            // - the response returns once the origin node commits rather than
            // waiting for the rest - so the test is `commit > 0`, never
            // `commit == total`.
            val summary = Json.obj(parsed, "\$summary")
            if (Json.int(summary, "commit") <= 0) {
                throw LedgerRejectionException.of(parsed, hadTransportFailure)
            }

            // Errors on a COMMITTED transaction are left in place for a caller
            // that wants them. They are a signal about node health, not about
            // whether the transaction happened.
            return parsed.asJsonObject
        }

        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "none of the ${nodes.size} chain nodes answered. Last transport error: ${lastTransportError?.message}",
            cause = lastTransportError,
        )
            // Any of them may have committed it and lost the reply.
            .repeatSafe(!hadTransportFailure)
    }

    private fun parse(body: String, what: String): JsonElement = try {
        JsonParser.parseString(body)
    } catch (exception: JsonSyntaxException) {
        // A host that answers with HTML (a proxy error page, a captive portal)
        // is not a ledger rejection and must not be classified as one.
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "$what answered with something that is not JSON",
            cause = exception,
        )
    }
}
