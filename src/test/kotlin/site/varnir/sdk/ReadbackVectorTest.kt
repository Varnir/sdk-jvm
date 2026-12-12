package site.varnir.sdk

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cross-language conformance for read-after-write: reading back the streams a
 * committed transaction created, through lagging and failing gateways.
 *
 * `readback.json` is generated FROM `@varnir/chain-client` by
 * `generate-readback.ts` and copied onto the test classpath by
 * build.gradle.kts. [ReadbackTransport] overrides [Transport.walk] the way
 * [FakeTransport] does: a "transport" answer is that host failing, and the
 * next one is asked. A stream that never appears must be OUTCOME_UNKNOWN
 * carrying the committed umid - never NOT_FOUND, which a caller reads as
 * "nothing happened" and resends.
 */
class ReadbackVectorTest {
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"

    private class ReadbackTransport(private val case: JsonObject) : Transport() {
        private val gateways = case.get("gateways").asInt
        private val queues = case.getAsJsonObject("answers").entrySet()
            .associate { (id, answers) -> id to answers.asJsonArray.map { it.asJsonObject }.toMutableList() }
            .toMutableMap()
        val readGateways = mutableMapOf<String, MutableList<Int>>()
        var sent = 0

        /** The own-stream node read (tag-free fees, B7): no answer, so the transfer goes untagged as recorded. */
        override fun postStream(baseUrl: String, body: String, timeout: java.time.Duration): Pair<Int, String> =
            throw java.io.IOException("no node in this test")

        override fun sendOnce(baseUrl: String, path: String, body: String): String {
            sent++
            val created = case.getAsJsonArray("created").joinToString(",") { """{"id":"${it.asString}"}""" }
            return """{"${'$'}umid":"${case.get("umid").asString}","${'$'}summary":{"commit":1},""" +
                """"${'$'}streams":{"new":[$created]}}"""
        }

        override fun walk(baseUrls: List<String>, path: String, body: String?): String {
            val id = path.removePrefix("/console/stream/").takeIf { it != path } ?: return """{"tokens":{}}"""
            for (gateway in 0 until gateways) {
                readGateways.getOrPut(id) { mutableListOf() }.add(gateway)
                val queue = queues.getOrPut(id) { mutableListOf() }
                val answer = when {
                    queue.size > 1 -> queue.removeAt(0)
                    queue.size == 1 -> queue[0]
                    else -> null
                }
                when (answer?.get("kind")?.asString ?: "notFound") {
                    "transport" -> continue
                    "doc" -> return answer!!.get("body").toString()
                    else -> return """{"error":"Stream not found"}"""
                }
            }
            throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "every gateway failed (simulated)")
        }
    }

    @Test
    fun `readback matches the reference`() {
        val stream = javaClass.classLoader.getResourceAsStream("readback.json")
        assertNotNull(stream, "readback.json missing - see build.gradle.kts")
        val cases = JsonParser.parseString(stream.bufferedReader().readText()).asJsonObject.getAsJsonArray("cases")
        assertTrue(cases.size() > 0, "no cases loaded")

        for (element in cases) {
            val case = element.asJsonObject
            val name = case.get("name").asString
            val transport = ReadbackTransport(case)
            val client = VarnirClient(identity = "id0", privateKey = testKey, transport = transport)
            client.createdStreamRetryDelaysMs = List(5) { 0L }
            val expected = case.getAsJsonObject("expected")

            var result: SendResult? = null
            var error: VarnirException? = null
            try {
                result = client.transferOnLedger("niles", "1.5", "f".repeat(64))
            } catch (e: VarnirException) {
                error = e
            }

            if (expected.get("outcome").asString == "OUTCOME_UNKNOWN") {
                assertNull(result, "$name: an unknown outcome must not read as a settled transfer")
                assertNotNull(error, name)
                assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, error.code, name)
                assertEquals(expected.get("committedUmid").asString, error.committedUmid, name)
                assertFalse(error.retryable, name)
            } else {
                assertNull(error, "$name: ${error?.message}")
                assertEquals(expected.get("outcome").asString == "held", result!!.held, name)
                assertEquals(expected.get("proposalId")?.asString, result.proposal?.id, name)
            }
            for ((id, count) in expected.getAsJsonObject("reads").entrySet()) {
                assertEquals(count.asInt, transport.readGateways[id]?.size ?: 0, "$name: reads of $id")
            }
            for ((id, want) in expected.getAsJsonObject("readGateways").entrySet()) {
                assertEquals(want.asJsonArray.map { it.asInt }, transport.readGateways[id] ?: emptyList<Int>(), "$name: gateways of $id")
            }
            assertEquals(1, transport.sent, "$name: exactly one transaction")
        }
    }

    /**
     * An interrupt (the JVM's cancellation) during the read-back must still
     * end in OUTCOME_UNKNOWN with the committed umid - never a bare
     * InterruptedException, which reads as an abort to retry and would pay
     * twice. Driven from the vector case whose proposal lags, with the backoff
     * lengthened so the interrupt lands mid-read-back.
     */
    @Test
    fun `an interrupt during the read-back is OUTCOME_UNKNOWN, not an abort`() {
        val stream = javaClass.classLoader.getResourceAsStream("readback.json")
        assertNotNull(stream, "readback.json missing - see build.gradle.kts")
        val case = JsonParser.parseString(stream.bufferedReader().readText()).asJsonObject
            .getAsJsonArray("cases").map { it.asJsonObject }
            .single { it.get("name").asString == "held-behind-two-lagging-reads" }
        val transport = ReadbackTransport(case)
        val client = VarnirClient(identity = "id0", privateKey = testKey, transport = transport)
        client.createdStreamRetryDelaysMs = List(5) { 3_600_000L }

        var error: Throwable? = null
        var interruptFlag = false
        val worker = Thread {
            try {
                client.transferOnLedger("niles", "1.5", "f".repeat(64))
            } catch (e: Throwable) {
                error = e
            }
            interruptFlag = Thread.currentThread().isInterrupted
        }
        worker.start()
        Thread.sleep(200)
        worker.interrupt()
        worker.join(5_000)

        val e = error
        assertTrue(e is VarnirException, "got $e")
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, e.code)
        assertEquals(case.get("umid").asString, e.committedUmid)
        assertFalse(e.retryable)
        assertTrue(e.cause is InterruptedException, "the interrupt is the cause")
        assertTrue(interruptFlag, "the interrupt flag is restored")
        assertEquals(1, transport.sent, "exactly one transaction")
    }
}
