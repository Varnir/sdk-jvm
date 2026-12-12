package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bitcoin conformance. `bitcoin.json` is generated FROM `@varnir/btc-core` and
 * the network registry (`generate-bitcoin.ts`). A failure means this port
 * accepts or refuses an address btc-core does not.
 */
class BitcoinVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("bitcoin.json")
            ?: error("bitcoin.json missing - it is copied from the Python SDK at build time")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `addresses match btc-core`() {
        val cases = vectors.getAsJsonArray("addresses")
        assertTrue(cases.size() >= 20, "only ${cases.size()} address vectors")
        for (element in cases) {
            val c = element.asJsonObject
            val network = c.get("network").asString
            val input = c.get("input").asString
            val label = "$network \"$input\""
            if (c.get("ok").asBoolean) {
                val d = Bitcoin.decode(network, input)
                assertEquals(c.get("normalised").asString, d.address, label)
                assertEquals(c.get("type").asString, d.type, label)
                assertEquals(c.get("hash").asString, hex(d.hash), label)
                assertEquals(c.get("normalised").asString, Bitcoin.normalise(network, input), label)
                assertTrue(Bitcoin.isValid(network, input), label)
            } else {
                assertFalse(Bitcoin.isValid(network, input), label)
                val e = assertFailsWith<VarnirException>(label) { Bitcoin.normalise(network, input) }
                assertEquals(VarnirErrorCode.VALIDATION, e.code, label)
            }
        }
    }

    @Test
    fun `network families match the registry`() {
        val families = vectors.getAsJsonArray("families")
        assertTrue(families.any { it.asJsonObject.get("family").asString == "bitcoin" })
        for (element in families) {
            val f = element.asJsonObject
            assertEquals(f.get("family").asString, Networks.networkFamily(f.get("canonical").asString))
            assertEquals(f.get("family").asString, Networks.networkFamily(f.get("ledger").asString))
        }
        assertEquals("bitcoin", Networks.networkFamily("btc-testnet4"))
        assertNull(Networks.networkFamily("nope"))
    }
}
