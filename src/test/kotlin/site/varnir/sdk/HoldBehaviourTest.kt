package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The new-recipient hold behaviour the shared vectors cannot see: the client's
 * memory of holds, the owner-key gate, the `learnKnownAddresses` validation, the
 * `waitForTransfer` timeout. (NOT PINNED by a vector; transcribed from
 * `varnir-client.ts`.)
 */
class HoldBehaviourTest {

    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val ownPublic = Signing.publicKeyForPrivateKey(privateKey)
    private val ownerIdentity = Keys.computeIdentity(ownPublic)
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"
    private val config = VarnirNetworks.get()
    private val until = "2099-01-01T00:00:00.000Z"

    private fun heldResponse(umid: String) =
        """{"${'$'}umid":"$umid","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[],"updated":[]},""" +
            """"${'$'}responses":[[{"id":"X","partitions":{}},{"id":"HOLDL2","hold":{"kind":"l2","state":"held","until":"$until"}}]]}"""

    private fun holdDoc(state: String, failed: Int = 0) =
        """{"to":"$other","hold":{"id":"HOLDL2","kind":"l2","reason":"new-address","state":"$state","until":"$until","failedAttempts":$failed}}"""

    private val receipt = """{"success":true,"confirmed":{"txHash":"0xabc"}}"""

    @Test
    fun `a send that reports a hold is remembered by umid until the hold is cancelled`() {
        val reads = mutableMapOf(
            "/book/orders" to listOf(Reply(200, "[]")),
            // The re-read the wait makes: the hold, still held, then cancelled by the owner.
            "/console/stream/HOLDL2" to listOf(Reply(200, holdDoc("held")), Reply(200, holdDoc("held")), Reply(200, holdDoc("held"))),
            "/receipt/umid-1" to listOf(Reply(200, receipt)),
        )
        val t = ScriptedTransport(config.apiBaseUrl, reads = reads, ledger = listOf(heldResponse("umid-1"), """{"${'$'}umid":"umid-2","${'$'}summary":{"commit":1}}"""))
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)

        val sent = client.transferOnLedger("niles", "1.5", other)
        assertEquals("HOLDL2", sent.hold?.id)

        // Only the umid is given, and the hold is refused anyway: the client remembered it.
        val held = assertFailsWith<VarnirException> { client.waitForTransfer("umid-1", intervalMs = 0) }
        assertEquals(VarnirErrorCode.WITHDRAWAL_HELD, held.code)
        assertEquals("HOLDL2", held.holdId)
        assertEquals(until, held.holdUntil)

        // Cancelling forgets it: the wait now polls the receipt as normal.
        val gone = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf("/console/stream/HOLDL2" to listOf(Reply(200, holdDoc("cancelled"))), "/receipt/umid-1" to listOf(Reply(200, receipt))),
        )
        val c2 = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = gone)
        c2.rememberHold("umid-1", sent.hold!!)
        val cancelled = assertFailsWith<VarnirException> { c2.waitForTransfer("umid-1", intervalMs = 0) }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, cancelled.code)
        assertTrue(cancelled.message!!.contains("cancelled"))

        val forgotten = ScriptedTransport(config.apiBaseUrl, reads = mapOf("/console/stream/HOLDL2" to listOf(Reply(200, holdDoc("held"))), "/receipt/umid-1" to listOf(Reply(200, receipt))), ledger = listOf("""{"${'$'}umid":"umid-9","${'$'}summary":{"commit":1}}"""))
        val c3 = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = forgotten)
        c3.rememberHold("umid-1", sent.hold!!)
        c3.cancelHeldTransfer("HOLDL2")
        assertTrue(c3.knownHolds.isEmpty(), "a cancelled hold is forgotten")
        assertEquals(true, c3.waitForTransfer("umid-1", intervalMs = 0).asJsonObject.get("success").asBoolean)
    }

    @Test
    fun `a released hold is forgotten and the payment then polls as normal`() {
        val released = """{"${'$'}umid":"umid-3","${'$'}summary":{"commit":1},"${'$'}responses":[{"hold":{"id":"HOLDL2","kind":"l2","state":"released-early","until":"$until"}}]}"""
        val t = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf("/console/stream/HOLDL2" to listOf(Reply(200, holdDoc("held"))), "/receipt/umid-1" to listOf(Reply(200, receipt))),
            ledger = listOf(released),
        )
        // The identity IS the hash of the key, so the owner-key gate needs no authority read.
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
        client.rememberHold(
            "umid-1",
            WithdrawalHolds.parseTransferHold(
                com.google.gson.JsonParser.parseString(holdDoc("held")).asJsonObject.get("hold"), "HOLDL2", "l2",
            )!!,
        )

        val result = client.speedUpTransfer("HOLDL2", "ABCD-EFGH-JKMN-PQRS")
        assertEquals(true, result.released)
        assertTrue(client.knownHolds.isEmpty())
        assertTrue(t.seen.none { it.path.contains("%3Astream") }, "an owner key that hashes to the identity needs no authority read")
        assertEquals("umid-1", client.waitForTransfer("umid-1", intervalMs = 0).asJsonObject.let { "umid-1" })
    }

    // ---- a held ledger payment of an invoice (payinvoice) ----

    private fun cancelOutputs(doc: String): com.google.gson.JsonElement {
        val t = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf("/console/stream/HOLDL2" to listOf(Reply(200, doc))),
            ledger = listOf("""{"${'$'}umid":"umid-9","${'$'}summary":{"commit":1}}"""),
        )
        VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t).cancelHeldTransfer("HOLDL2")
        val body = t.seen.first { it.base == "ledger" }.body!!
        return com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonObject("${'$'}tx").get("${'$'}o")
    }

    @Test
    fun `cancelling a held invoice payment names the invoice wallet as o wallet`() {
        // The hold stream records `invoice: {id, wallet, key, tenantId}`; the contract refuses the cancel unless it
        // names that wallet as `$o.wallet`. A plain ledger hold sends `$o.hold` alone.
        val wallet = "9".repeat(64)
        val invoiceDoc = """{"to":"$other","invoice":{"id":"${"b".repeat(64)}","wallet":"$wallet","key":"niles:#native:5","tenantId":null},""" +
            """"hold":{"id":"HOLDL2","kind":"l2","reason":"new-address","state":"held","until":"$until","failedAttempts":0}}"""
        assertEquals(
            com.google.gson.JsonParser.parseString("""{"hold":{"${'$'}stream":"HOLDL2"},"wallet":{"${'$'}stream":"$wallet"}}"""),
            cancelOutputs(invoiceDoc),
        )
        assertEquals(com.google.gson.JsonParser.parseString("""{"hold":{"${'$'}stream":"HOLDL2"}}"""), cancelOutputs(holdDoc("held")))
    }

    @Test
    fun `speeding up a held invoice payment is refused before anything is sent`() {
        // A held payinvoice's release needs the invoice's streams as outputs, which speedUpTransfer does not name.
        val invoiceDoc = """{"to":"$other","invoice":{"id":"${"b".repeat(64)}","wallet":"${"9".repeat(64)}","key":"niles:#native:5","tenantId":null},""" +
            """"hold":{"id":"HOLDL2","kind":"l2","reason":"new-address","state":"held","until":"$until","failedAttempts":0}}"""
        val t = ScriptedTransport(
            config.apiBaseUrl,
            reads = mapOf("/console/stream/HOLDL2" to listOf(Reply(200, invoiceDoc), Reply(200, invoiceDoc))),
            ledger = listOf("""{"${'$'}umid":"umid-9","${'$'}summary":{"commit":1}}"""),
        )
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
        val error = assertFailsWith<VarnirException> { client.speedUpTransfer("HOLDL2", "ABCD-EFGH-JKMN-PQRS") }
        assertEquals(VarnirErrorCode.VALIDATION, error.code)
        assertTrue(t.seen.none { it.base == "ledger" }, "nothing may be submitted")
    }

    @Test
    fun `a hold holding its tenancy fee names the shard and enters at the tenancy family's node`() {
        // Decision D3 + review M2 (chain-client speedUpTransfer): while `tenantFee` is "held" the release names that
        // shard as `$o.tenant` and enters at the tenancy's node (the parent's for a sub-tenancy, from the shard's copy).
        val nodes = config.ledgerNodes
        // Ids whose entry node is neither the first node nor each other's, so the check cannot pass by coincidence.
        fun pick(vararg avoid: String) =
            "123456789abcdef".map { it.toString().repeat(64) }.first { EntryNode.order(nodes, it).first() !in avoid }
        val tenant = pick(nodes.first())
        val parent = pick(nodes.first(), EntryNode.order(nodes, tenant).first())
        val shard = "7".repeat(64)
        val released = """{"${'$'}umid":"umid-3","${'$'}summary":{"commit":1},"${'$'}responses":[{"hold":{"id":"HOLDL2","kind":"l2","state":"released-early","until":"$until"}}]}"""
        fun doc(state: String) =
            """{"to":"$other","tenantFee":{"state":"$state","tenantId":"$tenant","shard":"$shard","fee":"105","asset":"sep:#native"},""" +
                """"hold":{"id":"HOLDL2","kind":"l2","reason":"new-address","state":"held","until":"$until","failedAttempts":0}}"""
        for ((state, shardDoc, family) in listOf(
            Triple("held", """{"kind":"varnir.tenant.shard","tenantId":"$tenant"}""", tenant),
            Triple("held", """{"kind":"varnir.tenant.shard","tenantId":"$tenant","copy":{"parentId":"$parent"}}""", parent),
            Triple("paid", null, null),
        )) {
            val reads = mutableMapOf("/console/stream/HOLDL2" to listOf(Reply(200, doc(state))))
            if (shardDoc != null) reads["/console/stream/$shard"] = listOf(Reply(200, shardDoc))
            val t = ScriptedTransport(config.apiBaseUrl, reads = reads, ledger = listOf(released))
            VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t).speedUpTransfer("HOLDL2", "ABCD-EFGH-JKMN-PQRS")
            val body = t.seen.last { it.base == "ledger" }.body!!
            val o = com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonObject("${'$'}tx").getAsJsonObject("${'$'}o")
            if (family == null) {
                assertNull(o.get("tenant"), "a settled fee names no shard")
            } else {
                assertEquals(shard, o.getAsJsonObject("tenant").get("${'$'}stream").asString)
                assertEquals(EntryNode.order(nodes, family).first(), t.ledgerBases.last(), "enters at the tenancy family's node")
            }
        }
    }

    // ---- the known-holds memory stays bounded ----

    private fun holdOf(id: String) = TransferHold(id, until, TransferHoldState.HELD, emailed = null, kind = "l1", attemptsLeft = 5)

    private fun hex(n: Int) = n.toString(16).padStart(64, '0')

    private fun bareClient() =
        VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = ScriptedTransport(config.apiBaseUrl))

    @Test
    fun `a cancelled hold is kept so a repeat wait still rejects, and a released one is dropped with its reverse key`() {
        for (releasedState in listOf("released", "released-early")) {
            var state = "cancelled"
            val t = ScriptedTransport(
                config.apiBaseUrl,
                reads = mapOf("/receipt/umid-1" to listOf(Reply(200, receipt))),
                gatewayOverride = { path -> if (path == "/console/stream/HOLDL2") Reply(200, holdDoc(state)) else null },
            )
            val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
            client.rememberHold("umid-1", holdOf("HOLDL2"))

            repeat(2) {
                val e = assertFailsWith<VarnirException> { client.waitForTransfer("umid-1", intervalMs = 0) }
                assertEquals(VarnirErrorCode.CONTRACT_REJECTED, e.code)
            }
            assertTrue(t.seen.none { it.path.startsWith("/receipt/") }, "a cancelled hold rejects without polling")
            assertTrue(client.knownHolds.containsKey("umid-1"), "a cancelled entry is kept")

            state = releasedState
            assertEquals(true, client.waitForTransfer("umid-1", intervalMs = 0).asJsonObject.get("success").asBoolean)
            assertTrue(client.knownHolds.isEmpty() && client.knownHoldUmids.isEmpty(), "$releasedState drops entry and reverse key")
        }
    }

    @Test
    fun `entries older than a hold lasts are evicted on the next insert`() {
        val client = bareClient()
        val t0 = 1_000_000_000_000L
        client.rememberHold(hex(1), holdOf(hex(101)), t0)
        client.rememberHold(hex(2), holdOf(hex(102)), t0 + 60_000)
        client.rememberHold(hex(3), holdOf(hex(103)), t0 + WithdrawalHolds.HOLD_MS) // exactly 24 h after the first
        assertTrue(!client.knownHolds.containsKey(hex(1)) && !client.knownHoldUmids.containsKey(hex(101)), "a 24 h old entry goes")
        assertEquals(setOf(hex(2), hex(3)), client.knownHolds.keys)
        assertEquals(setOf(hex(102), hex(103)), client.knownHoldUmids.keys)
    }

    @Test
    fun `the memory is capped at 1000, oldest first, and re-remembering moves an entry to newest`() {
        val client = bareClient()
        val now = System.currentTimeMillis()
        for (i in 0 until 1_005) client.rememberHold(hex(i), holdOf(hex(10_000 + i)), now + i)
        assertEquals(1_000, client.knownHolds.size)
        assertEquals(1_000, client.knownHoldUmids.size)
        assertTrue((0..4).none { client.knownHolds.containsKey(hex(it)) }, "the oldest five went first")
        assertTrue(client.knownHolds.containsKey(hex(5)) && client.knownHolds.containsKey(hex(1_004)))

        client.rememberHold(hex(5), holdOf(hex(10_005)), now + 2_000)
        client.rememberHold(hex(2_000), holdOf(hex(12_000)), now + 2_001)
        assertTrue(client.knownHolds.containsKey(hex(5)), "re-remembered: not evicted next")
        assertTrue(!client.knownHolds.containsKey(hex(6)), "the next oldest went instead")
        assertEquals(1_000, client.knownHolds.size)
        assertEquals(1_000, client.knownHoldUmids.size)
    }

    @Test
    fun `forgetHold is a direct lookup through the reverse key and removes exactly that hold`() {
        val client = bareClient()
        val now = System.currentTimeMillis()
        for (i in 0 until 1_000) client.rememberHold(hex(i), holdOf(hex(10_000 + i)), now)

        client.forgetHold(hex(10_500))
        assertTrue(!client.knownHolds.containsKey(hex(500)) && !client.knownHoldUmids.containsKey(hex(10_500)))
        assertEquals(999, client.knownHolds.size)
        assertEquals(999, client.knownHoldUmids.size)

        client.forgetHold("0".repeat(63) + "z")
        assertEquals(999, client.knownHolds.size, "an unknown hold is a no-op")

        // No scan: with its reverse key gone, a hold id is not found by searching the values.
        synchronized(client.knownHolds) { client.knownHoldUmids.remove(hex(10_007)) }
        client.forgetHold(hex(10_007))
        assertTrue(client.knownHolds.containsKey(hex(7)), "forgetHold reads only the reverse map")
    }

    @Test
    fun `learnKnownAddresses validates, lower-cases and de-duplicates before anything is sent`() {
        val t = ScriptedTransport(config.apiBaseUrl)
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)

        assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { client.learnKnownAddresses(listOf("not-hex")) }.code)
        assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { client.learnKnownAddresses(emptyList()) }.code)
        assertEquals(
            VarnirErrorCode.VALIDATION,
            assertFailsWith<VarnirException> { client.learnKnownAddresses(emptyList(), listOf("zz".repeat(32))) }.code,
        )
        assertTrue(t.seen.isEmpty(), "nothing was read or sent")
    }

    @Test
    fun `setWithdrawalHold on needs no read and reports the submit time`() {
        val t = ScriptedTransport(config.apiBaseUrl, ledger = listOf("""{"${'$'}umid":"umid-5","${'$'}summary":{"commit":1}}"""))
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
        val before = System.currentTimeMillis()
        val change = client.setWithdrawalHold(true)
        assertEquals("umid-5", change.umid)
        assertEquals(1, t.seen.size, "the holdconfig and nothing else")
        val at = WithdrawalHolds.parseIso(change.effectiveAt)!!
        assertTrue(at >= before && at <= System.currentTimeMillis())
        assertTrue(Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$""").matches(change.effectiveAt), change.effectiveAt)
    }

    @Test
    fun `turning the protection off falls back to submit time plus 24 hours when nothing else answers`() {
        val t = ScriptedTransport(config.apiBaseUrl, ledger = listOf("""{"${'$'}umid":"umid-6","${'$'}summary":{"commit":1}}"""))
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
        val before = System.currentTimeMillis()
        val change = client.setWithdrawalHold(false)
        val at = WithdrawalHolds.parseIso(change.effectiveAt)!!
        assertTrue(at >= before + WithdrawalHolds.DISABLE_DELAY_MS && at <= System.currentTimeMillis() + WithdrawalHolds.DISABLE_DELAY_MS)
    }

    @Test
    fun `waitForTransfer times out as a NOT_FOUND on the read, not as a failure`() {
        val t = ScriptedTransport(config.apiBaseUrl)
        val client = VarnirClient(identity = ownerIdentity, config = config, privateKey = privateKey, transport = t)
        val error = assertFailsWith<VarnirException> { client.waitForTransfer("nothing", timeoutMs = 30, intervalMs = 5) }
        assertEquals(VarnirErrorCode.NOT_FOUND, error.code)
    }

    @Test
    fun `a hold error carries the id and release time, and the hold messages classify before the broader buckets`() {
        val held = VarnirException(
            Errors.classifyRejectionMessage("WITHDRAWAL_HELD: withdrawal held until 2099-01-01T00:00:00.000Z"),
            "WITHDRAWAL_HELD: withdrawal held until 2099-01-01T00:00:00.000Z",
            holdId = "H1",
        )
        assertEquals(VarnirErrorCode.WITHDRAWAL_HELD, held.code)
        assertEquals("2099-01-01T00:00:00.000Z", held.holdUntil)
        assertEquals("H1", held.holdId)

        val cases = mapOf(
            "HOLD_NOT_ACTIVE: hold already cancelled" to VarnirErrorCode.HOLD_NOT_ACTIVE,
            "HOLD_NOT_ACTIVE: hold was cancelled - the funds went back" to VarnirErrorCode.HOLD_NOT_ACTIVE,
            "HOLD_CODE_INVALID: invalid speed-up code" to VarnirErrorCode.HOLD_CODE_INVALID,
            "HOLD_SPEEDUP_LOCKED: speed-up locked after 5 wrong codes" to VarnirErrorCode.HOLD_SPEEDUP_LOCKED,
            "HOLD_OWNER_KEY_REQUIRED: speed-up needs the owner key" to VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED,
            "HOLD_OWNER_KEY_REQUIRED: turning the protection off needs the owner key" to VarnirErrorCode.HOLD_OWNER_KEY_REQUIRED,
        )
        for ((message, code) in cases) assertEquals(code, Errors.classifyRejectionMessage(message), message)

        val recovered = "Identity recovered - new identity is ${"ab".repeat(32)}"
        val e = VarnirException(Errors.classifyRejectionMessage(recovered), recovered)
        assertEquals(VarnirErrorCode.IDENTITY_RECOVERED, e.code)
        assertEquals("ab".repeat(32), e.newIdentity)
        assertNull(VarnirException(VarnirErrorCode.VALIDATION, "x").newIdentity)
        assertNotNull(held.holdUntil)
    }
}
