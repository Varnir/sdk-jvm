package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * send() destination validation. `addresses.json` is generated FROM the
 * TypeScript reference (`generate-addresses.ts`). An invalid address must be
 * refused with VALIDATION before any lookup, signature or request.
 */
class AddressVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("addresses.json")
            ?: error("addresses.json missing - it is copied from the Python SDK at build time")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `keccak256 matches the reference`() {
        val list = vectors.getAsJsonArray("keccak")
        assertTrue(list.size() >= 5)
        for (element in list) {
            val k = element.asJsonObject
            assertEquals(k.get("hex").asString, hex(L1Address.keccak256(k.get("input").asString.toByteArray())))
        }
    }

    @Test
    fun `the validator matches the reference`() {
        val cases = vectors.getAsJsonArray("cases")
        assertTrue(cases.size() >= 30)
        for (element in cases) {
            val c = element.asJsonObject
            val label = "${c.get("network").asString} \"${c.get("address").asString}\" (${c.get("why").asString})"
            assertEquals(
                c.get("ok").asBoolean,
                L1Address.isValid(c.get("network").asString, c.get("address").asString),
                label,
            )
        }
    }

    @Test
    fun `send refuses an invalid address before any request`() {
        val sendChains = setOf("sep", "tbnb", "base-sepolia", "polygon-amoy", "niles", "btc-testnet4", "btc-signet", "sol", "soldev")
        for (element in vectors.getAsJsonArray("cases")) {
            val c = element.asJsonObject
            val network = c.get("network").asString
            val address = c.get("address").asString
            if (c.get("ok").asBoolean || network !in sendChains) continue
            for (mode in Settlement.values()) {
                // An identity id is a ledger target under auto/ledger; only L1 treats it as an address.
                if (Regex("^[0-9a-f]{64}$").matches(address) && mode != Settlement.L1) continue
                val transport = FakeTransport { _, _ -> error("a request was made for an invalid address") }
                val client = VarnirClient(
                    identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256",
                    privateKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d",
                    transport = transport,
                )
                val e = assertFailsWith<VarnirException>("$network \"$address\" $mode") {
                    client.send(chain = network, amount = "1", to = address, settlement = mode)
                }
                assertEquals(VarnirErrorCode.VALIDATION, e.code)
                assertTrue(transport.requests.isEmpty() && transport.checkedCalls.isEmpty(), "$network \"$address\" $mode")
            }
        }
    }

    @Test
    fun `send with no destination is refused`() {
        for (mode in Settlement.values()) {
            val transport = FakeTransport { _, _ -> error("a request was made") }
            val client = VarnirClient(
                identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256",
                privateKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d",
                transport = transport,
            )
            val e = assertFailsWith<VarnirException> { client.send(chain = "niles", amount = "1", settlement = mode) }
            assertEquals(VarnirErrorCode.VALIDATION, e.code)
            assertTrue(transport.requests.isEmpty() && transport.checkedCalls.isEmpty())
        }
    }

    @Test
    fun `regressions stay refused`() {
        val list = vectors.getAsJsonArray("regressions")
        assertTrue(list.size() >= 13)
        for (element in list) {
            val r = element.asJsonObject
            val id = r.get("id").asString
            val mode = when (r.get("settlement").asString) {
                "l1" -> Settlement.L1
                "ledger" -> Settlement.LEDGER
                else -> Settlement.AUTO
            }
            val transport = FakeTransport { _, _ -> error("$id: a request was made") }
            val client = VarnirClient(
                identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256",
                privateKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d",
                transport = transport,
            )
            val e = assertFailsWith<VarnirException>(id) {
                client.send(chain = r.get("network").asString, amount = "1", to = r.get("address").asString, settlement = mode)
            }
            assertEquals(VarnirErrorCode.VALIDATION, e.code, id)
            assertTrue(transport.requests.isEmpty() && transport.checkedCalls.isEmpty(), id)
        }
    }
}
