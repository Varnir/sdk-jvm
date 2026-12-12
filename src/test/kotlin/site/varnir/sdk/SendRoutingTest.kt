package site.varnir.sdk

import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `send()` routes by settlement mode: it settles on the ledger (no L1 gas)
 * when `to` is a Varnir identity, or an address of a Varnir wallet the
 * ledger can still credit; otherwise it takes (or, under [Settlement.L1],
 * always takes) the pre-existing L1 withdrawal path.
 *
 * Ported from the TypeScript SDK's `test/send-routing.test.ts` (the
 * reference, at commit cc630a4) - the same 8 cases, against this SDK's own
 * transport seam ([FakeTransport], which the rest of this suite already
 * uses to script [Transport.walk]/[Transport.walkChecked] without a real
 * network).
 *
 * One deliberate deviation from the TS reference's own comment: the L1
 * path's transaction is asserted with `$entry == "sign"`, not `"presign"` -
 * that is what the client ([Transactions.send]) actually sends; the
 * contract's own `vote()` rewrites it to `"presign"` server-side.
 */
class SendRoutingTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val recipientIdentity = "f".repeat(64)
    private val chain = "niles"

    /** What one `capture(...)` install recorded - the same shape as the TS reference test's own `capture()`. */
    private class Capture(val transport: FakeTransport, val sent: MutableList<GsonObject>) {
        val lookupCalls: Int get() = transport.checkedCalls.size
    }

    /**
     * Installs a scripted [FakeTransport]:
     *  - the wallet-by-address lookup ([Transport.walkChecked]) answers
     *    [lookupStatus]/[lookupBody] by default (a 404, "not a Varnir
     *    address" - the common case when a test doesn't care about it), or
     *    throws when [lookupThrows] - simulating a genuine transport failure
     *    (not a 404) rather than an HTTP answer.
     *  - every ledger POST ([Transport.walk] with a body) is captured into
     *    [Capture.sent] and answered by `postResponder(tx, callIndex)` when
     *    given, else a plain commit.
     *  - any other GET answers a benign empty object.
     */
    private fun capture(
        lookupStatus: Int = 404,
        lookupBody: String = """{"status":404,"error":"not found"}""",
        lookupThrows: Boolean = false,
        postResponder: ((tx: GsonObject, callIndex: Int) -> String?)? = null,
    ): Capture {
        val sent = mutableListOf<GsonObject>()
        val transport = FakeTransport { _, body ->
            if (body != null) {
                val envelope = JsonParser.parseString(body).asJsonObject
                sent.add(envelope)
                postResponder?.invoke(envelope, sent.size)
                    ?: """{"${'$'}umid":"umid-${sent.size}","${'$'}summary":{"commit":1}}"""
            } else {
                "{}"
            }
        }
        transport.checkedRespond = { _, _ ->
            if (lookupThrows) {
                throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "gateway down (simulated)")
            }
            lookupStatus to lookupBody
        }
        return Capture(transport, sent)
    }

    private fun Capture.client() = VarnirClient(identity = identity, privateKey = testKey, transport = transport)

    private fun GsonObject.tx(): GsonObject = getAsJsonObject("\$tx")

    // --- Transport.gatewayGetChecked must distinguish an HTTP 404 so send()'s
    // routing can tell "not a Varnir address" from any other lookup failure. ---
    @Test
    fun `gatewayGetChecked reports an HTTP 404 as a GatewayHttpException carrying status 404`() {
        val transport = FakeTransport { _, _ -> "{}" }
        transport.checkedRespond = { _, _ -> 404 to """{"status":404,"error":"not found"}""" }

        val exception = assertFailsWith<GatewayHttpException> {
            transport.gatewayGetChecked(listOf("http://g.invalid"), "/wallets/by-address/TRX-NILE/0xdead")
        }
        assertEquals(404, exception.status)
    }

    // --- Transport.walkChecked must not let one gateway's non-2xx
    // short-circuit the lookup on a multi-gateway network: it tries the
    // NEXT host, exactly like gateway-get.ts's own gatewayGet. ---
    @Test
    fun `walkChecked tries the next gateway on a non-2xx and resolves from the one that answers 2xx`() {
        val transport = FakeTransport { _, _ -> "{}" }
        var attempts = 0
        transport.checkedRespond = { _, _ ->
            attempts++
            if (attempts == 1) 404 to """{"status":404,"error":"not found"}"""
            else 200 to """{"id":"W","owner":"B"}"""
        }

        val result = transport.gatewayGetChecked(
            listOf("http://g1.invalid", "http://g2.invalid"),
            "/wallets/by-address/TRX-NILE/0xdead",
        )
        assertEquals("W", Json.str(result, "id"))
        assertEquals(2, attempts, "both gateways should have been tried")
    }

    @Test
    fun `walkChecked reports the LAST host's status when every gateway answers non-2xx`() {
        val transport = FakeTransport { _, _ -> "{}" }
        var attempts = 0
        transport.checkedRespond = { _, _ ->
            attempts++
            if (attempts == 1) 500 to "server error" else 404 to """{"status":404,"error":"not found"}"""
        }

        val exception = assertFailsWith<GatewayHttpException> {
            transport.gatewayGetChecked(
                listOf("http://g1.invalid", "http://g2.invalid"),
                "/wallets/by-address/TRX-NILE/0xdead",
            )
        }
        assertEquals(404, exception.status, "the last host tried (g2, a 404) should win over the first (g1, a 500)")
        assertEquals(2, attempts, "both gateways should have been tried")
    }

    // --- Case 1: `to` is a 64-hex identity - settles on the ledger, no lookup. ---
    @Test
    fun `case 1 - a send to an identity settles on the ledger without a lookup`() {
        val cap = capture()
        val result = cap.client().send(chain = chain, amount = "1", to = recipientIdentity)

        val tx = cap.sent[0].tx()
        assertEquals("transfer", tx.get("\$entry").asString)
        val to = tx.getAsJsonObject("\$o").getAsJsonObject("to")
        assertEquals(recipientIdentity, to.get("\$stream").asString)
        assertFalse(to.has("wallet"), "no \$o.to.wallet - the recipient was named directly, not resolved")
        assertEquals(0, cap.lookupCalls)
        assertEquals("ledger", result.settledOn)
    }

    // --- Case 2: `to` is an address that resolves to a Varnir wallet. ---
    @Test
    fun `case 2 - a resolved address settles on the ledger`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupStatus = 200, lookupBody = """{"id":"W","owner":"B"}""")
        val result = cap.client().send(chain = chain, amount = "1", to = address)

        val tx = cap.sent[0].tx()
        assertEquals("transfer", tx.get("\$entry").asString)
        val to = tx.getAsJsonObject("\$o").getAsJsonObject("to")
        assertEquals("B", to.get("\$stream").asString)
        assertEquals("W", to.get("wallet").asString)
        assertEquals(address, tx.getAsJsonObject("\$i").getAsJsonObject("owner").get("toAddress").asString)
        assertEquals("ledger", result.settledOn)
    }

    // --- Case 3: the lookup 404s - falls back to the pre-existing L1 path. ---
    @Test
    fun `case 3 - a 404 lookup takes today's L1 path`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupStatus = 404)
        val result = cap.client().send(chain = chain, amount = "1", to = address)

        val tx = cap.sent[0].tx()
        assertEquals("sign", tx.get("\$entry").asString)
        assertEquals(address, tx.getAsJsonObject("\$i").getAsJsonObject("owner").get("to").asString)
        assertEquals("l1", result.settledOn)
    }

    // --- Case 4: the lookup resolves to an unassigned pool wallet (owner: null) - L1 path. ---
    @Test
    fun `case 4 - an unassigned pool wallet takes the L1 path`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupStatus = 200, lookupBody = """{"owner":null}""")
        val result = cap.client().send(chain = chain, amount = "1", to = address)

        val tx = cap.sent[0].tx()
        assertEquals("sign", tx.get("\$entry").asString)
        assertEquals("l1", result.settledOn)
    }

    // --- Case 5: settlement 'l1' skips the lookup entirely, even for a resolvable address. ---
    @Test
    fun `case 5 - settlement L1 skips the lookup even for a resolvable address`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupStatus = 200, lookupBody = """{"id":"W","owner":"B"}""")
        val result = cap.client().send(chain = chain, amount = "1", to = address, settlement = Settlement.L1)

        val tx = cap.sent[0].tx()
        assertEquals("sign", tx.get("\$entry").asString)
        assertEquals(0, cap.lookupCalls)
        assertEquals("l1", result.settledOn)
    }

    // --- Case 6: settlement 'ledger' with a 404 lookup - refuses, sends nothing. ---
    @Test
    fun `case 6 - settlement LEDGER with no route refuses and sends nothing`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupStatus = 404)

        val exception = assertFailsWith<VarnirException> {
            cap.client().send(chain = chain, amount = "1", to = address, settlement = Settlement.LEDGER)
        }
        assertEquals(VarnirErrorCode.VALIDATION, exception.code)
        assertEquals(
            "$address is not a Varnir identity or wallet on $chain, and settlement 'ledger' does not allow L1",
            exception.message,
        )
        assertTrue(cap.sent.isEmpty())
    }

    // --- Case 7: the lookup itself fails (network error, not a 404). ---
    @Test
    fun `case 7 - AUTO falls back to L1 when the lookup itself fails (not a 404)`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupThrows = true)
        val result = cap.client().send(chain = chain, amount = "1", to = address)

        val tx = cap.sent[0].tx()
        assertEquals("sign", tx.get("\$entry").asString)
        assertEquals("l1", result.settledOn)
    }

    @Test
    fun `case 7 - LEDGER rethrows a lookup outage instead of falling back`() {
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(lookupThrows = true)

        assertFailsWith<VarnirException> {
            cap.client().send(chain = chain, amount = "1", to = address, settlement = Settlement.LEDGER)
        }
        assertTrue(cap.sent.isEmpty())
    }

    // --- Case 8: the address resolves, but the wallet's owner was recovered. ---
    @Test
    fun `case 8 - AUTO falls back to L1 after a recovered-identity refusal`() {
        val newIdentity = "c".repeat(64)
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(
            lookupStatus = 200,
            lookupBody = """{"id":"W","owner":"B"}""",
            postResponder = { _, callIndex ->
                if (callIndex == 1) {
                    """{"${'$'}umid":"u-1","${'$'}summary":{"commit":0,"errors":["Identity recovered - new identity is $newIdentity"]}}"""
                } else {
                    null
                }
            },
        )
        val result = cap.client().send(chain = chain, amount = "1", to = address)

        assertEquals(2, cap.sent.size, "exactly two transactions were attempted: the ledger credit, then the L1 fallback")
        assertEquals("transfer", cap.sent[0].tx().get("\$entry").asString)
        assertEquals("sign", cap.sent[1].tx().get("\$entry").asString)
        assertEquals("l1", result.settledOn)
    }

    @Test
    fun `case 8 - LEDGER rethrows the recovered-identity refusal instead of falling back`() {
        val newIdentity = "c".repeat(64)
        val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
        val cap = capture(
            lookupStatus = 200,
            lookupBody = """{"id":"W","owner":"B"}""",
            postResponder = { _, _ ->
                """{"${'$'}umid":"u-1","${'$'}summary":{"commit":0,"errors":["Identity recovered - new identity is $newIdentity"]}}"""
            },
        )

        val exception = assertFailsWith<VarnirException> {
            cap.client().send(chain = chain, amount = "1", to = address, settlement = Settlement.LEDGER)
        }
        assertTrue(exception.message?.contains("Identity recovered") == true)
        assertEquals(1, cap.sent.size, "exactly one transaction was attempted (no L1 fallback)")
    }
}
