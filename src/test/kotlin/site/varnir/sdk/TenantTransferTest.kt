package site.varnir.sdk

import com.google.gson.JsonArray
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `transferOnLedger(tenant = ...)` end to end against a scripted transport,
 * and the node-read request against a real local HTTP server. Ported from the
 * client paths of `chain-client/test/tenant-tag.test.ts`.
 */
class TenantTransferTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val recipient = "f".repeat(64)
    private val tenantId = "a".repeat(64)
    private val parentId = "b".repeat(64)
    private val now = System.currentTimeMillis()

    private fun obj(json: String): GsonObject = JsonParser.parseString(json).asJsonObject

    private fun master(signing: String = """{"mode":"membership","leaseMs":2592000000}""", extra: String = ""): GsonObject = obj(
        """{"_id":"$tenantId","_rev":"5-0","kind":"varnir.tenant","tenantId":"$tenantId","suspended":false,
            "signing":$signing,"feeConfig":{"version":2,"shards":4,"rates":{"transfer":{"bps":100,"flat":"5"}}}$extra}"""
    )

    private fun member(of: GsonObject): GsonObject = obj(
        """{"_id":"$identity","_rev":"9-0","tm":{"h":"${TenantTag.tenantMemberHash(of, identity)}","issued":${now - 1000},"expires":${now + 86_400_000}}}"""
    )

    private val committed = """{"${'$'}umid":"u1","${'$'}summary":{"total":4,"vote":4,"commit":1},"${'$'}streams":{"new":[],"updated":[]}}"""

    /**
     * Every ledger node serves [streams] (id -> state document) on /a/stream,
     * in the shape the real nodes use: the state plus its `:stream` meta.
     */
    private fun transport(
        streams: Map<String, GsonObject>,
        perNode: ((node: String, id: String, doc: GsonObject) -> GsonObject?)? = null,
        gateway: (String) -> String = { "{}" },
    ): FakeTransport {
        val t = FakeTransport { path, _ -> if (path == "/") committed else gateway(path) }
        t.streamHandler = { node, body ->
            val wanted = obj(body).getAsJsonArray("\$streams").map { it.asString }
            val out = JsonArray()
            for (id in wanted) {
                val bare = id.removeSuffix(":stream")
                val doc = streams[bare] ?: continue
                val served = perNode?.invoke(node, bare, doc) ?: doc
                if (id.endsWith(":stream")) {
                    out.add(obj("""{"_id":"$id","_rev":"1-m","name":"x","authorities":[],"txs":[],"umid":"umid-$bare"}"""))
                } else {
                    out.add(served)
                }
            }
            200 to out.toString()
        }
        return t
    }

    private fun client(t: FakeTransport, quorum: Int = 2, fallback: Boolean = false) =
        VarnirClient(identity = identity, privateKey = testKey, transport = t, nodeReadQuorum = quorum, nodeReadGatewayFallback = fallback)

    /**
     * Gateway requests other than the advisory reserved guard's order-book read.
     * That read is the reference's and happens on the tagged path too
     * (`assertWithinAvailable` runs for every `transferOnLedger`); what these
     * tests pin is that the TENANT reads never touch a gateway.
     */
    private fun gatewayHits(t: FakeTransport): List<String> {
        val gateways = VarnirNetworks.get().gateways
        return t.requests.filter { r -> gateways.any { r.startsWith(it) } && !r.endsWith("/book/orders") && !r.endsWith("/orders") } +
            t.checkedCalls.map { it.first }
    }

    /** Requests to the ledger nodes only (what was submitted, and where). */
    private fun nodeRequests(t: FakeTransport): List<String> {
        val nodes = VarnirNetworks.get().ledgerNodes
        return t.requests.filter { r -> nodes.any { r.startsWith(it) } }
    }

    @Test
    fun `a member's tagged transfer is built and sent to the family's entry node with no gateway`() {
        val m = master()
        val t = transport(mapOf(tenantId to m, identity to member(m)))
        val result = client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId))

        assertEquals("u1", result.umid)
        val info = assertNotNull(result.tenant)
        assertEquals(TenantTag.shardStreamId(tenantId, TenantTag.shardIndex(identity, 4)), info.shardId)
        // 1 TRX = 1_000_000 sun; fee = 1% + 5
        assertEquals("10005", info.quote.fee)
        assertEquals("1000000", java.math.BigInteger(info.quote.total).subtract(java.math.BigInteger(info.quote.fee)).toString())

        // Entered at the tenant family's node, once.
        val config = VarnirNetworks.get()
        assertEquals(listOf(EntryNode.order(config.ledgerNodes, tenantId)[0] + "/"), nodeRequests(t))
        assertEquals(emptyList(), gatewayHits(t), "no gateway on the happy path")

        // Four nodes were asked, each once, for the master + this identity and nothing else.
        assertEquals(4, t.streamCalls.size)
        assertEquals(
            """{"${'$'}streams":["$tenantId","$tenantId:stream","$identity","$identity:stream"]}""",
            t.streamCalls[0].second,
        )

        // What was signed and sent carries the tag and a signature.
        val sent = obj(t.bodies.single())
        val tx = sent.getAsJsonObject("\$tx")
        assertEquals(tenantId, tx.getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("tenant").get("id").asString)
        assertEquals(info.shardId, tx.getAsJsonObject("\$o").getAsJsonObject("tenant").get("\$stream").asString)
        assertTrue(sent.getAsJsonObject("\$sigs").has(identity))
    }

    private fun memberWithM(of: GsonObject): GsonObject = member(of).also { it.getAsJsonObject("tm").addProperty("m", tenantId) }

    @Test
    fun `no tenant - a member with no cap sends the tag-free form`() {
        val m = master()
        val t = transport(mapOf(tenantId to m, identity to memberWithM(m)))
        client(t).transferOnLedger("niles", "1", recipient)
        val tx = obj(t.bodies.single()).getAsJsonObject("\$tx")
        // No cap: no id and no bound filled in (the ledger refuses a fee above 3% of the amount), no $r.tenant.
        assertEquals("""{"version":2}""", tx.getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("tenant").toString())
        assertTrue(tx.getAsJsonObject("\$o").has("tenant"))
        assertTrue(!tx.has("\$r"))
    }

    @Test
    fun `no tenant - a cap goes through as maxFee and below the quote is refused`() {
        val m = master()
        val t = transport(mapOf(tenantId to m, identity to memberWithM(m)))
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, maxTenantFee = "10004") }
        assertEquals(VarnirErrorCode.VALIDATION, e.code)
        assertTrue(t.bodies.isEmpty())
        client(t).transferOnLedger("niles", "1", recipient, maxTenantFee = "20000")
        val tx = obj(t.bodies.single()).getAsJsonObject("\$tx")
        assertEquals("""{"id":"$tenantId","version":2,"maxFee":"20000"}""", tx.getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("tenant").toString())
        assertEquals("""{"tenant":"$tenantId"}""", tx.getAsJsonObject("\$r").toString())
    }

    @Test
    fun `no tenant - no m, stopped or revoked sends untagged`() {
        for ((m, mem) in listOf(
            master() to member(master()),
            master(extra = ""","suspended":true""".replace(",\"suspended\":true", "")).also { it.addProperty("suspended", true) } to memberWithM(master()),
            master().also { it.addProperty("revokedBefore", now) } to memberWithM(master()),
        )) {
            val t = transport(mapOf(tenantId to m, identity to mem))
            client(t).transferOnLedger("niles", "1", recipient)
            val tx = obj(t.bodies.single()).getAsJsonObject("\$tx")
            assertTrue(!tx.getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"))
            assertTrue(!tx.getAsJsonObject("\$o").has("tenant"))
        }
    }

    private fun reject(message: String) =
        """{"${'$'}umid":"ux","${'$'}summary":{"total":4,"vote":0,"commit":0,"errors":["$message"]}}"""

    /** A transport whose transaction POSTs are answered by [submit] (call number from 1); reads as [transport]. */
    private fun scripted(streams: Map<String, GsonObject>, submit: (Int) -> String): FakeTransport {
        var calls = 0
        val t = FakeTransport { path, _ -> if (path == "/") submit(++calls) else "{}" }
        t.streamHandler = transport(streams).streamHandler
        return t
    }

    @Test
    fun `no tenant - a switch-off refusal is sent once more untagged, then remembered for the same tm`() {
        val m = master()
        val off = "Tenants - a shard named without a tenant id needs tag-free fees (tenantFeeFromIdentity), which are not on"
        val t = scripted(mapOf(tenantId to m, identity to memberWithM(m))) { call -> if (call == 1) reject(off) else committed }
        val c = client(t)
        c.transferOnLedger("niles", "1", recipient)
        assertEquals(2, t.bodies.size)
        assertTrue(obj(t.bodies[0]).getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"))
        assertTrue(!obj(t.bodies[1]).getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"))
        val readsBefore = t.streamCalls.size
        c.transferOnLedger("niles", "1", recipient)
        assertEquals(3, t.bodies.size, "remembered: straight to untagged")
        assertTrue(t.streamCalls.drop(readsBefore).all { !it.second.contains(tenantId) }, "no tenancy read")
    }

    @Test
    fun `no tenant - the switch turned on during the memory is sent tagged in the same call`() {
        val m = master()
        val off = "Tenants - a shard named without a tenant id needs tag-free fees (tenantFeeFromIdentity), which are not on"
        val on = "Tenants - this identity belongs to a tenancy: name its shard (\$o.tenant)"
        var switchOn = false
        fun tagged(body: String) = obj(body).getAsJsonObject("\$tx").getAsJsonObject("\$o").has("tenant")
        val t = scripted(mapOf(tenantId to m, identity to memberWithM(m))) { _ ->
            val body = t0.bodies.last()
            when {
                !switchOn -> if (tagged(body)) reject(off) else committed
                tagged(body) -> committed
                else -> reject(on)
            }
        }
        t0 = t
        val c = client(t)
        c.transferOnLedger("niles", "1", recipient)
        assertEquals(2, t.bodies.size, "the switch is off: tagged, untagged; remembered")
        switchOn = true
        val result = c.transferOnLedger("niles", "1", recipient)
        assertEquals(4, t.bodies.size, "the untagged send refused, then tagged in the same call")
        assertTrue(!tagged(t.bodies[2]))
        assertTrue(tagged(t.bodies[3]), "the in-call retry is tagged")
        assertNotNull(result.tenant)
        c.transferOnLedger("niles", "1", recipient)
        assertTrue(tagged(t.bodies[4]), "the memory is cleared: the next send is tagged")
    }

    private lateinit var t0: FakeTransport

    private val shardRefusal = "Tenants - this identity belongs to a tenancy: name its shard (\$o.tenant)"

    private fun isTagged(body: String) = obj(body).getAsJsonObject("\$tx").getAsJsonObject("\$o").has("tenant")

    /**
     * A member client whose switch-off refusal is remembered (tagged refused with the switch off, untagged
     * accepted); after that every transaction POST is answered by [then] (n counts from 1).
     */
    private fun remembering(streams: MutableMap<String, GsonObject>, then: (n: Int, body: String) -> String): Pair<VarnirClient, FakeTransport> {
        val off = "Tenants - a shard named without a tenant id needs tag-free fees (tenantFeeFromIdentity), which are not on"
        var after = -1
        lateinit var t: FakeTransport
        t = scripted(streams) { call ->
            val body = t.bodies.last()
            if (after < 0) { if (isTagged(body)) reject(off) else committed } else then(call - after, body)
        }
        val c = client(t)
        c.transferOnLedger("niles", "1", recipient)
        assertEquals(2, t.bodies.size, "the switch is off: tagged, untagged; remembered")
        after = 2
        t.bodies.clear()
        return Pair(c, t)
    }

    @Test
    fun `no tenant - a cap skips the switch-off memory`() {
        val m = master()
        val (c, t) = remembering(mutableMapOf(tenantId to m, identity to memberWithM(m))) { _, _ -> committed }
        c.transferOnLedger("niles", "1", recipient, maxTenantFee = "20000")
        assertEquals(1, t.bodies.size)
        assertTrue(isTagged(t.bodies[0]), "the capped send is tagged")
        assertEquals(tenantId, obj(t.bodies[0]).getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("tenant").get("id").asString)
    }

    @Test
    fun `no tenant - the double-send guard under the memory`() {
        val m = master()
        val (c, t) = remembering(mutableMapOf(tenantId to m, identity to memberWithM(m))) { n, _ ->
            if (n == 1) throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "connection reset (simulated)")
            reject(shardRefusal)
        }
        val e = assertFailsWith<LedgerRejectionException> { c.transferOnLedger("niles", "1", recipient) }
        assertTrue(e.afterTransportFailure)
        assertTrue((e.message ?: "").contains("name its shard"))
        assertEquals(1, t.bodies.toSet().size, "one untagged transaction (to the host that dropped it, then the next), no second send")
        assertTrue(t.bodies.none { isTagged(it) }, "no tagged send")
        assertEquals(null, c.tagFreeOff, "the memory is cleared")
    }

    @Test
    fun `no tenant - the fresh read after a stale memory finding no tenancy throws the refusal`() {
        val m = master()
        val streams = mutableMapOf(tenantId to m, identity to memberWithM(m))
        val (c, t) = remembering(streams) { _, _ ->
            streams[identity] = member(m) // the member left meanwhile: no tm.m
            reject(shardRefusal)
        }
        val e = assertFailsWith<LedgerRejectionException> { c.transferOnLedger("niles", "1", recipient) }
        assertTrue((e.message ?: "").contains("name its shard"))
        assertEquals(1, t.bodies.size, "no second send")
    }

    @Test
    fun `no tenant - a switch-off refusal after a transport failure is never retried untagged`() {
        val m = master()
        val t = scripted(mapOf(tenantId to m, identity to memberWithM(m))) { call ->
            if (call == 1) throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "connection reset (simulated)")
            reject("Tenants - a key with a spending policy cannot send a tenant-tagged transfer")
        }
        val e = assertFailsWith<LedgerRejectionException> { client(t).transferOnLedger("niles", "1", recipient, maxTenantFee = "20000") }
        assertTrue(e.afterTransportFailure)
        assertTrue(t.bodies.all { obj(it).getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant") }, "no untagged retry")
    }

    @Test
    fun `one node serving different state is outvoted`() {
        val m = master()
        val liar = master()
        liar.getAsJsonObject("feeConfig").addProperty("version", 99)
        val t = transport(mapOf(tenantId to m, identity to member(m)), perNode = { node, id, doc ->
            if (id == tenantId && node.contains("node1-")) liar else doc
        })
        val result = client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId))
        val tag = obj(t.bodies.single()).getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("tenant")
        assertEquals(2, tag.get("version").asInt, "the liar's version 99 did not win")
        assertNotNull(result.tenant)
    }

    @Test
    fun `an unreadable master is TENANT_READ_FAILED and nothing is sent or asked of a gateway`() {
        val t = transport(mapOf(identity to member(master())))
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertEquals(VarnirErrorCode.TENANT_READ_FAILED, e.code)
        assertTrue(e.message!!.startsWith("Could not read the tenant master $tenantId from the ledger nodes"))
        assertEquals(emptyList(), t.requests, "nothing sent, nothing read from a gateway")
        assertEquals(emptyList(), t.checkedCalls)
    }

    @Test
    fun `nodes that disagree are TENANT_READ_FAILED, never 'not a member'`() {
        val m = master()
        val nodes = VarnirNetworks.get().ledgerNodes
        val t = transport(mapOf(tenantId to m, identity to member(m)), perNode = { node, id, doc ->
            if (id == tenantId) master(extra = "").also { it.addProperty("n", nodes.indexOf(node)) } else doc
        })
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertEquals(VarnirErrorCode.TENANT_READ_FAILED, e.code)
        assertTrue(e.message!!.contains("2 of 4 ledger nodes must return the same state"))
    }

    @Test
    fun `the gateway fallback is used only when asked for`() {
        val m = master()
        val docs = mapOf(tenantId to m, identity to member(m))
        // The nodes know nothing; the gateways hold the streams.
        val gateway: (String) -> String = { path -> docs[path.removePrefix("/console/stream/")]?.toString() ?: "{}" }
        val t = transport(emptyMap(), gateway = gateway)

        assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertEquals(emptyList(), gatewayHits(t))

        val t2 = transport(emptyMap(), gateway = gateway)
        // "Not found on a quorum" is an agreed answer, so the fallback is for FAILED reads: make the nodes unreachable.
        t2.streamHandler = null
        val result = client(t2, fallback = true).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId))
        assertNotNull(result.tenant)
        assertTrue(gatewayHits(t2).isNotEmpty(), "the fallback read the gateways")
    }

    @Test
    fun `a live tenant needs its gateway`() {
        val m = master(signing = """{"mode":"live"}""")
        val t = transport(mapOf(tenantId to m, identity to member(m)))
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertEquals(VarnirErrorCode.TENANT_NEEDS_GATEWAY, e.code)
        assertEquals(emptyList(), t.requests)
    }

    @Test
    fun `a non-member is refused client-side`() {
        val m = master()
        val t = transport(mapOf(tenantId to m, identity to obj("""{"_id":"$identity","_rev":"9-0"}""")))
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertEquals(VarnirErrorCode.TENANT_NOT_MEMBER, e.code)
        assertEquals(emptyList(), t.requests)
    }

    @Test
    fun `no membership lease - a record past expires is still a member and the tagged transfer is sent`() {
        val m = master()
        for (expires in listOf(now + 60_000, now - 86_400_000)) {
            val short = obj(
                """{"_id":"$identity","_rev":"9-0","tm":{"h":"${TenantTag.tenantMemberHash(m, identity)}","issued":${now - 1000},"expires":$expires}}"""
            )
            val t = transport(mapOf(tenantId to m, identity to short))
            client(t).transferOnLedger("niles", "1", recipient, fixedExpireAt = now + 120_000, tenant = TenantRef(tenantId))
        }
    }

    @Test
    fun `a bad tenant id is VALIDATION before any read`() {
        val t = transport(emptyMap())
        val e = assertFailsWith<VarnirException> { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef("nope")) }
        assertEquals(VarnirErrorCode.VALIDATION, e.code)
        assertEquals(emptyList(), t.streamCalls)
    }

    @Test
    fun `a sub-tenant reads its parent too and enters at the parent's node`() {
        val parent = obj(
            """{"_id":"$parentId","_rev":"3-0","kind":"varnir.tenant","tenantId":"$parentId","suspended":false,
                "signing":{"mode":"membership"},"feeConfig":{"version":4,"shards":2,"rates":{"transfer":{"bps":50,"flat":"1"}}}}"""
        )
        val sub = master(extra = ""","parentId":"$parentId"""")
        val t = transport(mapOf(tenantId to sub, parentId to parent, identity to member(sub)))
        val result = client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId))
        assertNotNull(result.tenant?.quote?.base)
        val config = VarnirNetworks.get()
        assertEquals(listOf(EntryNode.order(config.ledgerNodes, parentId)[0] + "/"), nodeRequests(t))
        // Second read round: the parent alone.
        assertEquals(8, t.streamCalls.size)
        assertTrue(t.streamCalls.last().second.contains(parentId))
    }

    @Test
    fun `the quorum below one is refused when the client is built`() {
        for (q in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { client(transport(emptyMap()), quorum = q) }
        }
    }

    @Test
    fun `a volatile or suffixed id is refused before anything is sent`() {
        val t = transport(emptyMap())
        val nodes = listOf("http://node0.test")
        for (bad in listOf("$tenantId:volatile", "$tenantId:stream", "")) {
            assertFailsWith<IllegalArgumentException>(bad) { NodeRead.readStreams(t, nodes, listOf(bad)) }
        }
        assertEquals(emptyList(), t.streamCalls)
    }

    // -- the real HTTP request ---------------------------------------------------------------------------

    private class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun withServer(delayMs: Long = 0, reply: String = "[]", run: (url: String, seen: CopyOnWriteArrayList<Seen>) -> Unit) {
        val seen = CopyOnWriteArrayList<Seen>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            seen.add(Seen(ex.requestMethod, ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body))
            if (delayMs > 0) Thread.sleep(delayMs)
            val bytes = reply.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            run("http://127.0.0.1:${server.address.port}", seen)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `the real node read POSTs JSON to a-stream with a User-Agent of its own`() {
        val doc = """{"_id":"$tenantId","_rev":"1-a","k":1}"""
        val meta = """{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}"""
        withServer(reply = "[$doc,$meta]") { url, seen ->
            // Four "nodes" on one server: all four agree.
            val results = NodeRead.readStreams(Transport(), listOf(url, "$url/", url, url), listOf(tenantId), quorum = 2)
            assertTrue(results.getValue(tenantId) is NodeReadResult.Ok)
            assertEquals(4, seen.size)
            for (s in seen) {
                assertEquals("POST", s.method)
                assertEquals("/a/stream", s.path)
                assertEquals("application/json", s.headers["content-type"])
                assertEquals("application/json", s.headers["accept"])
                // Cloudflare answers 403 error 1010 to some default agents; the SDK names itself.
                assertTrue(s.headers["user-agent"]!!.startsWith("varnir-sdk-jvm/"), s.headers["user-agent"])
                assertEquals("""{"${'$'}streams":["$tenantId","$tenantId:stream"]}""", s.body)
            }
        }
    }

    @Test
    fun `a node that does not answer in time gives no answer`() {
        withServer(delayMs = 1500) { url, _ ->
            val results = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId), timeoutMs = 150)
            val failed = results.getValue(tenantId) as NodeReadResult.Failed
            assertTrue(failed.reason.contains("timed out after 150 ms"), failed.reason)
        }
    }

    // -- hostile or stalling nodes, and the review fixes ---------------------------------------------------

    private val goodReply get() =
        """[{"_id":"$tenantId","_rev":"1-a","k":1},{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}]"""

    /** Headers and a first byte arrive at once, then the body stalls. */
    private fun withStallingBodyServer(run: (url: String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write("[".toByteArray())
            ex.responseBody.flush()
            try { Thread.sleep(3000) } catch (_: InterruptedException) {}
            runCatching { ex.responseBody.close() }
        }
        server.start()
        try { run("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    @Test
    fun `a node that sends headers then stalls the body is cut off at the timeout`() {
        withStallingBodyServer { url ->
            val started = System.nanoTime()
            val results = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId), timeoutMs = 200)
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(results.getValue(tenantId) is NodeReadResult.Failed)
            assertTrue(tookMs < 1200, "read took $tookMs ms against a 200 ms timeout")
        }
    }

    @Test
    fun `a huge exponent is no answer and does not throw`() {
        val hostile = """[{"_id":"$tenantId","_rev":"1-a","k":1e99999999},{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}]"""
        withServer(reply = hostile) { url, _ ->
            val r = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId))
            assertTrue(r.getValue(tenantId) is NodeReadResult.Failed)
        }
        // Two honest nodes still win over one hostile one.
        val t = FakeTransport { _, _ -> "{}" }
        t.streamHandler = { node, _ -> 200 to (if (node.contains("0")) hostile else goodReply) }
        val r = NodeRead.readStreams(t, listOf("http://n0", "http://n1", "http://n2"), listOf(tenantId))
        assertTrue(r.getValue(tenantId) is NodeReadResult.Ok)
    }

    @Test
    fun `a document nested far past the depth limit is no answer and does not overflow the stack`() {
        val depth = 200_000
        val deep = "[".repeat(depth) + "]".repeat(depth)
        val hostile = """[{"_id":"$tenantId","_rev":"1-a","k":$deep},{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}]"""
        withServer(reply = hostile) { url, _ ->
            val r = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId))
            assertTrue(r.getValue(tenantId) is NodeReadResult.Failed)
        }
        // canonicalJson itself refuses beyond 512 levels instead of recursing without bound.
        val nested = JsonParser.parseString("[".repeat(600) + "]".repeat(600))
        assertFailsWith<IllegalArgumentException> { NodeRead.canonicalJson(nested) }
    }

    @Test
    fun `the entry label is lowercased like the TS tenantEntryLabel`() {
        val nodes = VarnirNetworks.get().ledgerNodes
        val upper = "ABCDEF" + "0123456789".repeat(5) + "AB"
        val a = FakeTransport { _, _ -> committed }
        a.sendToStreamNode(nodes, "{}", upper)
        val b = FakeTransport { _, _ -> committed }
        b.sendToStreamNode(nodes, "{}", upper.lowercase())
        assertEquals(b.requests, a.requests)
        assertEquals(EntryNode.order(nodes, upper.lowercase())[0] + "/", a.requests.first())
    }

    @Test
    fun `the gateway fallback URL-encodes the parent id`() {
        val weird = "p/q r"
        val sub = master(extra = ""","parentId":"$weird"""")
        val t = transport(emptyMap(), gateway = { path ->
            when (path.removePrefix("/console/stream/")) {
                tenantId -> sub.toString()
                identity -> member(sub).toString()
                else -> "{}"
            }
        })
        t.streamHandler = null
        runCatching { client(t, fallback = true).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        assertTrue(t.requests.any { it.endsWith("/console/stream/p%2Fq%20r") }, t.requests.toString())
    }

    @Test
    fun `expire is stamped after the node reads, not before`() {
        val m = master()
        val t = transport(mapOf(tenantId to m, identity to member(m)), perNode = { _, _, doc -> Thread.sleep(400); doc })
        val before = System.currentTimeMillis()
        client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId))
        val expire = obj(t.bodies.single()).getAsJsonObject("\$tx").get("\$expire").asLong
        assertTrue(expire >= before + 350 + Transactions.LEDGER_TX_TTL_MS, "expire ${expire - before} ms ahead")
    }

    @Test
    fun `a parent feeConfig that is truthy but not an object is 'no usable fee config', a falsy one is not found`() {
        fun run(feeConfig: String): VarnirException {
            val parent = obj(
                """{"_id":"$parentId","_rev":"3-0","kind":"varnir.tenant","tenantId":"$parentId","suspended":false,
                    "signing":{"mode":"membership"},"feeConfig":$feeConfig}"""
            )
            val sub = master(extra = ""","parentId":"$parentId"""")
            val t = transport(mapOf(tenantId to sub, parentId to parent, identity to member(sub)))
            return assertFailsWith { client(t).transferOnLedger("niles", "1", recipient, tenant = TenantRef(tenantId)) }
        }
        for (truthy in listOf("\"x\"", "5", "true", "[]")) {
            val e = run(truthy)
            assertEquals(VarnirErrorCode.VALIDATION, e.code, truthy)
            assertTrue(e.message!!.contains("The parent has no usable fee config"), truthy)
        }
        for (falsy in listOf("0", "\"\"", "false", "null")) {
            assertEquals(VarnirErrorCode.NOT_FOUND, run(falsy).code, falsy)
        }
    }
}
