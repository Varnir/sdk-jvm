package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The order book read (`/book/orders` first, `/orders` when it is not a list)
 * and the advisory reserved/available guard behind `send`, `transferOnLedger`,
 * `createOrder` and `buildSwap`. The shared vectors pin the request counts and
 * the `getBalances` figures; the guard's decisions are pinned here.
 */
class ReservedGuardTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"
    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val config = VarnirNetworks.get()
    private val committed = """{"${'$'}umid":"umid-1","${'$'}summary":{"vote":3,"commit":1},"${'$'}streams":{"new":[]}}"""

    private fun order(maker: String, amount: String, hash: String) =
        """{"orderHash":"$hash","order":{"maker":"$maker","give":{"network":"TRX-NILE","token":"#native","amount":"$amount"}}}"""

    private fun transport(
        book: String?,
        state: String = """{"layer2":{"TRX-NILE":{"#native":{"balance":"1500000"}}}}""",
    ): ScriptedTransport {
        val reads = mutableMapOf("/console/stream/$identity" to listOf(Reply(200, state)))
        if (book != null) reads["/book/orders"] = listOf(Reply(200, book))
        return ScriptedTransport(config.apiBaseUrl, reads = reads, ledger = listOf(committed))
    }

    private fun client(t: Transport, strict: Boolean = false) =
        VarnirClient(identity = identity, config = config, privateKey = privateKey, transport = t, strictReservedGuard = strict)

    @Test
    fun `the book is read from book orders, and only falls back to orders when that is not a list`() {
        val t = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf("/book/orders" to listOf(Reply(200, "[]")), "/orders" to listOf(Reply(200, "[]"))),
        )
        client(t).getOrderBook()
        assertEquals(listOf("/book/orders"), t.seen.map { it.path })

        val legacy = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf(
                "/book/orders" to listOf(Reply(200, """{"error":"LEVEL_NOT_FOUND"}""")),
                "/orders" to listOf(Reply(200, "[" + order(other, "5", "H") + "]")),
            ),
        )
        assertEquals(1, client(legacy).getOrderBook().size)
        assertEquals(listOf("/book/orders", "/orders"), legacy.seen.map { it.path })
    }

    @Test
    fun `a send that would strand the identity's own open order is refused before anything is signed`() {
        val t = transport("[" + order(identity, "1000000", "OPEN") + "]")
        val error = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", other) }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, error.code)
        assertTrue(error.message!!.contains("available balance of 500000"), error.message)
        assertTrue(t.seen.none { it.base == "ledger" }, "nothing was submitted")

        // The L1 withdrawal path has the same guard.
        val withdrawal = transport("[" + order(identity, "1000000", "OPEN") + "]")
        val e2 = assertFailsWith<VarnirException> { client(withdrawal).send("niles", "1", "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH") }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, e2.code)
    }

    @Test
    fun `an amount within what is available goes through, and other makers' orders reserve nothing`() {
        val t = transport("[" + order(identity, "400000", "OPEN") + "," + order(other, "9000000", "THEIRS") + "]")
        val result = client(t).transferOnLedger("niles", "1", other)
        assertEquals("umid-1", result.umid)
    }

    @Test
    fun `an approved order's give is already out of the balance and is not subtracted twice`() {
        val state = """{"layer2":{"TRX-NILE":{"#native":{"balance":"1500000"}}},"orderHold":{"APPROVED":{"network":"TRX-NILE","token":"#native","amount":"1000000"}}}"""
        val t = transport("[" + order(identity, "1000000", "APPROVED") + "]", state)
        assertEquals("umid-1", client(t).transferOnLedger("niles", "1", other).umid)
    }

    @Test
    fun `an unreadable book proceeds by default and is a hard error under strictReservedGuard`() {
        // No book entry at all: a dead gateway.
        assertEquals("umid-1", client(transport(book = null)).transferOnLedger("niles", "1", other).umid)

        val strict = transport(book = null)
        val error = assertFailsWith<VarnirException> { client(strict, strict = true).transferOnLedger("niles", "1", other) }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, error.code)
        assertTrue(error.message!!.contains("strictReservedGuard"))
        assertTrue(strict.seen.none { it.base == "ledger" })
    }

    @Test
    fun `createOrder is held to what is still available`() {
        val t = transport("[" + order(identity, "1000000", "OPEN") + "]")
        val error = assertFailsWith<VarnirException> {
            client(t).createOrder(OrderLeg("niles", "1"), OrderLeg("niles", "1"), 1800000000000L)
        }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, error.code)
    }

    @Test
    fun `getBalances reports reserved, available and held, and a malformed row is not evidence of a reservation`() {
        val state = """{"layer2":{"TRX-NILE":{"#native":{"balance":"2500000"}}}}"""
        val rows = "[" + order(identity, "1000000", "OPEN") + "," + order(identity, "not-a-number", "BAD") + "]"
        val balance = client(transport(rows, state)).getBalances().single()
        assertEquals("1000000", balance.reserved)
        assertEquals("1500000", balance.available)
        assertTrue(balance.reservedKnown)
        assertEquals("0", balance.held)
        assertEquals("TRX", balance.symbol)
    }
}
