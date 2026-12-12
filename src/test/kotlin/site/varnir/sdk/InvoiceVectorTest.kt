package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Cross-language conformance for invoices on the ledger: `invoices.json` is generated FROM `@varnir/chain-client`
 * (the TypeScript SDK's `src/invoices.ts`) by `generate-invoices.ts` (in the Python SDK's `tests/vectors`) and
 * copied in at build time (see `build.gradle.kts`). The `json` strings are the exact signed bytes: the builders'
 * output must reproduce them character for character.
 */
class InvoiceVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("invoices.json")
            ?: error("invoices.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonObject.str(name: String): String = get(name).asString

    private fun JsonObject.strOrNull(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString

    private fun JsonElement?.orNull(): String? = if (this == null || isJsonNull) null else asString

    @Test
    fun `every vector case is driven`() {
        assertEquals(
            mapOf("ids" to 3, "indexKeys" to 11, "nextFree" to 16, "creates" to 3, "cancels" to 1, "refusals" to 8),
            vectors.keySet().associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    @Test
    fun `invoice ids match`() {
        for (c in group("ids")) assertEquals(c.str("expected"), Invoices.idOf(c.str("umid")), c.str("umid"))
    }

    @Test
    fun `index keys match`() {
        for (c in group("indexKeys")) {
            assertEquals(
                c.str("expected"),
                Invoices.indexKey(c.str("network"), c.strOrNull("token"), c.str("amount")),
                c.str("name"),
            )
        }
    }

    @Test
    fun `next free amounts match, huge amounts included`() {
        for (c in group("nextFree")) {
            val got = Invoices.nextFreeAmount(
                c.get("wallet"), c.str("network"), c.strOrNull("token"), c.str("amount"), c.get("now").asLong,
            )
            assertEquals(c.get("expected").orNull(), got, c.str("name"))
        }
    }

    @Test
    fun `create transactions are the signed bytes`() {
        for (c in group("creates")) {
            val i = c.getAsJsonObject("input")
            val tx = Invoices.createTx(
                contract = i.str("contract"),
                creator = i.str("creator"),
                wallet = i.str("wallet"),
                network = i.str("network"),
                token = i.str("token"),
                amount = i.str("amount"),
                expires = i.get("expires").asLong,
                namespace = i.str("namespace"),
                fixedExpireAt = c.get("expireAt").asLong,
            )
            // The key order IS the signed bytes: pinned against the reference's own serialisation.
            assertEquals(c.str("json"), Transactions.canonical(tx), c.str("name"))
        }
    }

    @Test
    fun `cancel transactions are the signed bytes`() {
        for (c in group("cancels")) {
            val i = c.getAsJsonObject("input")
            val tx = Invoices.cancelTx(
                contract = i.str("contract"),
                creator = i.str("creator"),
                invoice = i.str("invoice"),
                wallet = i.str("wallet"),
                namespace = i.str("namespace"),
                fixedExpireAt = c.get("expireAt").asLong,
            )
            assertEquals(c.str("json"), Transactions.canonical(tx), c.str("name"))
        }
    }

    @Test
    fun `an amount-taken refusal names the next free amount`() {
        for (c in group("refusals")) {
            assertEquals(c.get("expected").orNull(), Invoices.parseAmountTaken(c.str("message")), c.str("message"))
        }
    }

    @Test
    fun `an index key and a token use the whole string`() {
        assertEquals("0xAB\n", Invoices.tokenKey("0xAB\n"))
        assertNull(Invoices.parseAmountTaken(null))
    }
}
