package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-language conformance for paying a hub ledger invoice from a balance: `pay-invoice.json` is generated FROM
 * `@varnir/chain-client` by `generate-pay-invoice.ts` (in the Python SDK's `tests/vectors`, see
 * `README-pay-invoice.md` beside it) and copied in at build time (see `build.gradle.kts`). The `json` strings are
 * the exact signed bytes.
 */
class PayInvoiceVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("pay-invoice.json")
            ?: error("pay-invoice.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonObject.str(name: String): String = get(name).asString

    private fun JsonElement?.objOrNull(): JsonObject? = if (this == null || isJsonNull) null else asJsonObject

    @Test
    fun `every vector case is driven`() {
        assertEquals(
            mapOf("builds" to 3, "checks" to 41),
            vectors.keySet().associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    @Test
    fun `payinvoice transactions are the signed bytes`() {
        for (c in group("builds")) {
            val i = c.getAsJsonObject("input")
            val tx = Invoices.payTx(
                contract = i.str("contract"),
                payer = i.str("payer"),
                invoice = i.str("invoice"),
                wallet = i.str("wallet"),
                creator = i.str("creator"),
                network = i.str("network"),
                token = i.str("token"),
                amount = i.str("amount"),
                namespace = i.str("namespace"),
                fixedExpireAt = c.get("expireAt").asLong,
            )
            assertEquals(c.str("json"), Transactions.canonical(tx), c.str("name"))
        }
    }

    @Test
    fun `refusals before anything is signed`() {
        var refused = 0
        for (c in group("checks")) {
            val name = c.str("name")
            val expected = c.get("expected").objOrNull()
            val expectedFields = c.get("expectedFields").objOrNull()
            val invoiceId = c.str("invoiceId")
            val doc = Invoices.payInvoiceDocProblem(invoiceId, c.str("payer"), c.getAsJsonObject("invoice"), c.get("now").asLong)
            var got: Pair<String, String>? = null
            if (doc.refusal != null) {
                got = doc.refusal.code.name to doc.refusal.message
                assertEquals(null, expectedFields, name)
            } else {
                val f = doc.fields!!
                assertEquals(
                    listOf("wallet", "creator", "network", "token", "amount").map { expectedFields!!.str(it) },
                    listOf(f.wallet, f.creator, f.network, f.token, f.amount),
                    name,
                )
                Invoices.payInvoiceFundsProblem(invoiceId, f, c.get("wallet").objOrNull(), c.get("payerDoc").objOrNull())
                    ?.let { got = it.code.name to it.message }
            }
            assertEquals(expected?.let { it.str("code") to it.str("message") }, got, name)
            if (expected != null) refused++
        }
        assertTrue(refused > 0)
    }
}
