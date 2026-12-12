package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [VarnirClient.send]'s payout speed: reported on an L1 withdrawal's result,
 * and - only when the caller chose one explicitly - recorded with Varnir's
 * API by a signed, best-effort `POST /api/withdrawals/speed` that can never
 * fail the send. Mirrors the reference's `send-speed.test.ts`.
 *
 * No network: [FakeTransport] answers everything. The signature check uses
 * [Signing.verifyPayload] over the same `"{routeTag}\n{timestamp}\n{body}"`
 * message the scanner's `requireIdentityOwner` verifies, and the identity
 * check is the same [Keys.computeIdentity] comparison it makes.
 */
class SendSpeedTest {

    private val ownKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val ownPublic = Signing.publicKeyForPrivateKey(ownKey)
    private val identity = Keys.computeIdentity(ownPublic)
    private val recipientIdentity = "f".repeat(64)
    private val externalAddress = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
    private val umid = "a".repeat(64)
    private val proposalStream = "b".repeat(64)
    private val routeTag = "POST /api/withdrawals/speed"

    /**
     * Every by-address lookup is a 404 (not a Varnir address, so L1); every
     * `$tx` POST commits with [umid], plus a new proposal stream when
     * [proposal]; the proposal stream reads as a treasury proposal.
     */
    private fun transport(proposal: Boolean = false, apiReplies: List<Int?> = listOf(200)): FakeTransport {
        val streams = if (proposal) """[{"id":"$proposalStream","name":"proposal"}]""" else "[]"
        val transport = FakeTransport { path, body ->
            when {
                body != null && body.contains("\$tx") ->
                    """{"${'$'}umid":"$umid","${'$'}summary":{"commit":1},"${'$'}streams":{"new":$streams,"updated":[]}}"""
                path.contains("/console/stream/$proposalStream") ->
                    """{"requiresTreasury":true,"umid":"$umid","request":{"network":"TRX-NILE","token":"#native",
                        "amount":"1000000","to":"$externalAddress"},"expiresAt":"2999-01-01T00:00:00Z"}"""
                else -> "{}"
            }
        }
        transport.checkedRespond = { _, _ -> 404 to """{"error":"not found"}""" }
        transport.apiReplies = apiReplies
        return transport
    }

    private fun client(transport: FakeTransport): VarnirClient =
        transport.client(identity = identity, privateKey = ownKey).also { it.withdrawalSpeedRetryDelayMs = 5 }

    private fun send(transport: FakeTransport, speed: PayoutSpeed?, to: String = externalAddress): SendResult =
        client(transport).send(chain = "niles", amount = "1", to = to, speed = speed)

    @Test
    fun `speeds are economy, standard, instant in that order, economy by default`() {
        assertEquals(listOf("economy", "standard", "instant"), PAYOUT_SPEEDS.map { it.wire })
        assertEquals(PayoutSpeed.entries.toList(), PAYOUT_SPEEDS)
        assertEquals(PayoutSpeed.ECONOMY, PayoutSpeed.DEFAULT)
        for (speed in PAYOUT_SPEEDS) assertEquals(speed, PayoutSpeed.fromWire(speed.wire))
    }

    @Test
    fun `an unknown speed is VALIDATION, before anything is sent`() {
        for (bad in listOf("fast", "ECONOMY", "", " economy", null)) {
            val transport = transport()
            val error = assertFailsWith<VarnirException>("speed '$bad'") {
                client(transport).send(chain = "niles", amount = "1", to = externalAddress, speed = PayoutSpeed.fromWire(bad))
            }
            assertEquals(VarnirErrorCode.VALIDATION, error.code)
            assertTrue(error.message!!.contains("speed"))
            assertTrue(transport.bodies.isEmpty() && transport.checkedCalls.isEmpty() && transport.apiCalls.isEmpty())
        }
    }

    @Test
    fun `omitted speed - economy on the result, no extra request, speedRecorded null`() {
        val transport = transport()
        val result = send(transport, null)
        assertEquals("l1", result.settledOn)
        assertEquals(umid, result.umid)
        assertEquals(PayoutSpeed.ECONOMY, result.speed)
        assertNull(result.speedRecorded)
        assertTrue(transport.apiCalls.isEmpty())
    }

    @Test
    fun `explicit speed - exactly one signed POST with body umid then speed`() {
        for (speed in PAYOUT_SPEEDS) {
            val transport = transport()
            val result = send(transport, speed)
            assertEquals(umid, result.umid)
            assertEquals(speed, result.speed)
            assertEquals(true, result.speedRecorded)
            assertEquals(1, transport.apiCalls.size)

            val call = transport.apiCalls.single()
            assertEquals(VarnirNetworks.get(VarnirNetworks.TESTNET).apiBaseUrl.trimEnd('/') + "/api/withdrawals/speed", call.url)
            assertEquals("""{"umid":"$umid","speed":"${speed.wire}"}""", call.body)
            assertEquals("application/json", call.headers["content-type"])
            assertEquals(java.time.Duration.ofSeconds(10), call.timeout)

            val publicKey = call.headers.getValue("X-Varnir-Api-Key")
            val timestamp = call.headers.getValue("X-Varnir-Timestamp")
            val signature = call.headers.getValue("X-Varnir-Signature")
            assertEquals(ownPublic, publicKey)
            assertEquals(identity, Keys.computeIdentity(publicKey), "signed with the identity's own onboarding key")
            assertTrue(timestamp.all { it.isDigit() } && Math.abs(System.currentTimeMillis() - timestamp.toLong()) < 60_000)
            assertTrue(Signing.verifyPayload("$routeTag\n$timestamp\n${call.body}", signature, publicKey))
            assertFalse(Signing.verifyPayload("POST /api/invoices\n$timestamp\n${call.body}", signature, publicKey))

            // Never part of the signed withdrawal.
            assertEquals(1, transport.bodies.size)
            assertFalse(transport.bodies.single().contains("speed"))
        }
    }

    @Test
    fun `the tx is identical with and without a speed`() {
        val fixed = 1_900_000_000_000L
        val a = transport().also { client(it).send(chain = "niles", amount = "1", to = externalAddress, fixedExpireAt = fixed) }
        val b = transport().also {
            client(it).send(chain = "niles", amount = "1", to = externalAddress, fixedExpireAt = fixed, speed = PayoutSpeed.INSTANT)
        }
        assertEquals(a.bodies.single(), b.bodies.single())
    }

    @Test
    fun `503 then 200 - retried once with the same body, recorded`() {
        val transport = transport(apiReplies = listOf(503, 200))
        val result = send(transport, PayoutSpeed.INSTANT)
        assertEquals(2, transport.apiCalls.size)
        assertEquals(true, result.speedRecorded)
        assertEquals(transport.apiCalls[0].body, transport.apiCalls[1].body)
    }

    @Test
    fun `503 twice - one retry only, then false`() {
        val transport = transport(apiReplies = listOf(503))
        val result = send(transport, PayoutSpeed.INSTANT)
        assertEquals(2, transport.apiCalls.size)
        assertEquals(false, result.speedRecorded)
        assertEquals(PayoutSpeed.INSTANT, result.speed)
        assertEquals(umid, result.umid)
    }

    @Test
    fun `429, 401 and 400 are given up at once`() {
        for (status in listOf(429, 401, 400, 500)) {
            val transport = transport(apiReplies = listOf(status))
            val result = send(transport, PayoutSpeed.STANDARD)
            assertEquals(1, transport.apiCalls.size, "status $status")
            assertEquals(false, result.speedRecorded)
            assertEquals(umid, result.umid)
        }
    }

    @Test
    fun `a network error never fails the send`() {
        val down = transport(apiReplies = listOf(null))
        val result = send(down, PayoutSpeed.STANDARD)
        assertEquals("l1", result.settledOn)
        assertEquals(false, result.speedRecorded)
        assertEquals(2, down.apiCalls.size)

        val recovers = transport(apiReplies = listOf(null, 200))
        assertEquals(true, send(recovers, PayoutSpeed.STANDARD).speedRecorded)
    }

    @Test
    fun `held for co-sign - no speed, no request`() {
        val transport = transport(proposal = true)
        val result = send(transport, PayoutSpeed.INSTANT)
        assertNotNull(result.proposal)
        assertEquals(proposalStream, result.proposal!!.id)
        assertNull(result.speed)
        assertNull(result.speedRecorded)
        assertTrue(transport.apiCalls.isEmpty())
    }

    @Test
    fun `a ledger settlement ignores speed entirely`() {
        val transport = transport()
        val result = send(transport, PayoutSpeed.INSTANT, to = recipientIdentity)
        assertEquals("ledger", result.settledOn)
        assertNull(result.speed)
        assertNull(result.speedRecorded)
        assertTrue(transport.apiCalls.isEmpty())
    }

    @Test
    fun `an attached api key does not replace the onboarding key for the record`() {
        val transport = transport()
        val client = client(transport)
        client.useApiKey(Signing.generateKey(Keys.SECP256K1))
        val result = client.send(chain = "niles", amount = "1", to = externalAddress, speed = PayoutSpeed.ECONOMY)
        assertEquals(ownPublic, transport.apiCalls.single().headers["X-Varnir-Api-Key"])
        assertEquals(true, result.speedRecorded)
    }
}
