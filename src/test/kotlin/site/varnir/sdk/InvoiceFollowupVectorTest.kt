package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.activeledger.sdk.json.JsonObject as AlJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-language conformance for the ledger-invoice follow-ups: `invoices-followups.json` is generated FROM
 * `@varnir/chain-client` by `generate-invoices-followups.ts` (in the Python SDK's `tests/vectors`) and copied in
 * at build time (see `build.gradle.kts`). The `json` strings are exact bytes: the builders' output must reproduce
 * them character for character.
 */
class InvoiceFollowupVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("invoices-followups.json")
            ?: error("invoices-followups.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonObject.str(name: String): String = get(name).asString

    @Test
    fun `every vector case is driven`() {
        assertEquals(
            mapOf("entryUmids" to 2, "invoiceTerms" to 9, "tenancyCreates" to 2, "depositMinimums" to 22),
            vectors.keySet().associateWith { vectors.getAsJsonArray(it).size() },
        )
    }

    /** The hub create a vector's `$tx` describes, rebuilt with this SDK's builder. */
    private fun rebuild(tx: JsonObject): AlJsonObject {
        val owner = tx.getAsJsonObject("\$i").getAsJsonObject("owner")
        val inv = owner.getAsJsonObject("invoice")
        return Invoices.createTx(
            contract = tx.str("\$contract"),
            creator = owner.str("\$stream"),
            wallet = tx.getAsJsonObject("\$o").getAsJsonObject("wallet").str("\$stream"),
            network = inv.str("network"),
            token = inv.str("token"),
            amount = inv.str("amount"),
            expires = inv.get("expires").asLong,
            namespace = tx.str("\$namespace"),
            fixedExpireAt = tx.get("\$expire").asLong,
        )
    }

    @Test
    fun `entry umids are the two build rules over the exact bytes`() {
        for (c in group("entryUmids")) {
            val entry = c.getAsJsonObject("entry")
            val tx = rebuild(entry.getAsJsonObject("\$tx"))
            val signed = Transactions.canonical(tx)
            val sigs = entry.getAsJsonObject("\$sigs")
            val (key, sig) = sigs.entrySet().single().let { it.key to it.value.asString }
            // This SDK's serialiser gives the vector's bytes for the same entry in the same key order.
            val sent = Transactions.canonical(AlJsonObject().put("\$tx", tx).put("\$sigs", AlJsonObject().put(key, sig)))
            assertEquals(c.str("json"), sent, c.str("name"))
            val expected = c.getAsJsonArray("expected").map { it.asString }
            assertEquals(expected, Invoices.entryUmidCandidates(signed, sent), c.str("name"))
        }
    }

    private fun feesJson(fees: InvoiceFees): JsonObject {
        fun terms(t: InvoiceFeeTerms) = JsonObject().apply {
            addProperty("bps", t.bps)
            addProperty("min", t.min)
            addProperty("flat", t.flat)
        }
        return JsonObject().apply {
            add("service", terms(fees.service))
            add("deposit", fees.deposit?.let { terms(it) } ?: com.google.gson.JsonNull.INSTANCE)
        }
    }

    @Test
    fun `tenancy invoice terms match, errors included`() {
        for (c in group("invoiceTerms")) {
            val run = runCatching {
                Invoices.invoiceTermsFor(c.get("master"), c.get("version").asInt, c.str("network"), c.str("token"))
            }
            if (c.has("error")) {
                val e = run.exceptionOrNull()
                assertTrue(e is IllegalArgumentException, c.str("name"))
                assertEquals(c.str("error"), e.message, c.str("name"))
            } else {
                assertEquals(c.get("expected"), feesJson(run.getOrThrow()), c.str("name"))
            }
        }
    }

    @Test
    fun `member-signed tenancy creates match byte for byte`() {
        for (c in group("tenancyCreates")) {
            val input = c.getAsJsonObject("input")
            val t = input.getAsJsonObject("tenant")
            val feesIn = t.getAsJsonObject("fees")
            fun terms(o: JsonObject) = InvoiceFeeTerms(o.get("bps").asInt, o.str("min"), o.str("flat"))
            val deposit = feesIn.get("deposit")
            val fees = InvoiceFees(
                terms(feesIn.getAsJsonObject("service")),
                if (deposit == null || deposit.isJsonNull) null else terms(deposit.asJsonObject),
            )
            val tx = Invoices.createTx(
                contract = input.str("contract"),
                creator = input.str("creator"),
                wallet = input.str("wallet"),
                network = input.str("network"),
                token = input.str("token"),
                amount = input.str("amount"),
                expires = input.get("expires").asLong,
                namespace = input.str("namespace"),
                fixedExpireAt = c.get("expireAt").asLong,
                tenant = InvoiceTenant(t.str("id"), t.get("version").asInt, t.str("shardId"), fees, t.get("memberSigned").asBoolean),
            )
            // As createInvoice does: `$r.tenant` appended after `$expire`.
            tx.put("\$r", AlJsonObject().put("tenant", t.str("id")))
            assertEquals(c.str("json"), Transactions.canonical(tx), c.str("name"))
            assertEquals(c.get("expected"), JsonParser.parseString(Transactions.canonical(tx)), c.str("name"))
        }
    }

    @Test
    fun `deposit minimums match`() {
        for (c in group("depositMinimums")) {
            // This SDK's chain table agrees with the reference's where it carries the chain (it has no Bitcoin).
            Networks.CHAINS[c.str("chain")]?.let { cfg ->
                assertEquals(c.str("ledgerCode"), cfg.ledgerCode, c.str("name"))
                assertEquals(c.str("label"), cfg.label, c.str("name"))
            }
            val expected = c.get("expected").takeIf { !it.isJsonNull }?.asString
            val got = Invoices.ledgerInvoiceMinimumProblem(
                c.str("ledgerCode"), c.str("label"), c.str("token"), c.str("symbol"), c.get("decimals").asInt,
                c.str("amountRaw"),
            )
            assertEquals(expected, got, c.str("name"))
        }
    }
}
