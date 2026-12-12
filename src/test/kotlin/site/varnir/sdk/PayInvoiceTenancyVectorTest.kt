package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cross-language conformance for paying a TENANCY invoice, or paying as a tenancy member: `pay-invoice-tenancy.json`
 * is generated FROM `@varnir/chain-client` by `generate-pay-invoice-tenancy.ts` (in the Python SDK's `tests/vectors`,
 * see `README-pay-invoice.md` beside it) and copied in at build time (see `build.gradle.kts`). The `json` strings are
 * the exact signed bytes.
 */
class PayInvoiceTenancyVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("pay-invoice-tenancy.json")
            ?: error("pay-invoice-tenancy.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonObject.str(name: String): String = get(name).asString

    private fun JsonElement?.objOrNull(): JsonObject? = if (this == null || isJsonNull) null else asJsonObject

    private fun JsonObject.strOrNull(name: String): String? = get(name).let { if (it == null || it.isJsonNull) null else it.asString }

    private fun refusal(r: PayInvoiceRefusal?): JsonObject? = r?.let {
        JsonObject().also { o -> o.addProperty("code", it.code.name); o.addProperty("message", it.message) }
    }

    @Test
    fun `every vector case is driven`() {
        assertEquals(
            mapOf(
                "builds" to 5, "docChecks" to 9, "funds" to 4, "payerTenancy" to 20,
                "memberHere" to 5, "approvals" to 18, "creatorShard" to 8, "unpriceable" to 12,
            ),
            vectors.keySet().associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    @Test
    fun `untagged and member payinvoice transactions are the signed bytes`() {
        var members = 0
        for (c in group("builds")) {
            val i = c.getAsJsonObject("input")
            val name = c.str("name")
            if (!i.has("tenantId")) {
                val tx = Invoices.payTx(
                    contract = i.str("contract"), payer = i.str("payer"), invoice = i.str("invoice"),
                    wallet = i.str("wallet"), creator = i.str("creator"), network = i.str("network"),
                    token = i.str("token"), amount = i.str("amount"), namespace = i.str("namespace"),
                    fixedExpireAt = c.get("expireAt").asLong, invoiceTenant = i.strOrNull("invoiceTenant"),
                )
                assertEquals(c.str("json"), Transactions.canonical(tx), name)
            } else {
                members++
                val built = Invoices.memberPayTx(
                    contract = i.str("contract"), payer = i.str("payer"), invoice = i.str("invoice"),
                    wallet = i.str("wallet"), creator = i.str("creator"), network = i.str("network"),
                    token = i.str("token"), amount = i.str("amount"), tenantId = i.str("tenantId"),
                    master = i.get("master").objOrNull(), payerState = i.get("payerState").objOrNull(),
                    expire = c.get("expireAt").asLong, parent = i.get("parent").objOrNull(),
                    namespace = i.str("namespace"), now = c.get("now").asLong, invoiceTenant = i.strOrNull("invoiceTenant"),
                )
                assertEquals(c.str("json"), Transactions.canonical(built.tx), name)
                assertEquals(c.str("payerFee"), built.quote.fee, name)
                assertEquals(c.str("payerShard"), built.shardId, name)
                assertEquals(c.str("entryLabel"), built.entryLabel, name)
            }
        }
        assertEquals(4, members)
    }

    @Test
    fun `docChecks are payInvoiceDocProblem with tenancy true`() {
        for (c in group("docChecks")) {
            val name = c.str("name")
            val doc = Invoices.payInvoiceDocProblem(
                c.str("invoiceId"), c.str("payer"), c.getAsJsonObject("invoice"), c.get("now").asLong, tenancy = true,
            )
            val expected = c.get("expected").objOrNull()
            val fields = c.get("expectedFields").objOrNull()
            if (doc.refusal != null) {
                assertNull(fields, name)
                assertEquals(expected?.let { it.str("code") to it.str("message") }, doc.refusal.code.name to doc.refusal.message, name)
            } else {
                assertNull(expected, name)
                val f = doc.fields!!
                assertNotNull(fields, name)
                assertEquals(
                    listOf("wallet", "creator", "network", "token", "amount", "kind").map { fields.str(it) },
                    listOf(f.wallet, f.creator, f.network, f.token, f.amount, f.kind.wire),
                    name,
                )
                assertEquals(fields.strOrNull("tenantId"), f.tenantId, name)
                assertEquals(fields.get("fees").objOrNull(), f.fees, name)
            }
        }
    }

    @Test
    fun `the hub-only form still refuses a tenancy invoice`() {
        val c = group("docChecks").first { it.str("name") == "tenancy" }
        val doc = Invoices.payInvoiceDocProblem(c.str("invoiceId"), c.str("payer"), c.getAsJsonObject("invoice"), c.get("now").asLong)
        assertEquals(VarnirErrorCode.VALIDATION, doc.refusal!!.code)
    }

    @Test
    fun `funds cover the amount plus the payer fee`() {
        for (c in group("funds")) {
            val f = c.getAsJsonObject("fields")
            val fields = PayInvoiceFields("", "", f.str("network"), f.str("token"), f.str("amount"), f.strOrNull("key"))
            val got = Invoices.payInvoiceFundsProblem(
                c.str("invoiceId"), fields, c.get("wallet").objOrNull(), c.get("payerDoc").objOrNull(), c.str("payerFee"),
            )
            assertEquals(c.get("expected").objOrNull(), refusal(got), c.str("name"))
        }
    }

    @Test
    fun `payerTenancy decides who pays and whose tag`() {
        for (c in group("payerTenancy")) {
            val got = Invoices.payInvoicePayerTenancy(
                c.getAsJsonObject("invoice"), c.str("payer"), c.get("payerDoc").objOrNull(), c.get("at").asLong,
                named = c.strOrNull("named"), recordMasterGiven = c.has("recordMaster"),
                recordMaster = c.get("recordMaster").objOrNull(),
            )
            val shape = JsonObject()
            when {
                got.error != null -> shape.add("error", refusal(got.error))
                got.lookup != null -> shape.addProperty("lookup", got.lookup)
                else -> {
                    shape.addProperty("tenantId", got.tenantId)
                    shape.addProperty("named", got.named)
                }
            }
            assertEquals(c.getAsJsonObject("expected").normalised(), shape.normalised(), c.str("name"))
        }
    }

    // Gson drops a null from the expected shape; compare with `tenantId: null` made explicit on both.
    private fun JsonObject.normalised(): JsonObject = JsonObject().also { out ->
        for ((k, v) in entrySet()) out.add(k, v)
        if (has("named") && !has("tenantId")) out.add("tenantId", com.google.gson.JsonNull.INSTANCE)
    }

    @Test
    fun `memberHere refuses a caller that cannot name a tenancy`() {
        for (c in group("memberHere")) {
            val got = Invoices.payInvoiceMemberHereProblem(c.get("payerDoc").objOrNull(), c.get("at").asLong)
            assertEquals(c.get("expected").objOrNull(), refusal(got), c.str("name"))
        }
    }

    @Test
    fun `approvals never raise a payment that names a tenancy`() {
        for (c in group("approvals")) {
            val k = c.get("key").objOrNull()
            val g = c.getAsJsonObject("give")
            val key = k?.let { PayInvoiceKey(it.get("stake").asInt, it.strOrNull("hash"), it.get("policy").objOrNull()) }
            val got = Invoices.payInvoiceApprovalProblem(
                c.get("payerDoc").objOrNull(), key, g.str("network"), g.str("token"), g.str("amount"),
                c.get("tagged").asBoolean, c.get("tenancyInvoice").asBoolean,
            )
            assertEquals(c.get("expected").objOrNull(), refusal(got), c.str("name"))
        }
    }

    @Test
    fun `creatorShard is the shard the contract proves`() {
        for (c in group("creatorShard")) {
            val streams = c.getAsJsonObject("streams")
            val shape = JsonObject()
            try {
                val shard = InvoiceTenancy.creatorShard(c.str("tenantId"), c.str("creator")) { id -> streams.get(id).objOrNull() }
                shape.addProperty("id", shard.id)
            } catch (e: InvoiceShardException) {
                shape.addProperty("error", e.message)
            }
            assertEquals(c.getAsJsonObject("expected"), shape, c.str("name"))
        }
    }

    @Test
    fun `unpriceable says why the tenancy cannot price a payment now`() {
        var priced = 0
        for (c in group("unpriceable")) {
            val got = InvoiceTenancy.unpriceable(c.getAsJsonObject("state"), c.str("tenantId"), c.get("now").asLong)
            assertEquals(c.strOrNull("expected"), got, c.str("name"))
            if (got == null) priced++
        }
        assertTrue(priced > 0)
    }
}
