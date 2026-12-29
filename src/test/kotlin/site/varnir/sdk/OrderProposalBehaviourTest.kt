package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Order proposals (G1): the refusals and the routing the shared vectors only
 * touch at their first request. (NOT PINNED beyond that; transcribed from
 * `varnir-client.ts`.)
 */
class OrderProposalBehaviourTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val config = VarnirNetworks.get()
    private val ownWire = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(privateKey))
    private val ownHash = keyHashHex(ownWire)
    private val meta = "/console/stream/$identity%3Astream"
    private val state = "/console/stream/$identity"
    private val proposalPath = "/console/stream/PROP1"
    private val leg = OrderLeg("niles", "1.5")
    private val expire = 1800000000000L

    private fun authority(stake: Int, label: String) =
        """{"authorities":[{"public":"$ownWire","type":"secp256k1","stake":$stake,"label":"$label"}]}"""

    private fun proposalDoc(
        proposedBy: String = "f".repeat(64),
        expiresAt: String = "2099-01-01T00:00:00.000Z",
        extra: String = "",
        orderExpire: Long = expire,
    ) = """{"kind":"swap-order","identity":"$identity","order":{"maker":"$identity","give":{"network":"TRX-NILE","token":"#native","amount":"1500000"},""" +
        """"want":{"network":"TRX-NILE","token":"#native","amount":"1500000"},"expire":$orderExpire,"salt":"aa"},"sig":"SIG","orderHash":"HASH",""" +
        """"proposedBy":"$proposedBy","at":"2026-10-02T12:00:00.000Z","expiresAt":"$expiresAt"$extra}"""

    private fun client(reads: Map<String, String>, ledger: List<String> = emptyList(), posts: Map<String, String> = emptyMap()): Pair<VarnirClient, ScriptedTransport> {
        val t = ScriptedTransport(
            config.apiBaseUrl,
            reads = reads.mapValues { listOf(Reply(200, it.value)) },
            posts = posts.mapValues { listOf(Reply(200, it.value)) },
            ledger = ledger,
        )
        return VarnirClient(identity = identity, config = config, privateKey = privateKey, transport = t) to t
    }

    private fun refusal(block: () -> Unit): VarnirException = assertFailsWith { block() }

    @Test
    fun `a proposal's terms come from its own stream, and a stream that is not one is null`() {
        val (c, _) = client(mapOf(proposalPath to proposalDoc(), "/console/stream/PLAIN" to """{"layer2":{}}"""))
        val proposal = assertNotNull(c.getOrderProposal("PROP1"))
        assertEquals("HASH", proposal.orderHash)
        assertEquals(false, proposal.isExpired)
        assertNull(c.getOrderProposal("PLAIN"))
    }

    @Test
    fun `a proposal past its window or whose order expired reads as expired, and a missing expiry fails closed`() {
        val (c, _) = client(
            mapOf(
                "/console/stream/PAST" to proposalDoc(expiresAt = "2020-01-01T00:00:00.000Z"),
                "/console/stream/ORDERPAST" to proposalDoc(orderExpire = 1000L),
                "/console/stream/NODATE" to proposalDoc().replace(""","expiresAt":"2099-01-01T00:00:00.000Z"""", ""),
            ),
        )
        assertTrue(c.getOrderProposal("PAST")!!.isExpired)
        assertTrue(c.getOrderProposal("ORDERPAST")!!.isExpired)
        assertTrue(c.getOrderProposal("NODATE")!!.isExpired)
    }

    @Test
    fun `approving refuses an unknown, settled, expired or own proposal before signing anything`() {
        val checks = mapOf(
            "/console/stream/GONE" to """{"layer2":{}}""" to VarnirErrorCode.NOT_FOUND,
            "/console/stream/DONE" to proposalDoc(extra = ""","approved":"U1","approvedBy":"K"""") to VarnirErrorCode.ALREADY_SETTLED,
            "/console/stream/VOIDED" to proposalDoc(extra = ""","voided":"U2","voidedBy":"K"""") to VarnirErrorCode.ALREADY_SETTLED,
            "/console/stream/LATE" to proposalDoc(expiresAt = "2020-01-01T00:00:00.000Z") to VarnirErrorCode.EXPIRED,
        )
        for ((pair, code) in checks) {
            val (path, doc) = pair
            val (c, t) = client(mapOf(path to doc, meta to authority(80, "treasury"), state to """{"restrictions":{}}"""))
            assertEquals(code, refusal { c.approveOrder(path.substringAfterLast('/')) }.code, path)
            assertTrue(t.seen.none { it.base == "ledger" })
        }

        // Raised by this very key: it cannot verify its own proposal.
        val (own, t) = client(mapOf(proposalPath to proposalDoc(proposedBy = ownHash), meta to authority(80, "treasury"), state to """{"restrictions":{}}"""))
        assertEquals(VarnirErrorCode.TREASURY_GATED, refusal { own.approveOrder("PROP1") }.code)
        assertTrue(t.seen.none { it.base == "ledger" })

        // A key below stake 80, an off-ledger one and an expired one cannot approve.
        for (authorityDoc in listOf(authority(10, "proposer"), authority(80, "offledger"))) {
            val (c, _) = client(mapOf(proposalPath to proposalDoc(), meta to authorityDoc, state to """{"restrictions":{}}"""))
            assertEquals(VarnirErrorCode.NOT_OWNER, refusal { c.approveOrder("PROP1") }.code, authorityDoc)
        }
    }

    @Test
    fun `a different treasury key approves, and only the proposal is sent`() {
        val (c, t) = client(
            mapOf(proposalPath to proposalDoc(), meta to authority(80, "treasury"), state to """{"restrictions":{}}"""),
            ledger = listOf("""{"${'$'}umid":"umid-1","${'$'}summary":{"commit":1}}"""),
        )
        assertEquals(ApprovedOrder("PROP1", "HASH", "umid-1"), c.approveOrder("PROP1"))
        val body = t.seen.single { it.base == "ledger" }.body!!
        assertTrue(body.contains(""""${'$'}o":{"proposal":{"${'$'}stream":"PROP1"}}"""), body)
        assertTrue(!body.contains("1500000"), "the terms are re-read by the contract, never sent")
    }

    @Test
    fun `voiding is open to the proposer or a treasury key, never to a read-only or off-ledger one`() {
        // The proposer, at a stake that could not approve.
        val (proposer, _) = client(
            mapOf(proposalPath to proposalDoc(proposedBy = ownHash), meta to authority(10, "proposer"), state to """{"restrictions":{}}"""),
            ledger = listOf("""{"${'$'}umid":"umid-1","${'$'}summary":{"commit":1}}"""),
        )
        assertEquals(VoidedOrderProposal("PROP1", "umid-1"), proposer.voidOrderProposal("PROP1"))

        // A stranger at stake 10 cannot.
        val (stranger, _) = client(mapOf(proposalPath to proposalDoc(), meta to authority(10, "proposer"), state to """{"restrictions":{}}"""))
        assertEquals(VarnirErrorCode.NOT_OWNER, refusal { stranger.voidOrderProposal("PROP1") }.code)

        // Even the proposer, if its key is off-ledger.
        val (offledger, _) = client(mapOf(proposalPath to proposalDoc(proposedBy = ownHash), meta to authority(80, "offledger"), state to """{"restrictions":{}}"""))
        assertEquals(VarnirErrorCode.NOT_OWNER, refusal { offledger.voidOrderProposal("PROP1") }.code)

        // An approved order is cancelled, not voided.
        val (approved, _) = client(mapOf(proposalPath to proposalDoc(extra = ""","approved":"U1"""")))
        assertEquals(VarnirErrorCode.ALREADY_SETTLED, refusal { approved.voidOrderProposal("PROP1") }.code)
    }

    @Test
    fun `pending approvals skip a proposal already approved or voided and read the identity's own summary`() {
        val stateDoc = """{"pendingOrderApprovals":{"PROP1":{"give":{"network":"TRX-NILE","token":"#native","amount":"1"}},"DONE":{},"GONE":{}}}"""
        val (c, _) = client(
            mapOf(
                state to stateDoc,
                proposalPath to proposalDoc(),
                "/console/stream/DONE" to proposalDoc(extra = ""","approved":"U1""""),
                "/console/stream/GONE" to """{"layer2":{}}""",
            ),
        )
        val pending = c.listPendingOrderApprovals()
        assertEquals(listOf("PROP1"), pending.map { it.id })
        // The identity's summary wins over the proposal's own legs; the want comes from the proposal.
        assertEquals("1", pending.single().give!!.get("amount").asString)
        assertEquals("1500000", pending.single().want!!.get("amount").asString)
        assertEquals(expire, pending.single().expire)
    }

    @Test
    fun `placeOrder posts an order that needs no approval`() {
        val (c, t) = client(
            mapOf(meta to authority(100, "owner"), state to """{"restrictions":{}}""", "/book/orders" to "[]"),
            posts = mapOf("/order" to """{"status":"ok"}"""),
        )
        val placed = c.placeOrder(leg, leg, expire)
        assertEquals(PlacedOrderStatus.POSTED, placed.status)
        assertNull(placed.proposal)
        assertTrue(t.seen.any { it.verb == "POST" && it.path == "/order" })
        assertTrue(t.seen.none { it.base == "ledger" })
    }

    @Test
    fun `placeOrder raises a proposal when this key's policy requires approval`() {
        val treasuryState = """{"hasTreasury":true,"requiresTreasury":"0","restrictions":{}}"""
        val (c, t) = client(
            mapOf(meta to authority(10, "proposer"), state to treasuryState, "/book/orders" to "[]"),
            ledger = listOf("""{"${'$'}umid":"umid-1","${'$'}summary":{"commit":1},"${'$'}responses":[{"proposal":"PROP9","expiresAt":"2099-01-01T00:00:00.000Z"}]}"""),
        )
        val placed = c.placeOrder(leg, leg, expire)
        assertEquals(PlacedOrderStatus.AWAITING_APPROVAL, placed.status)
        assertEquals("PROP9", placed.proposal)
        assertEquals("umid-1", placed.umid)
        assertEquals("2099-01-01T00:00:00.000Z", placed.expiresAt)
        // Nothing was posted to the book.
        assertTrue(t.seen.none { it.verb == "POST" && it.path == "/order" })
    }

    @Test
    fun `placeOrder raises the signed order once when the gateways answer APPROVAL_REQUIRED`() {
        val (c, t) = client(
            mapOf(meta to authority(100, "owner"), state to """{"restrictions":{}}""", "/book/orders" to "[]"),
            ledger = listOf("""{"${'$'}umid":"umid-2","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[{"id":"PROP7"}]}}"""),
            posts = mapOf("/order" to """{"status":"fail","code":"APPROVAL_REQUIRED","error":"needs approval"}"""),
        )
        val placed = c.placeOrder(leg, leg, expire)
        assertEquals(PlacedOrderStatus.AWAITING_APPROVAL, placed.status)
        // The proposal id falls back to the first stream the transaction created.
        assertEquals("PROP7", placed.proposal)
        assertEquals(1, t.seen.count { it.base == "ledger" })
    }

    /** The proposal names the same order; a refused one leaves the outcome unknown. */
    @Test
    fun `placeOrder raises the signed order when one gateway gates it and another is lost`() {
        val signatures = mutableListOf<String>()
        fun place(ledger: String): PlacedOrder {
            val transport = object : Transport() {
                override fun gatewayExchange(baseUrl: String, suffix: String, body: String?): Pair<Int, String> = when {
                    suffix != "/order" -> 200 to if (suffix.endsWith("/orders")) "[]" else "{}"
                    baseUrl == config.gateways.first() -> 200 to """{"status":"fail","code":"APPROVAL_REQUIRED","error":"needs approval"}"""
                    else -> throw java.io.IOException("simulated failure for $baseUrl")
                }

                override fun sendOnce(baseUrl: String, path: String, body: String): String {
                    assertTrue(body.contains("proposeOrder"), body)
                    signatures.add(body)
                    return ledger
                }
            }
            return VarnirClient(identity = identity, config = config, privateKey = privateKey, transport = transport)
                .placeOrder(leg, leg, expire)
        }
        val placed = place("""{"${'$'}umid":"u","${'$'}summary":{"commit":1},"${'$'}responses":[{"proposal":"PROP9"}]}""")
        assertEquals("PROP9", placed.proposal)
        assertTrue(signatures.single().contains(placed.signed.sig), signatures.single())
        val error = refusal { place("""{"${'$'}umid":"u","${'$'}summary":{"commit":0,"errors":["Order already filled or cancelled"]}}""") }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, error.code)
        assertTrue(error.message!!.contains("may be resting"), error.message)
    }

    @Test
    fun `a committed order proposal that names no proposal is OUTCOME_UNKNOWN and carries the umid`() {
        val (c, _) = client(
            mapOf("/book/orders" to "[]"),
            ledger = listOf("""{"${'$'}umid":"umid-3","${'$'}summary":{"commit":1}}"""),
        )
        val error = refusal { c.proposeOrder(leg, leg, expire) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, error.code)
        assertEquals("umid-3", error.committedUmid)
    }

    @Test
    fun `a gateway plan refusal on postOrder is PLAN_LIMIT with the refusal attached`() {
        val body = """{"status":"fail","code":"plan_limit","limit":"openOrders","planId":"free","count":3,"cap":3}"""
        val (c, _) = client(mapOf("/book/orders" to "[]"), posts = mapOf("/order" to body))
        val signed = c.createOrder(leg, leg, expire)
        val error = refusal { c.postOrder(signed) }
        assertEquals(VarnirErrorCode.PLAN_LIMIT, error.code)
        assertEquals("openOrders", error.planLimit?.limit)
        assertEquals(3L, error.planLimit?.cap)
    }

    @Test
    fun `releaseOrderHold names the owner, this identity by default`() {
        val (c, t) = client(emptyMap(), ledger = listOf("""{"${'$'}umid":"umid-4","${'$'}summary":{"commit":1}}""", """{"${'$'}umid":"umid-5","${'$'}summary":{"commit":1}}"""))
        assertEquals("umid-4", c.releaseOrderHold("H1"))
        assertEquals("umid-5", c.releaseOrderHold("H2", owner = "someone"))
        assertTrue(t.seen[0].body!!.contains(""""owner":{"${'$'}stream":"$identity","orderHash":"H1"}"""))
        assertTrue(t.seen[1].body!!.contains(""""owner":{"${'$'}stream":"someone","orderHash":"H2"}"""))
    }
}
