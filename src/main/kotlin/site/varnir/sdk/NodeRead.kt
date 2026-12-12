package site.varnir.sdk

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.math.BigDecimal
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One id's outcome of a quorum read. [Ok.doc] is the agreed state document
 * exactly as the nodes sent it (including `_id` and `_rev`), or null when the
 * quorum agrees the stream does not exist. [Failed.reason] says what the nodes
 * answered, for the caller's error message.
 */
sealed class NodeReadResult {
    data class Ok(val doc: GsonObject?) : NodeReadResult()
    data class Failed(val reason: String) : NodeReadResult()
}

/**
 * Stream reads straight from the public ledger nodes, with no gateway: by
 * default from ONE node (quorum 1: nodes asked one at a time in the configured
 * order, the first usable answer is believed as sent, a node that gives no
 * answer falls through to the next, and later requests name only the ids still
 * unanswered), or, with `quorum >= 2`, accepted only when enough nodes agree.
 * Ported from `node-read.ts`; the rule
 * is written out in the tenant-tag and node-reads port spec
 * sections 1 and 2.
 *
 * Every node serves `POST /a/stream` with `{"$streams": [id, id:stream, ...]}`
 * (`GET` is 403, and any `:volatile` id makes the whole request 403, so this
 * refuses every id containing `:` itself). The reply is an unsigned JSON array
 * in no promised order. For each id a node's answer is its STATE: the state
 * `_rev`, the `:stream` meta's `umid`, and the state document itself. Two
 * answers agree only when all three are equal, so a node cannot pair an
 * honest `_rev` with fields of its own. "Not held" is an answer too. The read
 * succeeds when the largest group has at least `quorum` members and is
 * strictly larger than every other group (strict mode, `quorum >= 2`; every
 * node is asked at once). A node that times out, refuses,
 * sends something that is not an array, or reports the stream locked gives no
 * answer for that id.
 */
object NodeRead {
    const val DEFAULT_QUORUM: Int = 1
    const val DEFAULT_TIMEOUT_MS: Long = 10_000

    /**
     * JSON with object keys sorted (by UTF-16 code unit) at every level and no
     * whitespace: the same document gives the same string on every node.
     * Scalars are written as `JSON.stringify` would write them.
     */
    fun canonicalJson(value: JsonElement?): String {
        val out = StringBuilder()
        writeCanonical(value, out, 0)
        return out.toString()
    }

    /** Deepest nesting a node's document may have; deeper is hostile and gives no answer. */
    const val MAX_DEPTH: Int = 512

    private fun writeCanonical(value: JsonElement?, out: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("document nested deeper than $MAX_DEPTH")
        when {
            value == null || value.isJsonNull -> out.append("null")
            value.isJsonArray -> {
                out.append('[')
                var first = true
                for (item in value.asJsonArray) {
                    if (!first) out.append(',')
                    first = false
                    writeCanonical(item, out, depth + 1)
                }
                out.append(']')
            }
            value.isJsonObject -> {
                out.append('{')
                var first = true
                val obj = value.asJsonObject
                for (key in obj.keySet().sorted()) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    writeCanonical(obj.get(key), out, depth + 1)
                }
                out.append('}')
            }
            else -> {
                val p = value.asJsonPrimitive
                when {
                    p.isString -> writeString(p.asString, out)
                    p.isBoolean -> out.append(if (p.asBoolean) "true" else "false")
                    else -> out.append(number(p))
                }
            }
        }
    }

    /** A number as JavaScript writes it for the magnitudes ledger documents carry. */
    private fun number(p: JsonPrimitive): String {
        // Numbers are compared as the IEEE double they parse to (spec rule 5), as JSON.parse does: convert to a
        // double FIRST, then write that double. 1e999 is Infinity there, which is no answer (never "null").
        val d = try { p.asDouble } catch (e: NumberFormatException) { throw IllegalArgumentException("number out of range") }
        if (d.isNaN() || d.isInfinite()) throw IllegalArgumentException("number out of range")
        if (d == 0.0) return "0" // also -0
        val bd = BigDecimal(java.lang.Double.toString(d))
        val stripped = bd.stripTrailingZeros()
        return if (stripped.scale() <= 0) stripped.toBigInteger().toString() else stripped.toPlainString()
    }

    /** `JSON.stringify` for a string: only `"`, `\`, control characters and lone surrogates are escaped. */
    private fun writeString(s: String, out: StringBuilder) {
        out.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append(String.format("\\u%04x", c.code))
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    out.append(c).append(s[i + 1])
                    i++
                }
                Character.isSurrogate(c) -> out.append(String.format("\\u%04x", c.code))
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }

    /** One node's reply: its array, or the short reason it gave none. */
    private sealed class Reply {
        class Docs(val items: List<JsonElement>) : Reply()
        class None(val why: String) : Reply()
    }

    private sealed class Answer {
        class Held(val node: Int, val key: String, val label: String, val doc: GsonObject?) : Answer()
        class None(val node: Int, val why: String) : Answer()
    }

    /**
     * True when [root], sitting at level [rootLevel], has anything past level [MAX_DEPTH]. Levels follow the spec:
     * the reply array is level 0, a state document level 1. Iterative so hostile depth cannot overflow the stack.
     */
    internal fun tooDeep(root: JsonElement, rootLevel: Int = 1): Boolean {
        val stack = ArrayDeque<Pair<JsonElement, Int>>()
        stack.addLast(root to rootLevel)
        while (stack.isNotEmpty()) {
            val (el, depth) = stack.removeLast()
            if (depth > MAX_DEPTH) return true
            if (el.isJsonArray) el.asJsonArray.forEach { stack.addLast(it to depth + 1) }
            else if (el.isJsonObject) el.asJsonObject.entrySet().forEach { stack.addLast(it.value to depth + 1) }
        }
        return false
    }

    /**
     * `JSON.parse` semantics: strict (no NaN/Infinity/unquoted/trailing commas/extra text), duplicate keys last
     * wins, lone surrogate escapes kept. Null when the text is not a JSON text at all. Gson 2.11 has no nesting
     * limit and builds the tree iteratively, so depth is checked afterwards, per id.
     */
    internal fun parseStrict(text: String): JsonElement? = try {
        val reader = com.google.gson.stream.JsonReader(java.io.StringReader(text))
        reader.strictness = com.google.gson.Strictness.STRICT
        val el = JsonParser.parseReader(reader)
        if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) null else el
    } catch (_: Throwable) {
        null
    }

    /** Spec "Hostile replies" rule 8: most values (scalars, containers, object keys) one node reply may hold. */
    const val MAX_VALUES: Int = 1_000_000

    /**
     * Counts values with a token-level scan that builds no tree and keeps no copy of any number or key, stopping as
     * soon as the count passes [MAX_VALUES] (returns MAX_VALUES + 1). Null when the text is not valid JSON; the
     * strict parse then reports that. Runs BEFORE [parseStrict] because Gson can only build a whole tree.
     */
    internal fun countValues(text: String): Int? = try {
        val reader = com.google.gson.stream.JsonReader(java.io.StringReader(text))
        reader.strictness = com.google.gson.Strictness.STRICT
        var n = 0
        var over = false
        while (!over) {
            when (reader.peek()) {
                com.google.gson.stream.JsonToken.END_DOCUMENT -> break
                com.google.gson.stream.JsonToken.BEGIN_ARRAY -> { reader.beginArray(); n++ }
                com.google.gson.stream.JsonToken.BEGIN_OBJECT -> { reader.beginObject(); n++ }
                com.google.gson.stream.JsonToken.END_ARRAY -> reader.endArray()
                com.google.gson.stream.JsonToken.END_OBJECT -> reader.endObject()
                else -> { reader.skipValue(); n++ } // a name, string, number, boolean or null
            }
            if (n > MAX_VALUES) over = true
        }
        if (over) MAX_VALUES + 1 else n
    } catch (_: Throwable) {
        null
    }

    private fun ask(transport: Transport, node: String, body: String, timeoutMs: Long): Reply = try {
        val (status, text) = transport.postStream(node, body, Duration.ofMillis(timeoutMs))
        if (status !in 200..299) {
            Reply.None("HTTP $status")
        } else {
            val count = countValues(text)
            if (count != null && count > MAX_VALUES) {
                Reply.None("reply holds more than $MAX_VALUES values")
            } else {
                val parsed = parseStrict(text)
                // Depth is judged per id (a deep state silences that node for that id only), in answerForUnsafe.
                if (parsed != null && parsed.isJsonArray) Reply.Docs(parsed.asJsonArray.toList()) else Reply.None("not an array")
            }
        }
    } catch (e: HttpTimeoutException) {
        Reply.None("timed out after $timeoutMs ms")
    } catch (e: Throwable) {
        // Any failure at all (including StackOverflowError) is just "this node gave no answer".
        Reply.None("unreachable (${e.message ?: "error"})")
    }

    private fun answerFor(node: Int, reply: Reply, id: String): Answer = try {
        answerForUnsafe(node, reply, id)
    } catch (e: Throwable) {
        Answer.None(node, "unreadable answer")
    }

    private fun answerForUnsafe(node: Int, reply: Reply, id: String): Answer {
        if (reply is Reply.None) return Answer.None(node, reply.why)
        val docs = (reply as Reply.Docs).items.filter { it.isJsonObject }.map { it.asJsonObject }
        val state = docs.firstOrNull { idOf(it) == id }
        val meta = docs.firstOrNull { idOf(it) == "$id:stream" }
        if (isLockedMarker(state) || isLockedMarker(meta)) return Answer.None(node, "locked")
        if (state == null) return Answer.Held(node, "absent", "not found", null)
        val rev = state.get("_rev")
        if (rev == null || !rev.isJsonPrimitive || !rev.asJsonPrimitive.isString) return Answer.None(node, "no _rev")
        val umidEl = meta?.get("umid")
        val umid = if (umidEl != null && umidEl.isJsonPrimitive && umidEl.asJsonPrimitive.isString) umidEl.asString else null
        // Check the depth iteratively BEFORE the recursive canonicalisation.
        if (tooDeep(state)) return Answer.None(node, "nested too deeply")
        val key = canonicalJson(JsonArray().apply { add(rev); add(if (umid == null) JsonNull.INSTANCE else JsonPrimitive(umid)); add(state) })
        return Answer.Held(node, key, "_rev ${rev.asString} umid ${umid ?: "none"}", agreedForm(state).asJsonObject)
    }

    /**
     * The document as the key saw it: every number reduced to the double it parses to (as `JSON.parse` returns),
     * so what the caller gets is what the quorum agreed on, never a node's exact digits past 2^53. Depth is
     * already known to be within [MAX_DEPTH], so plain recursion is bounded.
     */
    private fun agreedForm(el: JsonElement): JsonElement = when {
        el.isJsonArray -> JsonArray().also { a -> el.asJsonArray.forEach { a.add(agreedForm(it)) } }
        el.isJsonObject -> GsonObject().also { o -> el.asJsonObject.entrySet().forEach { o.add(it.key, agreedForm(it.value)) } }
        el.isJsonPrimitive && el.asJsonPrimitive.isNumber -> JsonPrimitive(BigDecimal(number(el.asJsonPrimitive)))
        else -> el
    }

    private fun idOf(doc: GsonObject): String? {
        val v = doc.get("_id")
        return if (v != null && v.isJsonPrimitive && v.asJsonPrimitive.isString) v.asString else null
    }

    private fun isLockedMarker(doc: GsonObject?): Boolean {
        if (doc == null) return false
        val locked = doc.get("locked")
        return locked != null && locked.isJsonPrimitive && locked.asJsonPrimitive.isBoolean && locked.asBoolean && !doc.has("_rev")
    }

    /**
     * Reads [ids] (bare stream ids, no `:` suffix) from [nodes]. With [quorum]
     * 1 (the default) the nodes are asked one at a time in order and each id
     * takes the first usable answer; with [quorum] >= 2 every node is asked at
     * once and the state at least [quorum] nodes agree on wins. Never throws
     * for a node failure: a read with no usable answer / no quorum comes back
     * [NodeReadResult.Failed].
     *
     * @throws IllegalArgumentException for a bad id or a [quorum] below 1.
     */
    fun readStreams(
        transport: Transport,
        nodes: List<String>,
        ids: List<String>,
        quorum: Int = DEFAULT_QUORUM,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Map<String, NodeReadResult> {
        require(quorum >= 1) {
            "nodeReadQuorum must be a whole number of at least 1 (1 = one node, 2 or more = that many nodes must agree); got $quorum."
        }
        for (id in ids) {
            require(id.isNotEmpty() && !id.contains(':')) { "A node read takes bare stream ids (no ':' suffix); got '$id'." }
        }
        val body = GsonObject().apply {
            add("\$streams", JsonArray().also { arr -> ids.forEach { arr.add(it); arr.add("$it:stream") } })
        }.toString()

        if (quorum == 1) return readFromOneNode(transport, nodes, ids, timeoutMs)

        // Every node at once, each bounded by its own timeout.
        val replies: List<Reply> = if (nodes.isEmpty()) {
            emptyList()
        } else {
            val pool = Executors.newFixedThreadPool(nodes.size) { r -> Thread(r, "varnir-node-read").apply { isDaemon = true } }
            try {
                // One total deadline per node, covering the body as well as the headers: a node that
                // sends headers and stalls is cancelled (its thread interrupted) and gives no answer.
                val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                nodes.map { node -> pool.submit(Callable { ask(transport, node, body, timeoutMs) }) }.map { f ->
                    try {
                        val left = maxOf(0L, deadline - System.nanoTime())
                        f.get(left, TimeUnit.NANOSECONDS)
                    } catch (e: TimeoutException) {
                        f.cancel(true)
                        Reply.None("timed out after $timeoutMs ms")
                    } catch (e: Throwable) {
                        f.cancel(true)
                        Reply.None("unreachable (${e.message ?: "error"})")
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }

        val results = LinkedHashMap<String, NodeReadResult>()
        for (id in ids) {
            val answers = replies.mapIndexed { i, reply -> answerFor(i, reply, id) }
            val groups = LinkedHashMap<String, MutableList<Answer.Held>>()
            for (a in answers) if (a is Answer.Held) groups.getOrPut(a.key) { mutableListOf() }.add(a)
            val sorted = groups.values.sortedByDescending { it.size }
            val best = sorted.firstOrNull()
            if (best != null && best.size >= quorum && (sorted.getOrNull(1)?.size ?: 0) < best.size) {
                results[id] = NodeReadResult.Ok(best[0].doc)
                continue
            }
            val seen = answers.joinToString("; ") { a ->
                "node ${(if (a is Answer.Held) a.node else (a as Answer.None).node) + 1}: " +
                    (if (a is Answer.Held) a.label else (a as Answer.None).why)
            }
            results[id] = NodeReadResult.Failed(
                "$quorum of ${nodes.size} ledger nodes must return the same state, and they did not ($seen)"
            )
        }
        return results
    }

    private fun bodyFor(want: List<String>): String = GsonObject().apply {
        add("\$streams", JsonArray().also { arr -> want.forEach { arr.add(it); arr.add("$it:stream") } })
    }.toString()

    /** One node asked alone, bounded by one total deadline (body included). */
    private fun askAlone(transport: Transport, node: String, body: String, timeoutMs: Long): Reply {
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "varnir-node-read").apply { isDaemon = true } }
        val f = pool.submit(Callable { ask(transport, node, body, timeoutMs) })
        return try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            f.cancel(true)
            Reply.None("timed out after $timeoutMs ms")
        } catch (e: Throwable) {
            f.cancel(true)
            Reply.None("unreachable (${e.message ?: "error"})")
        } finally {
            pool.shutdownNow()
        }
    }

    /** Quorum 1: nodes in order; each id settles on the first node that answers it. */
    private fun readFromOneNode(transport: Transport, nodes: List<String>, ids: List<String>, timeoutMs: Long): Map<String, NodeReadResult> {
        val results = LinkedHashMap<String, NodeReadResult>()
        val seen = ids.associateWith { mutableListOf<String>() }
        var pending = ids.distinct()
        for ((i, node) in nodes.withIndex()) {
            if (pending.isEmpty()) break
            val reply = askAlone(transport, node, bodyFor(pending), timeoutMs)
            for (id in pending) {
                when (val a = answerFor(i, reply, id)) {
                    is Answer.Held -> results[id] = NodeReadResult.Ok(a.doc)
                    is Answer.None -> seen.getValue(id).add("node ${i + 1}: ${a.why}")
                }
            }
            pending = pending.filter { it !in results }
        }
        for (id in pending) {
            results[id] = NodeReadResult.Failed(
                "none of the ${nodes.size} ledger nodes gave a usable answer (${seen.getValue(id).joinToString("; ")})"
            )
        }
        return ids.associateWith { results.getValue(it) }
    }
}
