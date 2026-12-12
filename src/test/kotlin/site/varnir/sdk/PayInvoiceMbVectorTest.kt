package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-language conformance for M-B: a tenancy member's invoice payment with tag-free tenancy fees on
 * (the held-fee decision for policy members). `pay-invoice-mb.json` is generated FROM
 * `@varnir/chain-client` by `generate-pay-invoice-mb.ts` (in the Python SDK's `tests/vectors`, see
 * `README-pay-invoice.md` beside it) and copied in at build time (see `build.gradle.kts`).
 */
class PayInvoiceMbVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("pay-invoice-mb.json")
            ?: error("pay-invoice-mb.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }
    private val ctx = vectors.getAsJsonObject("context")

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonObject.str(name: String): String = get(name).asString

    private fun JsonElement?.objOrNull(): JsonObject? = if (this == null || isJsonNull) null else asJsonObject

    private fun JsonObject.strOrNull(name: String): String? = get(name).let { if (it == null || it.isJsonNull) null else it.asString }

    @BeforeTest
    @AfterTest
    fun forgetSwitch() = TagFreeSwitch.clearCache()

    @Test
    fun `every vector case is driven`() {
        assertEquals(
            mapOf("approvals" to 15, "switchReads" to 17, "proposals" to 8, "confirms" to 14),
            vectors.keySet().filter { it != "context" }.associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    @Test
    fun `approvals - a member's tagged payment is not refused with tag-free fees on`() {
        for (c in group("approvals")) {
            val k = c.get("key").objOrNull()
            val g = c.getAsJsonObject("give")
            val key = k?.let { PayInvoiceKey(it.get("stake").asInt, it.strOrNull("hash"), it.get("policy").objOrNull()) }
            val doc = c.get("payerDoc").objOrNull()
            val got = if (c.has("tagFreeOn")) {
                Invoices.payInvoiceApprovalProblem(
                    doc, key, g.str("network"), g.str("token"), g.str("amount"),
                    c.get("tagged").asBoolean, c.get("tenancyInvoice").asBoolean, c.get("tagFreeOn").asBoolean,
                )
            } else {
                Invoices.payInvoiceApprovalProblem(
                    doc, key, g.str("network"), g.str("token"), g.str("amount"),
                    c.get("tagged").asBoolean, c.get("tenancyInvoice").asBoolean,
                )
            }
            val refusal = got?.let { JsonObject().also { o -> o.addProperty("code", it.code.name); o.addProperty("message", it.message) } }
            assertEquals(c.get("expected").objOrNull(), refusal, c.str("name"))
        }
    }

    @Test
    fun `switch reads - ON only when more than half of the distinct nodes serve enabled exactly true`() {
        for (c in group("switchReads")) {
            val name = c.str("name")
            val replies = c.getAsJsonObject("replies")
            val transport = FakeTransport { _, _ -> "{}" }
            transport.streamHandler = { node, body ->
                assertEquals(c.get("body"), JsonParser.parseString(body), name)
                val r = replies.get(node)
                if (r == null || (r.isJsonPrimitive && r.asString == "down")) throw java.io.IOException("ECONNREFUSED")
                r.asJsonObject.get("status").asInt to r.asJsonObject.get("body").asString
            }
            TagFreeSwitch.clearCache()
            val nodes = c.getAsJsonArray("nodes").map { it.asString }
            assertEquals(c.get("expected").asBoolean, TagFreeSwitch.readFromNodes(transport, nodes, c.str("cryptoTransferId"), fresh = true), name)
            assertEquals(c.getAsJsonArray("asked").map { it.asString }, transport.streamCalls.map { "${it.first}/a/stream" }.sorted(), name)
        }
    }

    @Test
    fun `switch reads are cached unless fresh, and a read no node answered briefly`() {
        val on = group("switchReads").first { it.str("name") == "all-four-on" }
        val transport = FakeTransport { _, _ -> "{}" }
        var down = false
        transport.streamHandler = { node, _ ->
            if (down) throw java.io.IOException("down")
            200 to on.getAsJsonObject("replies").getAsJsonObject(node).get("body").asString
        }
        val nodes = on.getAsJsonArray("nodes").map { it.asString }
        val id = on.str("cryptoTransferId")
        var clock = 1_000L
        assertTrue(TagFreeSwitch.readFromNodes(transport, nodes, id, now = { clock }))
        assertTrue(TagFreeSwitch.readFromNodes(transport, nodes, id, now = { clock }))
        assertEquals(4, transport.streamCalls.size, "the second read is the cached answer")
        assertTrue(TagFreeSwitch.readFromNodes(transport, nodes, id, fresh = true, now = { clock }))
        assertEquals(8, transport.streamCalls.size, "fresh asks the nodes again")
        down = true
        clock += TagFreeSwitch.CACHE_MS
        assertEquals(false, TagFreeSwitch.readFromNodes(transport, nodes, id, now = { clock }))
        assertEquals(12, transport.streamCalls.size, "the cached answer lapses after 2 minutes")
        down = false
        clock += TagFreeSwitch.FAILED_CACHE_MS - 1
        assertEquals(false, TagFreeSwitch.readFromNodes(transport, nodes, id, now = { clock }))
        assertEquals(12, transport.streamCalls.size, "a read no node answered is kept 30 s")
        clock += 1
        assertTrue(TagFreeSwitch.readFromNodes(transport, nodes, id, now = { clock }))
    }

    @Test
    fun `proposals expose the invoice and the escrowed tenancy fee`() {
        val client = VarnirClient(identity = ctx.str("identity"), transport = FakeTransport { _, _ -> "{}" })
        for (c in group("proposals")) {
            val p = client.proposalFromDoc(c.str("id"), c.getAsJsonObject("doc"))!!
            val got = Gson().toJsonTree(
                mapOf(
                    "entry" to p.entry,
                    "recipient" to p.recipient?.let { r ->
                        buildMap { put("stream", r.stream); r.wallet?.let { put("wallet", it) }; r.toAddress?.let { put("toAddress", it) } }
                    },
                    "invoice" to p.invoice?.let { mapOf("id" to it.id, "wallet" to it.wallet) },
                    "tenantFee" to p.tenantFee?.let { f ->
                        buildMap {
                            put("state", f.state); put("shard", f.shard)
                            f.tenantId?.let { put("tenantId", it) }; f.fee?.let { put("fee", it) }; f.asset?.let { put("asset", it) }
                        }
                    },
                ),
            )
            // Gson drops nulls when serialising: compare against the expected with its nulls dropped too.
            val expected = c.getAsJsonObject("expected").deepCopy().also { e ->
                e.keySet().toList().filter { e.get(it).isJsonNull }.forEach { e.remove(it) }
            }
            assertEquals(expected, got, c.str("name"))
        }
    }

    /** A JSON value as the [InvoiceWorld] holds documents (whole numbers as Long, so they serialise as written). */
    private fun plain(e: JsonElement): Any? = when {
        e.isJsonNull -> null
        e.isJsonObject -> LinkedHashMap<String, Any?>().also { m -> e.asJsonObject.entrySet().forEach { m[it.key] = plain(it.value) } }
        e.isJsonArray -> e.asJsonArray.map { plain(it) }
        e.asJsonPrimitive.isNumber -> BigDecimal(e.asString).let { if (it.stripTrailingZeros().scale() <= 0) it.toLong() else it.toDouble() }
        e.asJsonPrimitive.isBoolean -> e.asBoolean
        else -> e.asString
    }

    @Suppress("UNCHECKED_CAST")
    private fun doc(e: JsonElement): Doc = plain(e) as Doc

    @Test
    fun `confirms name the invoice, its wallet and the creator shard, in the reference order`() {
        val identity = ctx.str("identity")
        val privateKey = ctx.str("privateKey")
        val ownWire = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(privateKey))
        assertEquals(Keys.onWirePublicKey(ctx.str("publicKey")), ownWire)
        for (c in group("confirms")) {
            val name = c.str("name")
            val proposalId = c.str("proposalId")
            val world = InvoiceWorld(identity).also { it.gatewayServesStreams = true }
            world.streams[proposalId] = doc(c.get("proposal"))
            world.streams[identity] = linkedMapOf()
            world.streams["$identity:stream"] = linkedMapOf(
                "authorities" to listOf(linkedMapOf("public" to ownWire, "stake" to 100, "type" to "secp256k1")),
            )
            for ((id, value) in c.getAsJsonObject("streams").entrySet()) {
                if (value.isJsonPrimitive && value.asString == "unreadable") world.unreadable.add(id) else world.streams[id] = doc(value)
            }
            val client = VarnirClient(identity = identity, privateKey = privateKey, transport = world, nodeReadQuorum = 2)
            val expected = c.getAsJsonObject("expected")
            if (expected.has("error")) {
                val want = expected.getAsJsonObject("error")
                val err = try {
                    client.confirmTransfer(proposalId)
                    error("$name: expected a refusal")
                } catch (e: VarnirException) {
                    e
                }
                assertEquals(want.str("code"), err.code.name, name)
                val message = want.str("message")
                // The reason a read failed is the read layer's own text ("no quorum of nodes answered" in the
                // reference's fake): everything around it is compared exactly.
                val why = "no quorum of nodes answered"
                if (message.contains(why)) {
                    val (before, after) = message.split(why, limit = 2)
                    assertTrue(err.message!!.startsWith(before) && err.message!!.endsWith(after), "$name: ${err.message}")
                } else {
                    assertEquals(message, err.message, name)
                }
                assertTrue(world.sent.isEmpty(), "$name: nothing was signed")
                continue
            }
            client.confirmTransfer(proposalId)
            val tx = world.sent.single().getAsJsonObject("\$tx").deepCopy()
            assertTrue(tx.remove("\$expire").asJsonPrimitive.isNumber, name)
            val want = expected.getAsJsonObject("tx")
            assertEquals(want, tx, name)
            // Key order is the signed bytes' order: $o names the outputs in the reference's order.
            assertEquals(want.getAsJsonObject("\$o").keySet().toList(), tx.getAsJsonObject("\$o").keySet().toList(), name)
        }
    }
}
