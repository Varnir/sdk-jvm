package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a method RETURNS (or throws) for scripted answers, and every request it
 * makes on the way - `results.json`, generated from `@varnir/chain-client`.
 *
 * `requests.json` pins what a method SENDS, but its recorder refuses every
 * request, so nothing after the first refused one is reached and no return
 * value is ever seen. This is the parsing half: the balances a stream turns
 * into, the hold a send reports, whether a speed-up released the payment.
 *
 * Per case: the client named by `client` is built; every `GET` is answered from
 * `reads` (queue semantics: the next answer, the last one repeats; no entry is
 * a dead gateway); ledger submits are answered from `ledger` in order (past the
 * end is a dead node); `method` is called with `args`; and the issued requests
 * (count included - a failover walk is one per gateway) and the result or the
 * error's `code` (plus `retry`, `serverCode`, `status`, `retryAfterMs`,
 * `reasons` where present) are compared. Error messages are not compared byte
 * for byte.
 */
class ResultVectorTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"

    private val raw: String = javaClass.classLoader.getResourceAsStream("results.json")
        ?.reader()?.readText()
        ?.replace("{identity}", identity)?.replace("{other}", other)
        ?: error("results.json missing - it is copied from the Python SDK at build time")

    /** Serialises JSON nulls, which a plain Gson drops from an object (a null field is an answer, not an absence). */
    private val withNulls: Gson = com.google.gson.GsonBuilder().serializeNulls().create()

    private val file: JsonObject = Gson().fromJson(raw, JsonObject::class.java)
    private val privateKey = file.get("privateKey").asString
    private val tenantsContract = file.get("tenantsContract").asString
    private val cases: JsonArray = file.getAsJsonArray("cases")

    // -- the cases ----------------------------------------------------------

    private fun replies(table: JsonObject?): Map<String, List<Reply>> =
        table?.entrySet()?.associate { (path, answers) ->
            // `posts` holds one answer per path; `reads` a queue of them.
            path to (if (answers.isJsonArray) answers.asJsonArray.toList() else listOf(answers)).map { a ->
                val o = a.asJsonObject
                val text = if (o.has("text")) o.get("text").asString else withNulls.toJson(o.get("body"))
                val headers = o.getAsJsonObject("headers")?.entrySet()?.associate { it.key.lowercase() to it.value.asString } ?: emptyMap()
                Reply(o.get("status").asInt, text, headers)
            }
        } ?: emptyMap()

    private fun client(kind: String, transport: Transport): VarnirClient {
        var config = VarnirNetworks.get()
        if (kind == "tenants") config = config.copy(contracts = config.contracts + ("tenants" to tenantsContract))
        val client = VarnirClient(identity = identity, config = config, privateKey = privateKey, transport = transport)
        client.createdStreamRetryDelaysMs = listOf(0)
        client.walletCheckRetryDelayMs = 0
        return client
    }

    // -- converting results to the vector's JSON -----------------------------

    private fun holdArg(o: JsonObject) = TransferHold(
        id = o.get("id").asString,
        until = o.get("until").asString,
        state = TransferHoldState.entries.first { it.wire == o.get("state").asString },
        reason = o.get("reason").asString,
        emailed = o.get("emailed").takeIf { !it.isJsonNull }?.asBoolean,
        kind = o.get("kind").asString,
        attemptsLeft = o.get("attemptsLeft").asInt,
    )

    private fun JsonObject.putNullable(name: String, value: String?) {
        if (value == null) add(name, JsonNull.INSTANCE) else addProperty(name, value)
    }

    private fun JsonObject.putNullable(name: String, value: Number?) {
        if (value == null) add(name, JsonNull.INSTANCE) else addProperty(name, value)
    }

    private fun holdJson(h: TransferHold): JsonObject = JsonObject().apply {
        addProperty("id", h.id)
        addProperty("until", h.until)
        addProperty("state", h.state.wire)
        addProperty("reason", h.reason)
        if (h.emailed == null) add("emailed", JsonNull.INSTANCE) else addProperty("emailed", h.emailed)
        addProperty("kind", h.kind)
        addProperty("attemptsLeft", h.attemptsLeft)
    }

    private fun sendJson(r: SendResult): JsonObject = JsonObject().apply {
        addProperty("umid", r.umid)
        r.settledOn?.let { addProperty("settledOn", it) }
        r.speed?.let { addProperty("speed", it.wire) }
        r.speedRecorded?.let { addProperty("speedRecorded", it) }
        r.hold?.let { add("hold", holdJson(it)) }
    }

    private fun balanceJson(b: VarnirBalance): JsonObject = JsonObject().apply {
        putNullable("chain", Networks.chainFromLedgerCode(b.network))
        putNullable("token", if (b.token == NATIVE_TOKEN_KEY) null else b.token)
        putNullable("symbol", b.symbol)
        addProperty("raw", b.raw)
        putNullable("amount", b.amount)
        putNullable("decimals", b.decimals)
        addProperty("reserved", b.reserved)
        addProperty("available", b.available)
        addProperty("reservedKnown", b.reservedKnown)
        addProperty("held", b.held)
    }

    private fun quoteJson(q: WalletCheckQuote): JsonObject = JsonObject().apply {
        addProperty("depth", q.depth.wire)
        addProperty("size", q.size.wire)
        addProperty("multisig", q.multisig)
        addProperty("premium", q.premium)
        addProperty("service", q.service)
        add("priceKeys", JsonArray().apply { q.priceKeys.forEach { add(it) } })
        add("breakdown", JsonArray().apply { q.breakdown.forEach { (k, c) -> add(JsonObject().apply { addProperty("key", k); addProperty("credits", c) }) } })
        addProperty("price", q.price)
        addProperty("cap", q.cap)
        addProperty("ref", q.ref)
        addProperty("notAfter", q.notAfter)
        addProperty("holdMs", q.holdMs)
        if (q.freeEligible == null) add("freeEligible", JsonNull.INSTANCE) else addProperty("freeEligible", q.freeEligible)
        putNullable("freeReason", q.freeReason)
        putNullable("freeNextAt", q.freeNextAt)
        addProperty("disclaimer", q.disclaimer)
    }

    private fun summaryJson(s: WalletCheckSummary): JsonObject = JsonObject().apply {
        addProperty("id", s.id)
        addProperty("chain", s.chain.wire)
        addProperty("address", s.address)
        addProperty("depth", s.depth.wire)
        addProperty("requestedDepth", s.requestedDepth.wire)
        putNullable("score", s.score)
        putNullable("band", s.band)
        addProperty("credits", s.credits)
        addProperty("free", s.free)
        addProperty("cached", s.cached)
        addProperty("shared", s.shared)
        addProperty("status", s.status)
        putNullable("checkedAt", s.checkedAt)
        addProperty("createdAt", s.createdAt)
    }

    private fun checkResultJson(r: WalletCheckResult): JsonObject = JsonObject().apply {
        addProperty("id", r.id)
        add("report", r.report)
        putNullable("score", r.score)
        putNullable("band", r.band)
        addProperty("cached", r.cached)
        addProperty("older", r.older)
        putNullable("checkedAt", r.checkedAt)
        addProperty("depth", r.depth.wire)
        addProperty("requestedDepth", r.requestedDepth.wire)
        addProperty("price", r.price)
        addProperty("charged", r.charged)
        addProperty("free", r.free)
        addProperty("chargePending", r.chargePending)
        addProperty("verified", r.verified)
        r.verificationNote?.let { addProperty("verificationNote", it) }
        add("share", JsonNull.INSTANCE)
        addProperty("disclaimer", r.disclaimer)
        r.shared?.let { addProperty("shared", it) }
    }

    /** Runs [method] with [args] on [client] and renders what it returned in the vectors' JSON. */
    private fun call(client: VarnirClient, method: String, args: JsonArray): JsonElement {
        fun arg(i: Int): JsonElement = args[i]
        fun optionsOf(i: Int): JsonObject = if (args.size() > i) args[i].asJsonObject else JsonObject()
        return when (method) {
            "getBalances" -> JsonArray().apply { client.getBalances().forEach { add(balanceJson(it)) } }
            "transferOnLedger" -> {
                val a = arg(0).asJsonObject
                sendJson(client.transferOnLedger(a.get("chain").asString, a.get("amount").asString, a.get("to").asString))
            }
            "send" -> {
                val a = arg(0).asJsonObject
                sendJson(client.send(a.get("chain").asString, a.get("amount").asString, a.get("to").asString))
            }
            "getTransferHold" -> client.getTransferHold(arg(0).asString)?.let { holdJson(it) } ?: JsonNull.INSTANCE
            "getWithdrawalHoldSetting" -> client.getWithdrawalHoldSetting().let { s ->
                JsonObject().apply {
                    addProperty("enabled", s.enabled)
                    putNullable("disableAt", s.disableAt)
                    addProperty("configured", s.configured)
                    add("known", JsonArray().apply { s.known.forEach { add(it) } })
                }
            }
            "speedUpTransfer" -> client.speedUpTransfer(arg(0).asString, arg(1).asString).let {
                JsonObject().apply { addProperty("umid", it.umid); addProperty("released", it.released); addProperty("attemptsLeft", it.attemptsLeft) }
            }
            "cancelHeldTransfer" -> JsonObject().apply { addProperty("umid", client.cancelHeldTransfer(arg(0).asString)) }
            "setWithdrawalHold" -> client.setWithdrawalHold(arg(0).asBoolean).let {
                JsonObject().apply { addProperty("umid", it.umid); addProperty("effectiveAt", it.effectiveAt) }
            }
            "learnKnownAddresses" -> client.learnKnownAddresses(
                arg(0).asJsonArray.map { it.asString },
                optionsOf(1).getAsJsonArray("ledgerTransferUmids")?.map { it.asString } ?: emptyList(),
            ).let { r ->
                JsonObject().apply {
                    addProperty("umid", r.umid)
                    add("umids", JsonArray().apply { r.umids.forEach { add(it) } })
                    addProperty("added", r.added)
                }
            }
            "waitForTransfer" -> {
                val options = optionsOf(1)
                val intervalMs = options.get("intervalMs")?.asLong ?: 2_000
                val timeoutMs = options.get("timeoutMs")?.asLong ?: 120_000
                val first = arg(0)
                if (first.isJsonPrimitive) {
                    client.waitForTransfer(first.asString, timeoutMs, intervalMs)
                } else {
                    val o = first.asJsonObject
                    client.waitForTransfer(o.get("umid").asString, timeoutMs, intervalMs, o.get("hold")?.let { holdArg(it.asJsonObject) })
                }
            }
            "quoteWalletCheck" -> quoteJson(client.quoteWalletCheck())
            "listWalletChecks" -> client.listWalletChecks(limit = optionsOf(0).get("limit")?.asInt ?: 20).let { page ->
                JsonObject().apply {
                    add("items", JsonArray().apply { page.items.forEach { add(summaryJson(it)) } })
                    putNullable("nextCursor", page.nextCursor)
                }
            }
            "getWalletCheck" -> client.getWalletCheck(arg(0).asString)?.let { checkResultJson(it) } ?: JsonNull.INSTANCE
            "shareWalletCheck" -> client.shareWalletCheck(arg(0).asString).let {
                JsonObject().apply {
                    addProperty("id", it.id); addProperty("token", it.token); addProperty("url", it.url); addProperty("sharedAt", it.sharedAt)
                }
            }
            "revokeWalletCheckShare" -> {
                client.revokeWalletCheckShare(arg(0).asString)
                JsonNull.INSTANCE
            }
            "leaveTenant" -> client.leaveTenant(optionsOf(0).get("tenantId")?.asString).let {
                JsonObject().apply { putNullable("umid", it.umid); addProperty("alreadyLeft", it.alreadyLeft) }
            }
            else -> fail("results.json has a case for '$method' which this test does not drive")
        }
    }

    // -- comparing requests ---------------------------------------------------

    /** Replaces the values that change every run, as the generators do. */
    private fun normalise(value: JsonElement, key: String? = null): JsonElement = when {
        key == "\$sigs" && value.isJsonObject -> JsonObject().apply { value.asJsonObject.keySet().forEach { addProperty(it, "{sig}") } }
        key == "\$expire" -> JsonParser.parseString("\"{expire}\"")
        value.isJsonObject -> JsonObject().apply { value.asJsonObject.entrySet().forEach { (k, v) -> add(k, normalise(v, k)) } }
        value.isJsonArray -> JsonArray().apply { value.asJsonArray.forEach { add(normalise(it)) } }
        else -> value
    }

    private fun describe(requests: List<Seen>): String = requests.joinToString("\n") { "${it.verb} ${it.base} ${it.path}" }

    @Test
    fun `every case in results json is what this client returns`() {
        assertTrue(cases.size() >= 58, "results.json should carry its 58 cases, has ${cases.size()}")
        val driven = mutableSetOf<String>()
        val failures = mutableListOf<String>()

        for (element in cases) {
            val case = element.asJsonObject
            driven.add(case.get("method").asString)
            // Every case is run, so one failure does not hide the next.
            try {
                runCase(case)
            } catch (e: AssertionError) {
                failures.add(e.message ?: e.toString())
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size()} cases differ:\n" + failures.joinToString("\n---\n"))

        // Every method the file pins is one this test drives.
        val pinned = cases.map { it.asJsonObject.get("method").asString }.toSet()
        assertEquals(pinned, driven)
    }

    private fun runCase(case: JsonObject) {
        run {
            val name = case.get("name").asString
            val method = case.get("method").asString

            val transport = ScriptedTransport(
                apiBase = VarnirNetworks.get().apiBaseUrl,
                reads = replies(case.getAsJsonObject("reads")),
                posts = replies(case.getAsJsonObject("posts")),
                ledger = case.getAsJsonArray("ledger").map { withNulls.toJson(it) },
            )
            val client = client(case.get("client").asString, transport)

            var result: JsonElement? = null
            var error: Throwable? = null
            try {
                result = call(client, method, case.getAsJsonArray("args"))
            } catch (e: Throwable) {
                error = e
            }

            // Every request, in order, counts included.
            val expectedRequests = case.getAsJsonArray("requests").map { it.asJsonObject }
            assertEquals(
                expectedRequests.size, transport.seen.size,
                "$name: issued ${transport.seen.size} requests, the vector records ${expectedRequests.size}:\n got\n${describe(transport.seen)}\n want\n" +
                    expectedRequests.joinToString("\n") { "${it.get("verb").asString} ${it.get("base").asString} ${it.get("path").asString}" },
            )
            expectedRequests.forEachIndexed { i, want ->
                val got = transport.seen[i]
                assertEquals(want.get("verb").asString, got.verb, "$name request $i verb")
                assertEquals(want.get("base").asString, got.base, "$name request $i base")
                assertEquals(want.get("path").asString, got.path, "$name request $i path")
                val wantBody = want.get("body")
                if (wantBody != null) {
                    assertNotNull(got.body, "$name request $i has a body")
                    assertEquals(normalise(wantBody), normalise(JsonParser.parseString(got.body!!)), "$name request $i body")
                } else {
                    assertEquals(null, got.body, "$name request $i has no body")
                }
            }

            if (case.has("error")) {
                val want = case.getAsJsonObject("error")
                val thrown = error ?: fail("$name: expected the error ${want.get("code").asString}, got the result $result")
                assertTrue(thrown is VarnirException, "$name: a VarnirException, got $thrown")
                thrown as VarnirException
                assertEquals(want.get("code").asString, thrown.code.name, "$name code")
                if (thrown is WalletCheckException) {
                    assertEquals(want.get("retry")?.asString, thrown.retry.wire, "$name retry")
                    assertEquals(want.get("serverCode")?.asString, thrown.serverCode, "$name serverCode")
                    assertEquals(want.get("status")?.asInt, thrown.status, "$name status")
                    assertEquals(want.get("retryAfterMs")?.asLong, thrown.retryAfterMs, "$name retryAfterMs")
                    assertEquals(want.getAsJsonArray("reasons")?.map { it.asString } ?: emptyList(), thrown.reasons, "$name reasons")
                }
                if (want.get("name")?.asString == "VarnirError") {
                    assertTrue(thrown !is WalletCheckException, "$name: a plain VarnirError, not a wallet-check error")
                }
            } else {
                if (error != null) throw AssertionError("$name: threw $error", error)
                assertEquals(case.get("result"), result, "$name result")
            }
        }
    }
}
