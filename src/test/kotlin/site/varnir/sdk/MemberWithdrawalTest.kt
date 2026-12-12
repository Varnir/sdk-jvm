package site.varnir.sdk

import com.google.gson.JsonArray
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W2, the member-paid L1 withdrawal, and `quoteTenantFee`. Ported from the W2
 * block of chain-client `test/tenant-tag.test.ts` (and the Python port's
 * `tests/test_member_withdrawal.py`).
 *
 * The expected values are computed here, independently of the SDK: shard id =
 * sha256(tenantId + "tenant.shard." + index), index = the priority map's entry
 * else the first 8 hex of sha256(sender id) mod shards, fee = floor(amount x
 * bps / 10000) + flat, and a sub-tenancy pays the parent's base plus its own
 * overlay.
 */
class MemberWithdrawalTest {

    private val id = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val key = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val tenant = "a".repeat(64)
    private val sub = "d".repeat(64)
    private val ct = "0".repeat(64)
    private val l1To = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
    private val wRates = """{"transfer":{"bps":100,"flat":"5"},"withdrawal":{"bps":200,"flat":"7"}}"""
    private val off = "Tenants - a shard named without a tenant id needs tag-free fees (tenantFeeFromIdentity), which are not on"
    private val nameShard = "Tenants - this identity belongs to a tenancy: name its shard (\$o.tenant)"

    private fun h(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun shard(tenantId: String, sender: String, shards: Int): String =
        h(tenantId + "tenant.shard." + (h(sender).substring(0, 8).toLong(16) % shards))

    private fun obj(json: String): GsonObject = JsonParser.parseString(json).asJsonObject

    private fun master(
        tenantId: String = tenant,
        feeConfig: String = """{"version":2,"shards":4,"rates":$wRates}""",
        extra: String = "",
        signing: String = """{"mode":"membership"}""",
    ): GsonObject = obj(
        """{"_id":"$tenantId","_rev":"5-0","kind":"varnir.tenant","tenantId":"$tenantId","suspended":false,
            "signing":$signing,"feeConfig":$feeConfig$extra}"""
    )

    private fun subMaster(rates: String = """{"withdrawal":{"bps":30,"flat":"1"}}"""): GsonObject =
        master(sub, """{"version":7,"shards":2,"rates":$rates}""", ""","parentId":"$tenant"""")

    private fun member(of: GsonObject, withM: Boolean = true): GsonObject {
        val tm = obj("""{"h":"${TenantTag.tenantMemberHash(of, id)}","issued":1}""")
        if (withM) tm.addProperty("m", of.get("tenantId").asString)
        return obj("""{"_id":"$id","_rev":"9-0"}""").also { it.add("tm", tm) }
    }

    private fun plain() = Transactions.send(id, "SEP", "#native", "10000", l1To, ct, "varnir", 1_800_000_000_000L)

    private fun build(
        tx: io.activeledger.sdk.json.JsonObject = plain(),
        amount: String = "10000",
        tenantId: String = tenant,
        m: GsonObject? = master(),
        parent: GsonObject? = null,
        state: GsonObject? = member(master()),
        maxFee: String? = null,
    ) = TenantTag.buildMemberWithdrawal(MemberWithdrawalInput(tx, id, amount, tenantId, m, parent, state, maxFee))

    private fun gson(tx: io.activeledger.sdk.json.JsonObject): GsonObject = obj(Transactions.canonical(tx))

    private fun codeOf(block: () -> Unit): VarnirErrorCode = assertFailsWith<VarnirException> { block() }.code

    // ---- the builder -----------------------------------------------------------------------------------

    @Test
    fun `the shard is named unsigned with a bound and no id, and the withdrawal fee is quoted`() {
        val input = plain()
        val before = Transactions.canonical(input)
        val built = build(tx = input)
        val tx = gson(built.tx)
        val expectedShard = shard(tenant, id, 4)
        assertEquals(
            """{"${'$'}stream":"$id","network":"SEP","token":"#native","amount":"10000","to":"$l1To","tenant":{"version":2}}""",
            tx.getAsJsonObject("\$i").getAsJsonObject("owner").toString(),
        )
        assertEquals("""{"tenant":{"${'$'}stream":"$expectedShard"}}""", tx.getAsJsonObject("\$o").toString())
        assertEquals("{}", tx.getAsJsonObject("\$r").toString(), "no \$r.tenant")
        // Key order is the signed bytes: $o after $r, $expire last.
        assertEquals(listOf("\$contract", "\$namespace", "\$entry", "\$i", "\$r", "\$o", "\$expire"), tx.keySet().toList())
        // rates.withdrawal: floor(10000 * 200 / 10000) + 7 = 207 (not the transfer rate's 105).
        assertEquals(TenantQuote("207", "10207"), built.quote)
        assertEquals(expectedShard, built.shardId)
        assertEquals(tenant, built.entryLabel)
        assertEquals(before, Transactions.canonical(input), "the input tx is not changed")
    }

    @Test
    fun `the fee rounds down and a priority shard is used`() {
        val m = master(feeConfig = """{"version":3,"shards":4,"priority":{"$id":257},"rates":{"withdrawal":{"bps":33,"flat":"2"}}}""")
        val plain12345 = Transactions.send(id, "SEP", "#native", "12345", l1To, ct, "varnir", 1_800_000_000_000L)
        val built = build(tx = plain12345, amount = "12345", m = m, state = member(m))
        // floor(12345 * 33 / 10000) = floor(40.7385) = 40, + 2 flat.
        assertEquals(TenantQuote("42", "12387"), built.quote)
        assertEquals(h(tenant + "tenant.shard.257"), built.shardId)
        assertEquals("""{"version":3}""", gson(built.tx).getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString())
    }

    @Test
    fun `a cap is signed as maxFee and one below the quote or malformed is refused`() {
        assertEquals(
            """{"version":2,"maxFee":"207"}""",
            gson(build(maxFee = "207").tx).getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString(),
        )
        val e = assertFailsWith<VarnirException> { build(maxFee = "206") }
        assertEquals(VarnirErrorCode.VALIDATION, e.code)
        assertEquals(
            "This identity's tenancy now charges a fee of 207 on this withdrawal, above the 206 agreed. " +
                "Nothing was signed; review the fee and send again.",
            e.message,
        )
        val bad = assertFailsWith<VarnirException> { build(maxFee = "2.5") }
        assertEquals(VarnirErrorCode.VALIDATION, bad.code)
        assertEquals("maxTenantFee must be a whole-number string in the asset's smallest unit", bad.message)
    }

    @Test
    fun `no withdrawal rate is fee zero, the shard is still named, and a cap of zero is valid`() {
        val m = master(feeConfig = """{"version":2,"shards":4,"rates":{"transfer":{"bps":100,"flat":"5"}}}""")
        val free = build(m = m, state = member(m))
        assertEquals(TenantQuote("0", "10000"), free.quote)
        assertTrue(gson(free.tx).getAsJsonObject("\$o").has("tenant"), "the shard is still named")
        val zero = build(m = m, state = member(m), maxFee = "0")
        assertEquals("""{"version":2,"maxFee":"0"}""", gson(zero.tx).getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString())
        assertEquals(VarnirErrorCode.VALIDATION, codeOf { build(maxFee = "0") }, "a fee of 207 above a cap of 0")
    }

    @Test
    fun `a sub-tenancy signs parentVersion and r parent and pays base plus overlay`() {
        val s = subMaster()
        val built = build(tenantId = sub, m = s, parent = master(), state = member(s))
        val tx = gson(built.tx)
        assertEquals("""{"version":7,"parentVersion":2}""", tx.getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString())
        assertEquals("""{"parent":"$tenant"}""", tx.getAsJsonObject("\$r").toString())
        // base: the parent's withdrawal rate, 200 bps of 10000 + 7 = 207; overlay: 30 bps of 10000 + 1 = 31.
        assertEquals(TenantQuote("238", "10238", "207", "31"), built.quote)
        assertEquals(shard(sub, id, 2), built.shardId)
        assertEquals(tenant, built.entryLabel, "the tenant family root: the parent")
        assertEquals("\$expire", tx.keySet().last())
    }

    @Test
    fun `a sub-tenancy input with no r gets o then r then expire`() {
        val s = subMaster()
        val noR = io.activeledger.sdk.json.JsonObject()
        val src = plain()
        for (k in src.keys) if (k != "\$r") noR.put(k, src[k]!!)
        val tx = gson(build(tx = noR, tenantId = sub, m = s, parent = master(), state = member(s)).tx)
        assertEquals(listOf("\$contract", "\$namespace", "\$entry", "\$i", "\$o", "\$r", "\$expire"), tx.keySet().toList())
        assertEquals("""{"parent":"$tenant"}""", tx.getAsJsonObject("\$r").toString())
        assertEquals("""{"tenant":{"${'$'}stream":"${shard(sub, id, 2)}"}}""", tx.getAsJsonObject("\$o").toString())
    }

    @Test
    fun `the builder refuses in its order with the reference's codes and messages`() {
        val s = subMaster()
        val noParent = assertFailsWith<VarnirException> { build(tenantId = sub, m = s, state = member(s)) }
        assertEquals(VarnirErrorCode.NOT_FOUND, noParent.code)
        assertEquals("The sub-tenant's parent master could not be read.", noParent.message)
        val live = assertFailsWith<VarnirException> { build(m = master(signing = """{"mode":"live"}""")) }
        assertEquals(VarnirErrorCode.TENANT_NEEDS_GATEWAY, live.code)
        assertEquals("This tenant signs every operation (signing live): withdraw through the tenant gateway.", live.message)
        assertEquals(VarnirErrorCode.TENANT_NOT_MEMBER, codeOf { build(state = obj("{}")) }, "no record")
        assertEquals(VarnirErrorCode.TENANT_NOT_MEMBER, codeOf { build(m = master(extra = ""","revokedBefore":5""")) }, "revoked")
        val zero = assertFailsWith<VarnirException> { build(amount = "0") }
        assertEquals(VarnirErrorCode.VALIDATION, zero.code)
        assertEquals("amount must be a positive whole-number string", zero.message)
        val badId = assertFailsWith<VarnirException> { build(tenantId = "nope") }
        assertEquals("the tenancy id must be the 64-character hex id of a tenant master", badId.message)
        val notTenant = assertFailsWith<VarnirException> { build(m = master().also { it.addProperty("kind", "other") }) }
        assertEquals(VarnirErrorCode.NOT_FOUND, notTenant.code)
        assertEquals("$tenant is not a tenant stream", notTenant.message)
        val noCfg = assertFailsWith<VarnirException> { build(m = master(feeConfig = """{"version":2}""")) }
        assertEquals("The tenant has no usable fee config.", noCfg.message)
    }

    @Test
    fun `quoteMemberFee prices either op`() {
        assertEquals(MemberFee("105"), TenantTag.quoteMemberFee(master(), null, "transfer", "10000"))
        assertEquals(MemberFee("207"), TenantTag.quoteMemberFee(master(), null, "withdrawal", "10000"))
        assertEquals(MemberFee("238", "207", "31"), TenantTag.quoteMemberFee(subMaster(), master(), "withdrawal", "10000"))
    }

    // ---- send() to L1 against scripted nodes -------------------------------------------------------------

    private val committed = """{"${'$'}umid":"u1","${'$'}summary":{"total":4,"vote":4,"commit":1},"${'$'}streams":{"new":[],"updated":[]}}"""

    private fun reject(message: String) =
        """{"${'$'}umid":"ux","${'$'}summary":{"total":4,"vote":0,"commit":0,"errors":["$message"]}}"""

    /**
     * Every ledger node serves [streams] on /a/stream (null in a read's id list = the node is down for it); a
     * write is answered by [reply] (write number from 1, the body sent), and the gateway by [gateway].
     */
    private class Net(
        val streams: MutableMap<String, GsonObject>,
        var reply: (n: Int, body: String) -> String,
        gateway: (String) -> String = { "{}" },
        downFor: String? = null,
    ) {
        var writes = 0
        val t = FakeTransport { path, body -> if (path == "/") reply(++writes, body!!) else gateway(path) }

        init {
            t.streamHandler = { _, body ->
                val wanted = JsonParser.parseString(body).asJsonObject.getAsJsonArray("\$streams").map { it.asString }
                if (downFor != null && wanted.first() == downFor) throw java.io.IOException("down")
                val out = JsonArray()
                for (sid in wanted) {
                    val bare = sid.removeSuffix(":stream")
                    val doc = streams[bare] ?: continue
                    out.add(if (sid.endsWith(":stream")) JsonParser.parseString("""{"_id":"$sid","_rev":"1-0"}""") else doc)
                }
                200 to out.toString()
            }
        }
    }

    private fun net(streams: MutableMap<String, GsonObject>, reply: (Int, String) -> String = { _, _ -> "" }) =
        Net(streams, { _, _ -> "" }).also { n -> n.reply = { i, b -> reply(i, b).ifEmpty { committed } } }

    private fun txOf(body: String): GsonObject = obj(body).getAsJsonObject("\$tx")

    private fun named(body: String) = txOf(body).has("\$o")

    /** 0.01 TRX on Nile = 10000 sun. */
    private fun withdraw(c: VarnirClient, maxTenantFee: String? = null) =
        c.send("niles", "0.01", l1To, settlement = Settlement.L1, maxTenantFee = maxTenantFee)

    private fun client(n: Net) = VarnirClient(identity = id, privateKey = key, transport = n.t)

    private fun nodeWrites(n: Net): List<String> {
        val nodes = VarnirNetworks.get().ledgerNodes
        return n.t.requests.filter { r -> nodes.any { r.startsWith(it) } }
    }

    @Test
    fun `a member names its shard, enters at the tenant node and reports the quote`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m)))
        val result = withdraw(client(n))
        val body = n.t.bodies.single()
        val tx = txOf(body)
        assertEquals("sign", tx.get("\$entry").asString)
        assertEquals("""{"version":2}""", tx.getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString())
        assertEquals("""{"tenant":{"${'$'}stream":"${shard(tenant, id, 4)}"}}""", tx.getAsJsonObject("\$o").toString())
        assertEquals("{}", tx.getAsJsonObject("\$r").toString())
        assertEquals("\$expire", tx.keySet().last())
        assertEquals(listOf(EntryNode.order(VarnirNetworks.get().ledgerNodes, tenant)[0] + "/"), nodeWrites(n))
        val info = assertNotNull(result.tenant)
        assertEquals(shard(tenant, id, 4), info.shardId)
        assertEquals(TenantQuote("207", "10207"), info.quote)
        assertEquals("l1", result.settledOn)
    }

    /** A gateway whose order book reserves 1 of this identity's 10000 on TRX-NILE: 9999 available. */
    private val tightGateway: (String) -> String = { path ->
        when (path) {
            "/book/orders" -> """[{"orderHash":"OPEN","order":{"maker":"$id","give":{"network":"TRX-NILE","token":"#native","amount":"1"}}}]"""
            "/console/stream/$id" -> """{"layer2":{"TRX-NILE":{"#native":{"balance":"10000"}}}}"""
            else -> "{}"
        }
    }

    @Test
    fun `the advisory balance check counts amount plus the withdrawal fee for a member only`() {
        val m = master()
        val memberNet = Net(mutableMapOf(tenant to m, id to member(m)), { _, _ -> committed }, tightGateway)
        val e = assertFailsWith<VarnirException> { withdraw(client(memberNet)) }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, e.code)
        assertTrue(e.message!!.contains("amount 10207 exceeds"), e.message)
        assertTrue(memberNet.t.bodies.isEmpty())

        val hubNet = Net(mutableMapOf(id to obj("""{"_id":"$id","_rev":"1-0"}""")), { _, _ -> committed }, tightGateway)
        val e2 = assertFailsWith<VarnirException> { withdraw(client(hubNet)) }
        assertTrue(e2.message!!.contains("amount 10000 exceeds"), e2.message)
    }

    @Test
    fun `maxTenantFee bounds the withdrawal fee and a transfer-sized cap is refused before signing`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m)))
        withdraw(client(n), maxTenantFee = "300")
        assertEquals(
            """{"version":2,"maxFee":"300"}""",
            txOf(n.t.bodies.single()).getAsJsonObject("\$i").getAsJsonObject("owner").get("tenant").toString(),
            "no id: still member-paid",
        )
        // 105 is the transfer quote: it does not cover this withdrawal's 207.
        val e = assertFailsWith<VarnirException> { withdraw(client(n), maxTenantFee = "105") }
        assertEquals(VarnirErrorCode.VALIDATION, e.code)
        assertTrue(e.message!!.contains("fee of 207 on this withdrawal, above the 105 agreed"), e.message)
        assertEquals(VarnirErrorCode.VALIDATION, codeOf { withdraw(client(n), maxTenantFee = "1e3") })
        assertEquals(1, n.t.bodies.size, "nothing signed or sent after the first")
    }

    @Test
    fun `a cap on an L1 send by a hub user is ignored`() {
        val n = net(mutableMapOf(id to obj("""{"_id":"$id","_rev":"1-0"}""")))
        val result = withdraw(client(n), maxTenantFee = "0")
        assertTrue(!named(n.t.bodies.single()))
        assertNull(result.tenant)
    }

    @Test
    fun `not a member the ledger counts sends the plain withdrawal`() {
        val m = master()
        val cases = mapOf(
            "no-record" to mutableMapOf(tenant to m, id to obj("""{"_id":"$id","_rev":"9-0"}""")),
            "no-m" to mutableMapOf(tenant to m, id to member(m, withM = false)),
            "stopped" to mutableMapOf(tenant to master().also { it.addProperty("suspended", true) }, id to member(m)),
            "live" to mutableMapOf(tenant to master(signing = """{"mode":"live"}"""), id to member(m)),
            "own-stream-absent" to mutableMapOf(tenant to m),
        )
        for ((name, streams) in cases) {
            val n = net(streams)
            val result = withdraw(client(n))
            val tx = txOf(n.t.bodies.single())
            assertTrue(!tx.getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"), name)
            assertTrue(!tx.has("\$o"), "$name: names no shard")
            assertNull(result.tenant, name)
        }
    }

    @Test
    fun `switch off - plain once, then remembered, then switch on rebuilds with the shard in the same call`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { _, b -> if (named(b)) reject(off) else "" }
        val c = client(n)
        val first = withdraw(c)
        assertEquals(2, n.t.bodies.size)
        assertTrue(named(n.t.bodies[0]))
        assertTrue(!named(n.t.bodies[1]), "then the plain withdrawal")
        assertNull(first.tenant, "no tenancy fee was charged")
        assertNotNull(c.tagFreeOff)

        // Remembered: the next one is plain, and only this identity's own stream is read.
        n.t.bodies.clear()
        val readsBefore = n.t.streamCalls.size
        withdraw(c)
        assertEquals(1, n.t.bodies.size)
        assertTrue(!named(n.t.bodies[0]))
        val reads = n.t.streamCalls.drop(readsBefore)
        assertTrue(reads.isNotEmpty() && reads.all { !it.second.contains(tenant) }, "no tenancy read")

        // The switch then turned on: the plain one is refused "name its shard", the memory cleared and the
        // withdrawal rebuilt with the shard in the same call.
        n.t.bodies.clear()
        n.reply = { _, b -> if (named(b)) committed else reject(nameShard) }
        val third = withdraw(c)
        assertEquals(2, n.t.bodies.size)
        assertTrue(!named(n.t.bodies[0]))
        assertTrue(named(n.t.bodies[1]))
        assertNotNull(third.tenant)
        assertNull(c.tagFreeOff)
    }

    @Test
    fun `a cap does not skip the withdrawal memory`() {
        // Unlike a transfer, the capped withdrawal names no id either, so the switch-off memory applies to it too.
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { _, b -> if (named(b)) reject(off) else "" }
        val c = client(n)
        withdraw(c)
        n.t.bodies.clear()
        withdraw(c, maxTenantFee = "300")
        assertEquals(1, n.t.bodies.size)
        assertTrue(!named(n.t.bodies[0]))
    }

    @Test
    fun `switch on refusing the plain retry throws the first refusal`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { _, b -> reject(if (named(b)) off else nameShard) }
        val e = assertFailsWith<LedgerRejectionException> { withdraw(client(n)) }
        assertTrue(e.message!!.contains("needs tag-free fees"), e.message)
        assertEquals(2, n.t.bodies.size)
    }

    @Test
    fun `any other refusal is not retried`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { _, _ -> reject("Part-Balance to low : 1 < 2") }
        assertFailsWith<LedgerRejectionException> { withdraw(client(n)) }
        assertEquals(1, n.t.bodies.size)
    }

    @Test
    fun `after a transport failure there is never a plain retry`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { i, _ ->
            if (i == 1) throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "connection reset (simulated)")
            reject(off)
        }
        val e = assertFailsWith<LedgerRejectionException> { withdraw(client(n)) }
        assertTrue(e.afterTransportFailure)
        assertTrue(n.t.bodies.all { named(it) }, "never the plain withdrawal: the first may have committed")
    }

    @Test
    fun `a stale memory with no tenancy on the fresh read throws the refusal without a second send`() {
        val m = master()
        val streams = mutableMapOf(tenant to m, id to member(m))
        val n = net(streams) { _, b -> if (named(b)) reject(off) else "" }
        val c = client(n)
        withdraw(c)
        n.t.bodies.clear()
        n.reply = { _, _ ->
            streams[id] = member(m, withM = false) // the member left meanwhile
            reject(nameShard)
        }
        val e = assertFailsWith<LedgerRejectionException> { withdraw(c) }
        assertTrue(e.message!!.contains("name its shard"))
        assertEquals(1, n.t.bodies.size)
        assertNull(c.tagFreeOff)
    }

    @Test
    fun `an unreadable tenancy is a read failure naming the withdrawal and nothing is sent`() {
        val m = master()
        val n = Net(mutableMapOf(tenant to m, id to member(m)), { _, _ -> committed }, downFor = tenant)
        val e = assertFailsWith<VarnirException> { withdraw(client(n)) }
        assertEquals(VarnirErrorCode.TENANT_READ_FAILED, e.code)
        assertTrue(e.message!!.contains("whether this withdrawal carries its tenancy fee is unknown"), e.message)
        assertTrue(n.t.bodies.isEmpty())
    }

    // ---- quoteTenantFee --------------------------------------------------------------------------------

    @Test
    fun `quoteTenantFee quotes both ops for a member and null for a hub sender, from a read client`() {
        val m = master()
        val streams = mutableMapOf(tenant to m, id to member(m))
        val n = net(streams)
        val reader = VarnirClient(identity = id, transport = n.t) // a read client: quoting signs nothing
        assertEquals(
            TenantFeeQuote(tenant, shard(tenant, id, 4), MemberFee("105"), MemberFee("207")),
            reader.quoteTenantFee("10000"),
        )
        val s = subMaster(rates = """{"transfer":{"bps":30,"flat":"1"}}""")
        streams[sub] = s
        streams[id] = member(s)
        val q = assertNotNull(reader.quoteTenantFee("10000"))
        assertEquals(sub, q.tenantId)
        assertEquals(shard(sub, id, 2), q.shardId)
        assertEquals(MemberFee("136", "105", "31"), q.transfer)
        assertEquals(MemberFee("207", "207", "0"), q.withdrawal)
        streams[id] = obj("""{"_id":"$id","_rev":"1-0"}""")
        assertNull(reader.quoteTenantFee("10000"))
        val readsBefore = n.t.streamCalls.size
        val e = assertFailsWith<VarnirException> { reader.quoteTenantFee("1.5") }
        assertEquals(VarnirErrorCode.VALIDATION, e.code)
        assertEquals("amountRaw must be a whole-number string in the smallest unit of the asset sent.", e.message)
        assertEquals(readsBefore, n.t.streamCalls.size, "checked before any read")
        assertTrue(n.t.bodies.isEmpty() && n.t.requests.isEmpty(), "nothing signed or sent")
    }

    @Test
    fun `quoteTenantFee ignores the switch-off memory`() {
        val m = master()
        val n = net(mutableMapOf(tenant to m, id to member(m))) { _, b -> if (named(b)) reject(off) else "" }
        val c = client(n)
        withdraw(c)
        assertNotNull(c.tagFreeOff)
        assertEquals(MemberFee("207"), assertNotNull(c.quoteTenantFee("10000")).withdrawal)
    }
}
