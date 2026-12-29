package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [VarnirException.retryable] when nobody answers. A read is safe to call
 * again. A submitted write is not: a node may have committed it and lost the
 * reply, and calling again signs a NEW transaction, which can pay twice. The
 * code stays NODE_UNREACHABLE either way. The calls whose repeat the SDK makes
 * safe itself (onboard, leaveTenant, createInvoice with a retry token) stay
 * retryable.
 */
class UnansweredWriteTest {

    private val key = "0x" + "11".repeat(32)
    private val config = VarnirNetworks.get(VarnirNetworks.TESTNET)
    private val other = "e".repeat(64)

    /** No host answers anything; the scanner API is a closed port. */
    private fun client(identity: String = "f".repeat(64)) = VarnirClient(
        identity = identity,
        config = config.copy(contracts = config.contracts + ("tenants" to "d".repeat(64)), apiBaseUrl = "http://127.0.0.1:1"),
        privateKey = key,
        transport = FakeTransport.always("{}").apply { downHosts = listOf("://") },
    )

    private fun order(maker: String) =
        VarnirClient(
            identity = maker,
            config = config,
            privateKey = key,
            transport = FakeTransport.always("{}"),
        ).createOrder(OrderLeg("sep", "1"), OrderLeg("niles", "1"), 9_999_999_999_999)

    @Test
    fun `only a call that is safe to repeat is retryable`() {
        val client = client()
        val mine = order(client.identity)
        val theirs = order(other)
        val calls = listOf<Triple<String, Boolean, () -> Any?>>(
            Triple("cancelOrder", false) { client.cancelOrder(other) },
            Triple("postOrder", false) { client.postOrder(mine) },
            Triple("fillOrder", false) { client.fillOrder(theirs) },
            Triple("createScannerInvoice", false) { client.createScannerInvoice(listOf(other), "x", "1") },
            Triple("leaveTenant", true) { client.leaveTenant() },
            Triple("onboard", true) { client.onboard() },
        )
        val got = calls.map { (name, _, call) ->
            val e = assertFailsWith<VarnirException>(name) { call() }
            Triple(name, e.code, e.retryable)
        }
        assertEquals(calls.map { (name, safe, _) -> Triple(name, VarnirErrorCode.NODE_UNREACHABLE, safe) }, got)
    }

    /**
     * The gateway that did not answer may have booked the order, so the other
     * one's refusal does not settle it. A 5xx with a JSON body is no answer
     * either.
     */
    @Test
    fun `an order one gateway refused and another did not answer is unknown`() {
        val refusals = listOf(
            """{"status":"fail","error":"Malformed order"}""",
            """{"status":"fail","code":"plan_limit","limit":"openOrders","planId":"free","count":5,"cap":5}""",
            """{"status":"fail","code":"APPROVAL_REQUIRED","error":"Order needs approval"}""",
        )
        val mine = order("f".repeat(64))
        for (refusal in refusals) for (lost in listOf(true, false)) {
            val transport = object : Transport() {
                override fun gatewayExchange(baseUrl: String, suffix: String, body: String?): Pair<Int, String> = when {
                    baseUrl == config.gateways.first() -> 200 to refusal
                    lost -> throw java.io.IOException("simulated failure for $baseUrl")
                    else -> 503 to """{"error":"upstream"}"""
                }
            }
            val client = VarnirClient(identity = "f".repeat(64), config = config, privateKey = key, transport = transport)
            val e = assertFailsWith<VarnirException>(refusal) { client.postOrder(mine) }
            assertEquals(VarnirErrorCode.NODE_UNREACHABLE to false, e.code to e.retryable, "$refusal lost=$lost")
            assertTrue(e.message!!.contains("may be resting"), e.message)
            // The plan cap and the approval gate stay visible, without deciding the outcome.
            val named = when {
                "plan_limit" in refusal -> VarnirErrorCode.PLAN_LIMIT
                "APPROVAL_REQUIRED" in refusal -> VarnirErrorCode.TREASURY_GATED
                else -> null
            }
            assertEquals(named, (e.cause as? VarnirException)?.code, refusal)
        }
    }
}
