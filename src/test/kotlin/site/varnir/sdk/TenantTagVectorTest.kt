package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.net.http.HttpTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cross-language conformance for tenant-tagged transfers and quorum node
 * reads: this SDK must reach the same result as the TypeScript reference for
 * every vector in `tenant-tag.json`.
 *
 * The file is generated FROM `@varnir/chain-client` by
 * `generate-tenant-tag.ts` (in the Python SDK's `tests/vectors`), the same
 * file the other ports read, copied in at build time (see `build.gradle.kts`).
 * The spec is the tenant-tag and node-reads port spec.
 */
class TenantTagVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("tenant-tag.json")
            ?: error("tenant-tag.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun JsonObject.long(name: String): Long = get(name).asLong

    private fun extras(el: JsonElement?): Map<String, Any> {
        if (el == null || !el.isJsonObject) return emptyMap()
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in el.asJsonObject.entrySet()) out[k] = if (v.asJsonPrimitive.isBoolean) v.asBoolean else v.asString
        return out
    }

    private fun inputOf(i: JsonObject) = MembershipTransferInput(
        cryptoTransferId = i.get("cryptoTransferId").asString,
        namespace = i.get("namespace").asString,
        from = i.get("from").asString,
        to = i.get("to").asString,
        network = i.get("network").asString,
        token = i.get("token").asString,
        amount = i.get("amount").asString,
        tenantId = i.get("tenantId").asString,
        master = i.getAsJsonObject("master"),
        parent = i.get("parent")?.takeIf { it.isJsonObject }?.asJsonObject,
        senderState = i.getAsJsonObject("senderState"),
        expire = i.long("expire"),
        now = i.long("now"),
        ownerExtra = extras(i.get("ownerExtra")),
        toExtra = extras(i.get("toExtra")),
    )

    @Test
    fun `builds match TypeScript byte for byte or refuse with the same code`() {
        val builds = vectors.getAsJsonArray("builds")
        assertEquals(28, builds.size(), "vectors present")
        var driven = 0
        for (element in builds) {
            driven++
            val case = element.asJsonObject
            val name = case.get("name").asString
            val expected = case.getAsJsonObject("expected")
            val input = inputOf(case.getAsJsonObject("input"))

            if (expected.has("error")) {
                val e = assertFailsWith<VarnirException>(name) { TenantTag.buildMembershipTransfer(input) }
                assertEquals(expected.get("error").asString, e.code.name, name)
                continue
            }

            val built = TenantTag.buildMembershipTransfer(input)
            // The signed bytes: key order is part of them.
            assertEquals(expected.getAsJsonObject("tx").toString(), Transactions.canonical(built.tx), "$name: tx bytes")
            val reparsed = com.google.gson.JsonParser.parseString(Transactions.canonical(built.tx))
            assertEquals(expected.get("canonicalTx").asString, NodeRead.canonicalJson(reparsed), "$name: canonicalTx")
            assertEquals(expected.get("shardId").asString, built.shardId, "$name: shardId")
            assertEquals(expected.get("entryLabel").asString, built.entryLabel, "$name: entryLabel")
            val quote = expected.getAsJsonObject("quote")
            assertEquals(quote.get("fee").asString, built.quote.fee, "$name: fee")
            assertEquals(quote.get("total").asString, built.quote.total, "$name: total")
            assertEquals(quote.get("base")?.asString, built.quote.base, "$name: base")
            assertEquals(quote.get("overlay")?.asString, built.quote.overlay, "$name: overlay")
        }
        assertEquals(28, driven, "every build vector driven")
    }

    /**
     * No shared vector covers a SYNCED sub-tenant, where `$r.tenant` is dropped and `$r` is re-added with only the
     * parent, AFTER `$expire` (spec section 4). Key order is the signed bytes, so it is pinned here.
     */
    @Test
    fun `a synced sub-tenant re-adds r after expire with only the parent`() {
        val case = vectors.getAsJsonArray("builds").map { it.asJsonObject }.first { it.get("name").asString == "sub-tenant" }
        val input = case.getAsJsonObject("input")
        val master = input.getAsJsonObject("master")
        master.addProperty("shardsCreated", 2)
        master.addProperty("copySeq", 1)
        master.addProperty("copyEpoch", 1)
        master.addProperty("copyValidUntil", input.long("now") + 3_600_000)
        master.add("copySynced", com.google.gson.JsonParser.parseString("[0,1]"))
        val built = TenantTag.buildMembershipTransfer(inputOf(input))
        val parent = master.get("parentId").asString
        val bytes = Transactions.canonical(built.tx)
        assertTrue(bytes.endsWith("\"\$expire\":${input.long("expire")},\"\$r\":{\"parent\":\"$parent\"}}"), bytes)
        assertEquals(false, bytes.contains("\"tenant\":\"${input.get("tenantId").asString}\""), "no \$r.tenant")
    }

    /** One node's scripted behaviour for a vector: the stub transport the spec asks for. */
    private fun transportFor(answers: List<JsonObject>): FakeTransport {
        val transport = FakeTransport { _, _ -> "{}" }
        transport.streamHandler = { baseUrl, _ ->
            val a = answers[baseUrl.substringAfter("node").substringBefore(".test").toInt()]
            when (a.get("kind").asString) {
                "body" -> a.get("status").asInt to a.get("body").toString()
                "raw" -> a.get("status").asInt to a.get("text").asString
                "timeout" -> throw HttpTimeoutException("request timed out")
                else -> throw java.net.ConnectException("connection refused")
            }
        }
        return transport
    }

    @Test
    fun `node reads match TypeScript for every quorum case`() {
        val reads = vectors.getAsJsonArray("nodeReads")
        assertEquals(69, reads.size(), "vectors present")
        assertEquals(49, reads.count { it.asJsonObject.get("quorum").asInt >= 2 }, "strict vectors present")
        assertEquals(20, reads.count { it.asJsonObject.get("quorum").asInt == 1 }, "single-node vectors present")
        var driven = 0
        for (element in reads) {
            driven++
            val case = element.asJsonObject
            val name = case.get("name").asString
            val answers = case.getAsJsonArray("answers").map { it.asJsonObject }
            val ids = case.getAsJsonArray("ids").map { it.asString }
            val expected = case.getAsJsonObject("expected")
            val transport = transportFor(answers)
            val nodes = answers.indices.map { "http://node$it.test" }

            val results = NodeRead.readStreams(transport, nodes, ids, case.get("quorum").asInt, timeoutMs = 5_000) // the stub throws for a "timeout" node at once; a short deadline only made this flaky under load

            // Every node got the exact body the reference sent.
            val wantRequests = expected.getAsJsonArray("requests")
            if (wantRequests != null) {
                // Single node: the exact ordered requests; nodes not listed must not be asked.
                assertEquals(
                    wantRequests.map { it.asJsonObject.get("node").asInt to it.asJsonObject.get("body").toString() },
                    transport.streamCalls.map { (url, body) -> (url.substringAfter("node").substringBefore(".test").toInt() + 1) to body },
                    "$name: ordered requests",
                )
            } else {
                assertEquals(nodes.size, transport.streamCalls.size, "$name: one request per node")
                for ((_, body) in transport.streamCalls) {
                    assertEquals(expected.get("requestBody").toString(), body, "$name: request body")
                }
            }
            for (id in ids) {
                val want = expected.getAsJsonObject("result").getAsJsonObject(id)
                val got = results.getValue(id)
                if (want.get("ok").asBoolean) {
                    val ok = got as? NodeReadResult.Ok ?: error("$name: expected ok, got $got")
                    val wantDoc = want.get("doc")
                    if (wantDoc == null || wantDoc.isJsonNull) {
                        assertNull(ok.doc, "$name: agreed absent")
                    } else {
                        assertNotNull(ok.doc, "$name: doc")
                        assertEquals(NodeRead.canonicalJson(wantDoc), NodeRead.canonicalJson(ok.doc), "$name: doc")
                    }
                } else {
                    assertTrue(got is NodeReadResult.Failed, "$name: expected a failed read, got $got")
                }
            }
        }
        assertEquals(69, driven, "every node-read vector driven")
    }

    @Test
    fun `tag-free fee vectors match TypeScript`() {
        fun objOrNull(e: JsonElement?): JsonObject? = e?.takeIf { it.isJsonObject }?.asJsonObject
        fun strOrNull(e: JsonElement?): String? = e?.takeIf { !it.isJsonNull }?.asString
        val identity = vectors.getAsJsonArray("identityTenancy")
        assertEquals(28, identity.size())
        var tagged = 0
        for (el in identity) {
            val c = el.asJsonObject
            val i = c.getAsJsonObject("input")
            val e = c.getAsJsonObject("expected")
            val name = c.get("name").asString
            assertEquals(strOrNull(e.get("membershipTenancyId")), TenantTag.membershipTenancyId(objOrNull(i.get("senderState"))), name)
            val got = TenantTag.identityTenancy(i.get("senderId").asString, objOrNull(i.get("senderState")), objOrNull(i.get("master")), objOrNull(i.get("parent")))
            assertEquals(strOrNull(e.get("tenantId")), got, name)
            if (got != null) tagged++
        }
        assertEquals(4, tagged)
        val refusals = vectors.getAsJsonArray("switchOffRefusals")
        assertEquals(8, refusals.size())
        for (el in refusals) {
            val c = el.asJsonObject
            assertEquals(c.get("expected").asBoolean, TenantTag.isSwitchOffTagRefusal(c.get("message").asString), c.get("message").asString)
        }
        val shards = vectors.getAsJsonArray("escrowShards")
        assertEquals(7, shards.size())
        for (el in shards) {
            val c = el.asJsonObject
            assertEquals(strOrNull(c.get("expected")), TenantTag.proposalEscrowShard(c.getAsJsonObject("proposal")), c.get("name").asString)
        }
        val shapes = vectors.getAsJsonArray("feeShapes")
        assertEquals(13, shapes.size())
        val builds = vectors.getAsJsonArray("builds").map { it.asJsonObject }
        var refused = 0
        for (el in shapes) {
            val c = el.asJsonObject
            val name = c.get("name").asString
            val build = builds.first { it.get("name").asString == c.get("build").asString }
            val built = TenantTag.buildMembershipTransfer(inputOf(build.getAsJsonObject("input")))
            val expected = c.getAsJsonObject("expected")
            val maxFee = strOrNull(c.get("maxFee"))
            if (expected.has("error")) {
                val e = assertFailsWith<VarnirException>(name) { TenantTag.feeBoundShape(built.tx, c.get("quoteFee").asString, maxFee) }
                assertEquals(expected.get("error").asString, e.code.name, name)
                refused++
                continue
            }
            val shaped = TenantTag.feeBoundShape(built.tx, c.get("quoteFee").asString, maxFee)
            assertEquals(expected.getAsJsonObject("tx").toString(), Transactions.canonical(shaped), "$name: tx bytes")
        }
        assertEquals(2, refused)
    }
}
