package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cross-language conformance against the TypeScript client.
 *
 * `core.json` is generated FROM `@varnir/chain-client` and is **the same file
 * the Python SDK reads** - it is copied in from the Python SDK at build
 * time rather than duplicated in this tree, so there is exactly one set of
 * vectors and all three implementations are pinned to it.
 *
 * A failure here means this port and the reference disagree. In every area
 * these vectors cover, a disagreement is a real defect: a wrong raw amount
 * moves the wrong money, a wrong ledger code addresses a different asset, and
 * a wrong error code makes a caller branch the wrong way.
 */
class VectorConformanceTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("core.json")
            ?: error(
                "core.json missing. It is copied from the Python SDK at " +
                    "build time - run from the SDK root so the relative " +
                    "path resolves."
            )
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    @Test
    fun `chain table is networks json`() {
        // The shipped registry is the file generate.ts wrote from
        // @varnir/network-codes, byte for byte, and the table holds exactly
        // what it says - and what the old hand table said, in its order.
        val generated = java.io.File("vectors/networks.json").readText(Charsets.UTF_8)
        assertEquals(generated, Networks.networksJson())
        assertEquals(Networks.chainsFromRegistry(generated), Networks.CHAINS)
        assertEquals(
            listOf(
                Networks.ChainConfig("sep", "Ethereum Sepolia", "SEP", "eth", "ETH", 18, "100000000000000"),
                Networks.ChainConfig("niles", "Tron Nile", "TRX-NILE", "trx", "TRX", 6, "1100000"),
                Networks.ChainConfig("tbnb", "BNB Smart Chain Testnet", "tBNB", "eth", "BNB", 18, "500000000000000"),
                Networks.ChainConfig("base-sepolia", "Base Sepolia", "base-sepolia", "eth", "ETH", 18, "720000000000000"),
                Networks.ChainConfig("arb-sepolia", "Arbitrum Sepolia", "arb-sepolia", "eth", "ETH", 18, "1800000000000000"),
                Networks.ChainConfig("polygon-amoy", "Polygon Amoy", "polygon-amoy", "eth", "POL", 18, "24000000000000000"),
                // Bitcoin Signet. Testnet4 is on hold (disabled) since 2026-10-02, so it is not a chain.
                Networks.ChainConfig("btc-signet", "Bitcoin Signet", "btc-signet", "btc", "BTC", 8, "0"),
            ),
            Networks.CHAINS.values.toList(),
        )
        assertEquals(listOf("sep", "niles", "tbnb", "base-sepolia", "arb-sepolia", "polygon-amoy", "btc-signet"), VarnirNetworks.get().chains)
    }

    @Test
    fun `Base Sepolia is a named chain with its own code on the ledger`() {
        // Gate G5 (2026-09-29): the first Phase C pool.
        assertEquals("base-sepolia", Networks.BASE_SEPOLIA)
        assertEquals("base-sepolia", Networks.toLedgerCode("BASE-SEPOLIA"))
        assertEquals("BASE-SEPOLIA", Networks.toRegistryNetworkKey(Networks.BASE_SEPOLIA))
        assertEquals("eth", Networks.CHAINS.getValue(Networks.BASE_SEPOLIA).poolSymbol)
    }

    @Test
    fun `Arbitrum Sepolia is a named chain with its own code on the ledger`() {
        assertEquals("arb-sepolia", Networks.ARB_SEPOLIA)
        assertEquals("arb-sepolia", Networks.toLedgerCode("ARB-SEPOLIA"))
        assertEquals("eth", Networks.CHAINS.getValue(Networks.ARB_SEPOLIA).poolSymbol)
    }

    @Test
    fun `Polygon Amoy is a named chain with its own code on the ledger`() {
        assertEquals("polygon-amoy", Networks.POLYGON_AMOY)
        assertEquals("polygon-amoy", Networks.toLedgerCode("POLYGON-AMOY"))
        assertEquals("POL", Networks.CHAINS.getValue(Networks.POLYGON_AMOY).nativeSymbol)
    }

    @Test
    fun `an enabled production entry is not a chain`() {
        // generate.ts lists enabled TESTNET entries with a pool; the port must too.
        val doc = Gson().fromJson(Networks.networksJson(), JsonObject::class.java)
        for (n in doc.getAsJsonArray("networks")) {
            val o = n.asJsonObject
            if (o.get("canonical").asString == "eth") o.addProperty("enabled", true)
        }
        assertTrue("eth" !in Networks.chainsFromRegistry(doc.toString()))
    }

    @Test
    fun `toRawAmount matches TypeScript`() {
        val cases = vectors.getAsJsonArray("toRawAmount")
        assertTrue(cases.size() > 0, "vectors present")
        for (element in cases) {
            val case = element.asJsonObject
            val amount = case.get("amount").asString
            val decimals = case.get("decimals").asInt
            assertEquals(
                case.get("expected").asString,
                Amounts.toRaw(amount, decimals),
                "toRaw($amount, $decimals)",
            )
        }
    }

    @Test
    fun `fromRawAmount matches TypeScript`() {
        for (element in vectors.getAsJsonArray("fromRawAmount")) {
            val case = element.asJsonObject
            val raw = case.get("raw").asString
            val decimals = case.get("decimals").asInt
            assertEquals(
                case.get("expected").asString,
                Amounts.fromRaw(raw, decimals),
                "fromRaw($raw, $decimals)",
            )
        }
    }

    @Test
    fun `chain config matches TypeScript`() {
        for (element in vectors.getAsJsonArray("chains")) {
            val case = element.asJsonObject
            val config = Networks.chainConfig(case.get("alias").asString)
            assertEquals(case.get("ledgerCode").asString, config.ledgerCode)
            assertEquals(case.get("nativeDecimals").asInt, config.nativeDecimals)
            assertEquals(case.get("nativeSymbol").asString, config.nativeSymbol)
            assertEquals(
                case.get("nativeSendGasReserve").asString,
                config.nativeSendGasReserve,
            )
        }
    }

    @Test
    fun `toLedgerCode matches TypeScript including the mixed-case tBNB`() {
        // If this ever "tidies" to TBNB it is addressing a different asset.
        for (element in vectors.getAsJsonArray("toLedgerCode")) {
            val case = element.asJsonObject
            assertEquals(
                case.get("expected").asString,
                Networks.toLedgerCode(case.get("input").asString),
                "toLedgerCode(${case.get("input").asString})",
            )
        }
    }

    @Test
    fun `error classification matches TypeScript, branch order included`() {
        for (element in vectors.getAsJsonArray("classifyRejectionMessage")) {
            val case = element.asJsonObject
            val message = case.get("message").asString
            assertEquals(
                case.get("expected").asString,
                Errors.classifyRejectionMessage(message).name,
                "classify($message)",
            )
        }
    }

    @Test
    fun `repeat refusals parse like TypeScript`() {
        for (element in vectors.getAsJsonArray("repeatRefusals")) {
            val case = element.asJsonObject
            val message = case.get("message").asString
            val got = Errors.parseRepeatRefusal(message)
            val prior = case.get("prior")

            if (prior == null || prior.isJsonNull) {
                assertEquals(null, got, message)
                continue
            }

            val priorObject = prior.asJsonObject
            val expectedUmid = priorObject.get("priorUmid").asString
            val expectedAt = priorObject.get("priorAt").asString
            assertEquals(expectedUmid to expectedAt, got, message)

            val err = VarnirException(Errors.classifyRejectionMessage(message), message)
            assertEquals(VarnirErrorCode.REPEAT_PAYMENT, err.code)
            assertEquals(expectedUmid, err.priorUmid)
            assertEquals(expectedAt, err.priorAt)
        }
    }

    @Test
    fun `only NODE_UNREACHABLE is blindly retryable`() {
        // Retrying anything else unchanged just repeats the rejection - and
        // retrying a send rebuilds with a fresh expiry, which is a second
        // payment rather than a retry.
        assertTrue(VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "x").retryable)
        assertTrue(!VarnirException(VarnirErrorCode.INSUFFICIENT_BALANCE, "x").retryable)
    }

    @Test
    fun `an amount that rounds to zero is refused`() {
        // A transfer of nothing that looks like it succeeded is worse than an
        // error, so this throws rather than returning "0".
        assertFailsWith<IllegalArgumentException> { Amounts.toRaw("0.1", 0) }
    }

    @Test
    fun `excess precision is refused even when the extra digits are zeros`() {
        assertFailsWith<IllegalArgumentException> { Amounts.toRaw("1.0000001", 6) }
    }

    @Test
    fun `a negative amount is refused`() {
        // Direction is which way a transfer goes, not a sign on the number.
        assertFailsWith<IllegalArgumentException> { Amounts.toRaw("-1", 6) }
    }

    @Test
    fun `fromRaw passes a non-numeric value through rather than throwing`() {
        // Display-side: a caller rendering a balance would rather show what the
        // ledger said than crash a page over one unexpected field.
        assertEquals("unexpected", Amounts.fromRaw("unexpected", 6))
    }
}
