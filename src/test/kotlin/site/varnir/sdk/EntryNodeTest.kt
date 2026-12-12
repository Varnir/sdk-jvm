package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Entry-node selection and the lock-retry send, ported from
 * `chain-client/test/entry-node.test.ts`. The golden vectors are the ones the
 * TypeScript client and the minigate check, so a tagged transfer enters at the
 * same node as the tenant gateway's writes.
 */
class EntryNodeTest {

    private fun id(c: Char) = c.toString().repeat(64)

    private val vectors = mapOf(
        'a' to listOf(2, 0, 1, 3),
        'b' to listOf(3, 1, 2, 0),
        'c' to listOf(0, 1, 3, 2),
        'd' to listOf(1, 3, 2, 0),
        'e' to listOf(0, 3, 1, 2),
    )

    @Test
    fun `a stream picks the same rendezvous order as the TypeScript client`() {
        for ((c, order) in vectors) assertEquals(order, EntryNode.order(listOf(0, 1, 2, 3), id(c)), c.toString())
    }

    @Test
    fun `same label picks the same position whatever the node urls are`() {
        val minigate = (1..4).map { "http://node$it:5260" }
        val public = (1..4).map { "https://node$it-testnet.varnir.site" }
        for (c in vectors.keys) {
            assertEquals(
                EntryNode.order(minigate, id(c)).map { minigate.indexOf(it) },
                EntryNode.order(public, id(c)).map { public.indexOf(it) },
            )
        }
    }

    @Test
    fun `tenantEntryLabel lower-cases the id`() {
        assertEquals(id('a'), EntryNode.tenantEntryLabel(id('a').uppercase()))
        for ((c, order) in vectors) {
            assertEquals(order, EntryNode.order(listOf(0, 1, 2, 3), EntryNode.tenantEntryLabel(id(c).uppercase())), c.toString())
        }
    }

    private val nodes = (1..4).map { "http://n$it.test" }
    private val committed = """{"${'$'}umid":"u","${'$'}summary":{"total":4,"vote":4,"commit":1}}"""
    private fun refusal(msg: String) = """{"${'$'}umid":"","${'$'}summary":{"total":1,"vote":0,"commit":0,"errors":["$msg"]}}"""

    @Test
    fun `sendToStreamNode enters at the label's node`() {
        val transport = FakeTransport { _, _ -> committed }
        transport.sendToStreamNode(nodes, "{}", id('a'))
        assertEquals(listOf(nodes[2] + "/"), transport.requests)
    }

    @Test
    fun `a lock refusal is resent after a jittered wait and then succeeds`() {
        var calls = 0
        val transport = FakeTransport { _, _ -> if (++calls < 3) refusal("Busy Locks") else committed }
        val sleeps = mutableListOf<Long>()
        transport.sendToStreamNode(nodes, "{}", id('a'), random = { 1.0 }, sleep = { sleeps.add(it) })
        assertEquals(3, calls)
        assertEquals(listOf(250L, 500L), sleeps)
    }

    @Test
    fun `lock refusals stop after the attempts and surface as they are`() {
        var calls = 0
        val transport = FakeTransport { _, _ -> calls++; refusal("IBL01") }
        val e = assertFailsWith<LedgerRejectionException> {
            transport.sendToStreamNode(nodes, "{}", id('a'), attempts = 3, sleep = {})
        }
        assertEquals(3, calls)
        assertTrue(e.message!!.contains("IBL01"))
    }

    @Test
    fun `any other refusal is not retried`() {
        var calls = 0
        val transport = FakeTransport { _, _ -> calls++; refusal("Insufficient funds") }
        assertFailsWith<LedgerRejectionException> { transport.sendToStreamNode(nodes, "{}", id('a'), sleep = {}) }
        assertEquals(1, calls)
    }

    @Test
    fun `Transaction Exists on a resend is an unknown outcome, never a clean refusal`() {
        var calls = 0
        val transport = FakeTransport { _, _ -> if (++calls == 1) refusal("Busy Locks") else refusal("Transaction Exists") }
        val e = assertFailsWith<LedgerRejectionException> { transport.sendToStreamNode(nodes, "{}", id('a'), sleep = {}) }
        assertTrue(e.afterTransportFailure)
        // The first send's own "Transaction Exists" (attempt 1) would be a plain refusal.
        calls = 100
        val e2 = assertFailsWith<LedgerRejectionException> {
            FakeTransport { _, _ -> refusal("Transaction Exists") }.sendToStreamNode(nodes, "{}", id('a'), sleep = {})
        }
        assertFalse(e2.afterTransportFailure)
    }
}
