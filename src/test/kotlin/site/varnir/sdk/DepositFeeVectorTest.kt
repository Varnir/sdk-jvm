package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Cross-language conformance for the tenant deposit fee: `deposit-fee.json` is generated FROM `@varnir/chain-client`
 * by `generate-deposit-fee.ts` (in the Python SDK's `tests/vectors`) and copied in at build time (see
 * `build.gradle.kts`).
 */
class DepositFeeVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("deposit-fee.json")
            ?: error("deposit-fee.json missing. It is copied from the Python SDK at build time.")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun group(name: String) = vectors.getAsJsonArray(name).map { it.asJsonObject }

    private fun JsonElement?.objOrNull(): JsonObject? = if (this != null && isJsonObject) asJsonObject else null

    @Test
    fun `every vector case is driven`() {
        assertEquals(33, group("quotes").size)
        assertEquals(43, group("charged").size)
        assertEquals(32, group("parses").size)
    }

    @Test
    fun `quotes match TypeScript`() {
        for (c in group("quotes")) {
            val run = { TenantTag.quoteDepositFee(c.get("rule").objOrNull(), c.get("assetKey").asString, c.get("amount").asString, c.get("first").asBoolean) }
            val expected = c.get("expected")
            if (expected.isJsonPrimitive) assertEquals(expected.asString, run(), c.get("name").asString)
            else assertFailsWith<IllegalArgumentException>(c.get("name").asString) { run() }
        }
    }

    @Test
    fun `charged matches TypeScript`() {
        for (c in group("charged")) {
            val got = TenantTag.depositFeeCharged(
                c.get("wallet").objOrNull(), c.get("current").objOrNull(), c.get("ceiling").objOrNull(),
                c.get("assetKey").asString, c.get("amount").asString,
            )
            assertEquals(c.get("expected").asString, got, c.get("name").asString)
        }
    }

    @Test
    fun `parses match TypeScript`() {
        for (c in group("parses")) {
            assertEquals(c.get("expected").objOrNull(), TenantTag.parseDepositFeeRule(c.get("state").objOrNull()), c.get("name").asString)
        }
    }
}
