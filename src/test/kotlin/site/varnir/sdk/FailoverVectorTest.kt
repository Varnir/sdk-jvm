package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Cross-language conformance for node failover: [Transport.sendToAnyNode]
 * must reach the same outcome as the TypeScript reference for a scripted
 * sequence of node answers.
 *
 * `failover.json` is generated FROM `@varnir/chain-client` by
 * `generate-failover.ts` - the same file the Python and .NET ports read,
 * copied in at build time (see `build.gradle.kts`). The point of
 * `afterTransportFailure` is the replay-crash hazard: a rejection that
 * follows a lost reply may mean an earlier node already committed, so the
 * caller must not treat it as a clean refusal safe to edit and retry.
 */
class FailoverVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("failover.json")
            ?: error(
                "failover.json missing. It is copied from the Python SDK at " +
                    "build time - run from the SDK root so the relative path resolves."
            )
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun answersOf(case: JsonObject) = case.getAsJsonArray("answers").map { a ->
        val obj = a.asJsonObject
        val kind = obj.get("kind").asString
        val json = if (kind == "body") obj.get("body").toString() else obj.get("text")?.asString
        val status = if (kind == "body" && obj.has("status")) obj.get("status").asInt else null
        Triple(kind, json, status)
    }

    /** After a lost reply, "already filled" can be about our own fill: a fill of the next order would pay twice. */
    @Test
    fun `marketOrder matches TypeScript`() {
        val cases = vectors.getAsJsonArray("marketOrders")
        assertEquals(true, cases.size() > 0, "vectors present")

        for (element in cases) {
            val case = element.asJsonObject
            val name = case.get("name").asString
            val expected = case.getAsJsonObject("expected")
            val give = case.getAsJsonObject("give")
            val transport = FakeTransport.sequenced(answersOf(case), read = case.get("book").toString())
            val client = transport.client(privateKey = "0x" + "11".repeat(32))
            val fill = {
                client.marketOrder(OrderLeg(give.get("chain").asString, give.get("amount").asString), case.get("wantNetwork").asString)
            }

            if (expected.get("outcome").asString == "committed") {
                assertEquals(listOf(expected.get("umid").asString to expected.get("orderHash").asString), fill().fills, name)
            } else if (expected.get("outcome").asString == "error") {
                val exception = assertFailsWith<VarnirException>(name) { fill() }
                assertEquals(expected.get("code").asString, exception.code.name, name)
                assertEquals(expected.get("retryable").asBoolean, exception.retryable, name)
            } else {
                val exception = assertFailsWith<LedgerRejectionException>(name) { fill() }
                assertEquals(expected.get("code").asString, exception.code.name, name)
                assertEquals(expected.get("afterTransportFailure").asBoolean, exception.afterTransportFailure, name)
                assertEquals(expected.get("message").asString, exception.message, name)
            }
            assertEquals(expected.get("calls").asInt, transport.answerIndex, "$name node calls")
        }
    }

    @Test
    fun `matches TypeScript for every failover case`() {
        val cases = vectors.getAsJsonArray("cases")
        assertEquals(true, cases.size() > 0, "vectors present")

        for (element in cases) {
            val case = element.asJsonObject
            val name = case.get("name").asString
            val answers = answersOf(case)
            val transport = FakeTransport.sequenced(answers)
            val nodes = answers.indices.map { "http://node$it.test" }
            val expected = case.getAsJsonObject("expected")

            when (expected.get("outcome").asString) {
                "committed" -> {
                    val result = transport.sendToAnyNode(nodes, "{}")
                    val expectedUmid = expected.get("umid")
                    if (expectedUmid == null || expectedUmid.isJsonNull) {
                        assertEquals(false, result.has("\$umid"), name)
                    } else {
                        assertEquals(expectedUmid.asString, Json.str(result, "\$umid"), name)
                    }
                }
                "rejection" -> {
                    val exception = assertFailsWith<LedgerRejectionException>(name) {
                        transport.sendToAnyNode(nodes, "{}")
                    }
                    assertEquals(expected.get("code").asString, exception.code.name, name)
                    assertEquals(
                        expected.get("afterTransportFailure").asBoolean,
                        exception.afterTransportFailure,
                        name,
                    )
                    val priorUmid = expected.get("priorUmid")
                    if (priorUmid == null || priorUmid.isJsonNull) {
                        assertNull(exception.priorUmid, name)
                    } else {
                        assertEquals(priorUmid.asString, exception.priorUmid, name)
                    }
                    assertEquals(expected.get("umid").takeUnless { it.isJsonNull }?.asString, exception.umid, name)
                    expected.get("errors")?.let { given ->
                        // null: the node gave no error, so the message is this SDK's own.
                        val message = expected.get("message").takeUnless { it.isJsonNull }?.asString
                        assertEquals(message ?: exception.message, exception.message, name)
                        val errors = if (given.isJsonNull) listOf(exception.message) else given.asJsonArray.map { it.asString }
                        assertEquals(errors, exception.errors, name)
                    }
                }
                else -> {
                    val exception = assertFailsWith<VarnirException>(name) {
                        transport.sendToAnyNode(nodes, "{}")
                    }
                    assertEquals(expected.get("code").asString, exception.code.name, name)
                    assertEquals(expected.get("retryable").asBoolean, exception.retryable, name)
                }
            }
            // Exactly as many node requests as the reference: a rejection
            // stops the loop, so its bytes are never replayed to another node.
            assertEquals(expected.get("calls").asInt, transport.answerIndex, "$name node calls")
        }
    }
}
