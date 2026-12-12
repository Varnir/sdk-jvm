package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray as GsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.activeledger.sdk.json.JsonArray
import io.activeledger.sdk.json.JsonObject
import io.activeledger.sdk.json.JsonValue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Cross-language conformance for social recovery with guardian identities (Varnir.Recovery, `identity-v1`).
 * `recovery-guardian.json` is generated FROM `@varnir/chain-client` by `generate-recovery-guardian.ts` (in
 * the Python SDK's `tests/vectors`, see `README-recovery.md` beside it) and copied in at build time. Every builder
 * serialises to the reference's bytes, and every client flow posts the reference's exact bodies (signatures included),
 * reads the same streams from the ledger nodes (never a gateway), and answers or refuses the same.
 */
class RecoveryGuardianVectorTest {

    private val vectors: GsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("recovery-guardian.json")
            ?: error("recovery-guardian.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), GsonObject::class.java)
    }
    private val ctx = vectors.getAsJsonObject("context")

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }
    private fun GsonObject.str(name: String): String = get(name).asString
    private fun GsonObject.strs(name: String): List<String> = getAsJsonArray(name).map { it.asString }
    private fun GsonObject.party(name: String): GsonObject = ctx.getAsJsonObject(name)

    /** Cases whose args a typed port cannot express (README-recovery.md): a fractional number where this port takes an integer. */
    private val inexpressible = setOf("setup-threshold-fraction", "bond-fraction")

    @BeforeTest
    fun pinClock() {
        RecoveryClock.now = { ctx.get("now").asLong }
    }

    @AfterTest
    fun freeClock() {
        RecoveryClock.now = { System.currentTimeMillis() }
    }

    @Test
    fun `every vector group is present with its exact count`() {
        assertEquals(
            mapOf("refusalTable" to 40, "builds" to 19, "buildErrors" to 22, "configs" to 24, "refusals" to 67, "flows" to 71),
            vectors.keySet().filter { vectors.get(it).isJsonArray }.associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    @Test
    fun `constants and the refusal table`() {
        val c = vectors.getAsJsonObject("constants")
        val d = c.getAsJsonObject("domains")
        assertEquals(SocialRecovery.SCHEME, c.str("scheme"))
        assertEquals(
            listOf(SocialRecovery.DOMAIN_APPROVE, SocialRecovery.DOMAIN_WITHDRAW, SocialRecovery.DOMAIN_ACKNOWLEDGE, SocialRecovery.DOMAIN_BOND),
            listOf(d.str("approve"), d.str("withdraw"), d.str("acknowledge"), d.str("bond")),
        )
        assertEquals(
            listOf<Long>(
                SocialRecovery.MIN_GUARDIANS.toLong(), SocialRecovery.MAX_GUARDIANS.toLong(), SocialRecovery.MIN_THRESHOLD.toLong(),
                SocialRecovery.STATEMENT_WINDOW_MS, SocialRecovery.STATEMENT_TTL_MS, SocialRecovery.BOND_HOLD_MS, SocialRecovery.WAIT_MS,
                SocialRecovery.BOND_REFUND_PERCENT.toLong(), SocialRecovery.BOND_MIN_CREDITS, SocialRecovery.BOND_MAX_CREDITS,
            ),
            listOf("minGuardians", "maxGuardians", "minThreshold", "statementWindowMs", "statementTtlMs", "bondHoldMs", "waitMs", "bondRefundPercent", "bondMinCredits", "bondMaxCredits")
                .map { c.get(it).asLong },
        )
        assertEquals(
            group("refusalTable").map { RecoveryRefusalKind(it.str("kind"), it.strs("match"), it.str("reason")) },
            SocialRecovery.REFUSALS,
        )
    }

    @Test
    fun `helpers`() {
        val h = vectors.getAsJsonObject("helpers")
        for (c in h.getAsJsonArray("sha256").map { it.asJsonObject }) assertEquals(c.str("expected"), SocialRecovery.sha256(c.str("input")))
        for (c in h.getAsJsonArray("carryKeysHash").map { it.asJsonObject }) assertEquals(c.str("expected"), SocialRecovery.carryKeysHash(c.strs("carryKeys")))
        for (c in h.getAsJsonArray("epochOf").map { it.asJsonObject }) {
            val record = c.get("record").takeIf { it.isJsonObject }?.asJsonObject
            assertEquals(c.get("expected").asInt, SocialRecovery.epochOf(record, c.str("guardian")), c.str("name"))
        }
        for (c in h.getAsJsonArray("bondSplit").map { it.asJsonObject }) {
            val e = c.getAsJsonObject("expected")
            assertEquals(RecoveryBondSplit(e.get("refund").asLong, e.get("burnt").asLong), SocialRecovery.bondSplit(c.get("credits").asLong))
        }
        for (c in h.getAsJsonArray("recoveryIds").map { it.asJsonObject }) {
            val e = c.getAsJsonObject("expected")
            assertEquals(RecoveryIds(e.str("recordId"), e.str("newIdentity")), SocialRecovery.recoveryIds(c.str("publicKey")))
        }
    }

    /** A Gson value as an Activeledger JSON value (the txBody case's `$i`/`$o`), key order kept. */
    private fun al(el: JsonElement): JsonValue = when {
        el.isJsonObject -> JsonObject().also { o -> el.asJsonObject.entrySet().forEach { (k, v) -> o.put(k, al(v)) } }
        el.isJsonArray -> JsonArray().also { a -> el.asJsonArray.forEach { a.add(al(it)) } }
        el.isJsonNull -> JsonObject().putNull("v").get("v")
        el.asJsonPrimitive.isBoolean -> JsonObject().put("v", el.asBoolean).get("v")
        el.asJsonPrimitive.isNumber -> el.asBigDecimal.let { n ->
            if (n.stripTrailingZeros().scale() <= 0) JsonObject().put("v", n.toLong()).get("v") else JsonObject().put("v", n.toDouble()).get("v")
        }
        else -> JsonObject().put("v", el.asString).get("v")
    }!!

    private fun io(i: JsonObject, o: JsonObject?): JsonObject = JsonObject().put("i", i).also { if (o != null) it.put("o", o) }

    private fun build(builder: String, a: GsonObject): JsonObject = when (builder) {
        "setup" -> SocialRecovery.setupInput(a.str("owner"), a.strs("guardians"), a.get("threshold").asInt)
        "update" -> if (a.has("revert")) SocialRecovery.updateRevertInput(a.str("owner"))
        else SocialRecovery.updateInput(a.str("owner"), a.strs("guardians"), a.get("threshold").asInt)
        "disable" -> SocialRecovery.disableInput(a.str("owner"))
        "acknowledge" -> SocialRecovery.acknowledgeInput(a.str("guardian"), a.str("owner"), a.get("configVersion").asInt, a.str("setupUmid")).let { io(it.i, it.o) }
        "bond" -> SocialRecovery.bondInput(a.str("payer"), a.str("newPublicKey"), a.str("target"), a.get("credits").asLong, a.get("now").asLong)
        "releaseBond" -> SocialRecovery.releaseBondInput(a.str("payer"))
        "start" -> SocialRecovery.startInput(a.str("newPublicKey"), a.str("type"), a.str("target"), a.str("payer"), a.strs("carryKeys")).let { io(it.i, it.o) }
        "approve" -> SocialRecovery.approveInput(
            a.str("guardian"), a.str("record"), a.str("newPublicKey"), a.str("target"), a.strs("carryKeys"), a.get("epoch").asInt, a.get("now").asLong,
        ).let { io(it.i, it.o).put("body", it.body) }
        "cancel" -> SocialRecovery.cancelInput(a.str("owner"), a.str("record")).let { io(it.i, it.o) }
        "finalize" -> SocialRecovery.finalizeInput(a.str("record"), a.str("target")).let { io(it.i, it.o) }
        "expire" -> SocialRecovery.expireInput(a.str("record"), a.str("target")).let { io(it.i, it.o) }
        "txBody" -> SocialRecovery.txBody(
            a.str("contract"), a.str("namespace"), a.str("entry"), al(a.get("i")) as JsonObject,
            a.get("o").takeIf { it.isJsonObject }?.let { al(it) as JsonObject }, a.get("expire").asLong,
        )
        else -> fail("unknown builder $builder")
    }

    @Test
    fun `builds serialise to exactly the reference's bytes`() {
        for (c in group("builds")) {
            val got = Transactions.canonical(build(c.str("builder"), c.getAsJsonObject("args")))
            assertEquals(c.str("json"), got, c.str("name"))
            assertEquals(c.get("expected"), JsonParser.parseString(got), c.str("name"))
        }
    }

    @Test
    fun `build refusals carry the reference's message, before anything is signed`() {
        for (c in group("buildErrors")) {
            if (c.str("name") in inexpressible) continue
            val e = assertFailsWith<VarnirException>(c.str("name")) { build(c.str("builder"), c.getAsJsonObject("args")) }
            assertEquals(VarnirErrorCode.VALIDATION, e.code, c.str("name"))
            assertEquals(c.str("message"), e.message, c.str("name"))
        }
    }

    @Test
    fun `configs - the effective config, configured, acknowledged, protected`() {
        for (c in group("configs")) {
            val config = c.get("config").takeIf { it.isJsonObject }?.asJsonObject
            val name = c.str("name")
            assertEquals(c.get("effective"), SocialRecovery.effectiveConfig(config?.deepCopy(), c.get("now").asLong) ?: JsonNull.INSTANCE, name)
            assertEquals(c.get("configured").asBoolean, SocialRecovery.isConfigured(config), name)
            assertEquals(c.strs("acknowledged"), SocialRecovery.acknowledgedGuardians(config), name)
            assertEquals(c.get("protected").asBoolean, SocialRecovery.isProtected(config), name)
        }
    }

    @Test
    fun `refusals - the first matching kind wins`() {
        for (c in group("refusals")) {
            val got = SocialRecovery.recoveryRefusal(c.str("message"))
            val e = c.get("expected")
            if (e.isJsonNull) {
                assertEquals(null, got, c.str("name"))
            } else {
                assertEquals(e.asJsonObject.str("kind"), got?.kind, c.str("name"))
                assertEquals(e.asJsonObject.str("reason"), got?.reason, c.str("name"))
                assertEquals(got?.kind, SocialRecovery.recoveryRefusal(VarnirException(VarnirErrorCode.CONTRACT_REJECTED, c.str("message")))?.kind)
            }
        }
    }

    // ── flows: the client over faked ledger nodes ───────────────────────────

    private class Wire {
        val reads = mutableListOf<String>()
    }

    private fun transportFor(c: GsonObject, wire: Wire): FakeTransport {
        val gateway = ctx.getAsJsonArray("gateways")[0].asString
        val t = FakeTransport { _, _ -> ctx.get("txReply").toString() }
        t.streamHandler = { node, body ->
            assertFalse(node.startsWith(gateway), "recovery never reads a gateway")
            val want = JsonParser.parseString(body).asJsonObject.getAsJsonArray("\$streams").map { it.asString }
            synchronized(wire) { want.forEach { if (it !in wire.reads) wire.reads.add(it) } }
            val served = c.getAsJsonObject("perNode").get(node) ?: c.get("docs")
            if (served.isJsonPrimitive && served.asString == "down") 500 to "down"
            else 200 to GsonArray().also { out -> served.asJsonArray.filter { it.asJsonObject.str("_id") in want }.forEach { out.add(it) } }.toString()
        }
        return t
    }

    private fun configFor(c: GsonObject): NetworkConfig {
        val opts = c.getAsJsonObject("options")
        val nodes = opts.getAsJsonArray("nodes")?.map { it.asString } ?: ctx.strs("nodes")
        val base = VarnirNetworks.get()
        val contracts = if (opts.has("noRecoveryContract")) base.contracts - "recovery" else base.contracts + ("recovery" to ctx.str("contract"))
        return base.copy(ledgerNodes = nodes, gateways = ctx.strs("gateways"), contracts = contracts)
    }

    private fun run(c: GsonObject, transport: FakeTransport): JsonElement {
        val a = c.getAsJsonObject("args")
        val cfg = configFor(c)
        if (c.str("client") == "static") {
            val s = SocialRecovery.startRecovery(
                a.str("privateKey"), a.str("target"), a.str("payer"), a.getAsJsonArray("carryKeys")?.map { it.asString } ?: emptyList(),
                config = cfg, transport = transport,
            )
            return GsonObject().apply {
                addProperty("recordId", s.recordId); addProperty("newIdentity", s.newIdentity); addProperty("umid", s.umid)
                addProperty("clientIdentity", s.client.identity)
            }
        }
        val who = ctx.getAsJsonObject(c.str("client"))
        val client = VarnirClient(
            identity = who.str("identity"), config = cfg, privateKey = who.str("privateKey"), transport = transport,
            allowSingleNodeRecoveryReads = c.getAsJsonObject("options").get("allowSingleNodeRecoveryReads")?.asBoolean == true,
        )
        fun umid(s: String) = JsonPrimitive(s)
        return when (c.str("method")) {
            "setupRecovery" -> umid(client.setupRecovery(a.strs("guardians"), a.get("threshold").asInt))
            "updateRecovery" -> umid(if (a.has("revert")) client.revertRecoveryUpdate() else client.updateRecovery(a.strs("guardians"), a.get("threshold").asInt))
            "disableRecovery" -> umid(client.disableRecovery())
            "cancelRecovery" -> umid(client.cancelRecovery(a.str("recordId")))
            "acknowledgeGuardian" -> umid(
                a.getAsJsonObject("expected")?.let { e -> client.acknowledgeGuardian(a.str("owner"), e.get("version").asInt, e.str("setupUmid")) }
                    ?: client.acknowledgeGuardian(a.str("owner")),
            )
            "getRecoveryBond" -> client.getRecoveryBond()?.let { JsonPrimitive(it) } ?: JsonNull.INSTANCE
            "bondRecovery" -> umid(client.bondRecovery(a.str("newPublicKey"), a.str("target"), a.get("credits")?.asLong))
            "releaseRecoveryBond" -> umid(client.releaseRecoveryBond())
            "getRecoveryConfig" -> client.getRecoveryConfig(a.get("identity")?.asString)?.raw ?: JsonNull.INSTANCE
            "approveRecovery" -> umid(client.approveRecovery(a.str("recordId")))
            "finalizeRecovery" -> umid(client.finalizeRecovery())
            "expireRecovery" -> umid(client.expireRecovery())
            "getRecovery" -> client.getRecovery(a.get("recordId")?.asString)?.let { r -> r.raw.deepCopy().also { it.addProperty("id", r.id) } } ?: JsonNull.INSTANCE
            else -> fail("unknown method ${c.str("method")}")
        }
    }

    @Test
    fun `flows - the exact bodies, the node reads, the answer or the refusal`() {
        for (c in group("flows")) {
            val name = c.str("name")
            val wire = Wire()
            val transport = transportFor(c, wire)
            val expected = c.getAsJsonObject("expected")
            if (expected.has("error")) {
                val err = expected.getAsJsonObject("error")
                val e = assertFailsWith<VarnirException>(name) { run(c, transport) }
                assertEquals(err.str("code"), e.code.name, "$name: ${e.message}")
                assertEquals(err.get("retryable").asBoolean, e.retryable, name)
            } else {
                assertEquals(expected.get("result"), run(c, transport), name)
            }
            assertEquals(expected.getAsJsonArray("reads").map { it.asString }, wire.reads, name)
            val posts = transport.requests.zip(transport.bodies).map { (url, body) -> GsonObject().apply { addProperty("node", url); addProperty("body", body) } }
            assertEquals(expected.getAsJsonArray("posts").map { it.asJsonObject }, posts, name)
        }
    }

    @Test
    fun `startRecovery returns a session client with the same config, key and transport`() {
        val c = group("flows").first { it.str("name") == "start" }
        val wire = Wire()
        val transport = transportFor(c, wire)
        val cfg = configFor(c)
        val s = SocialRecovery.startRecovery(ctx.party("newKey").str("privateKey"), ctx.party("owner").str("identity"), ctx.party("payer").str("identity"), config = cfg, transport = transport)
        assertEquals(ctx.str("recordId"), s.client.identity)
        assertEquals(cfg, s.client.config)
        assertTrue(s.client.transport === transport)
    }

    @Test
    fun `acknowledgeGuardian takes both expected values or neither`() {
        val c = group("flows").first { it.str("name") == "acknowledge" }
        val transport = transportFor(c, Wire())
        val g = ctx.party("guardian")
        val client = VarnirClient(identity = g.str("identity"), config = configFor(c), privateKey = g.str("privateKey"), transport = transport)
        assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { client.acknowledgeGuardian(ctx.party("owner").str("identity"), 1) }.code)
        assertTrue(transport.streamCalls.isEmpty() && transport.bodies.isEmpty())
    }
}
