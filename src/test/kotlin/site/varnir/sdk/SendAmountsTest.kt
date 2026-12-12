package site.varnir.sdk

import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `send()` and `transferOnLedger()` take a HUMAN DECIMAL amount string, exactly
 * like the TypeScript reference (`src/varnir-client.ts`
 * `send`/`transferOnLedger`, and `toRawAmount` in `networks.ts`).
 *
 * Decimals come from the chain's own native decimals (for the chain's own
 * asset) or from the on-ledger token registry (for a token) - never guessed,
 * and refused outright when the registry does not describe the token.
 *
 * Scaling happens EXACTLY ONCE per call. [VarnirClient.send]'s ledger route
 * delegates to [VarnirClient.transferOnLedger] with the caller's original
 * decimal amount untouched - scaling only happens inside
 * [VarnirClient.sendOnL1] / [VarnirClient.transferOnLedger] themselves - so a
 * decimal amount must not be scaled a second time on that path.
 */
class SendAmountsTest {

    private val identity = "id0"
    private val recipientIdentity = "f".repeat(64)
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"

    // The testnet token registry's own stream id (see NetworkConfig.testnet).
    private val registryStream = "cfc6d4133fbe5ea99762c7b8dd9925074b158bf3ad24dc88cd2c5113f2dc02c0"
    // 40 hex chars, no 0x - a registry token address, described at 6 decimals.
    private val tokenAddress = "9b28202c90af764ffa36279857a6d7cd928bb06c"
    private val registryDoc = """{"tokens":{"TRX-NILE":{"$tokenAddress":{"symbol":"USDT","decimals":6}}}}"""

    /** Captures every submitted `$tx` - what actually goes on the wire. */
    private class Capture(val transport: FakeTransport, val sent: MutableList<GsonObject>)

    private fun capture(): Capture {
        val sent = mutableListOf<GsonObject>()
        val transport = FakeTransport { path, body ->
            when {
                path.contains(registryStream) -> registryDoc
                body != null -> {
                    val envelope = JsonParser.parseString(body).asJsonObject
                    sent.add(envelope)
                    """{"${'$'}umid":"umid-${sent.size}","${'$'}summary":{"total":3,"vote":3,"commit":1}}"""
                }
                // Any other read (a wallet-by-address lookup, a proposal
                // check) - benign for these tests, which drive
                // settlement=L1/LEDGER or an identity `to` directly.
                else -> "{}"
            }
        }
        transport.checkedRespond = { _, _ -> 404 to """{"status":404,"error":"not found"}""" }
        return Capture(transport, sent)
    }

    private fun Capture.client() = VarnirClient(identity = identity, privateKey = testKey, transport = transport)

    private fun GsonObject.tx(): GsonObject = getAsJsonObject("\$tx")

    @Test
    fun `native amount is scaled by the chain's own decimals`() {
        // '0.001' on Sepolia (18dp) -> raw 1000000000000000, exactly the TS
        // reference's own worked example.
        val cap = capture()
        cap.client().send(chain = "sep", amount = "0.001", to = "0x000000000000000000000000000000000000dead", settlement = Settlement.L1)

        val owner = cap.sent[0].tx().getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals("1000000000000000", owner.get("amount").asString)
    }

    @Test
    fun `a registry token amount is scaled by its own decimals`() {
        // A registry token at 6 decimals: '2.5' -> '2500000', not the chain's
        // own native decimals (niles is 6dp too, but this pins the registry
        // lookup path, not a coincidence of niles' own decimals).
        val cap = capture()
        cap.client().transferOnLedger(
            chain = "niles", amount = "2.5", toIdentity = recipientIdentity, token = "0x$tokenAddress",
        )

        val owner = cap.sent[0].tx().getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals("2500000", owner.get("amount").asString)
        assertEquals(tokenAddress, owner.get("token").asString)
    }

    @Test
    fun `more fraction digits than the asset supports are refused`() {
        // Niles' native asset is 6dp - a 7th fraction digit can't be
        // represented and must not be silently truncated.
        val cap = capture()
        val exception = assertFailsWith<IllegalArgumentException> {
            cap.client().send(chain = "niles", amount = "1.1234567", to = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH", settlement = Settlement.L1)
        }
        assertTrue(exception.message!!.contains("decimal places"))
        assertTrue(cap.sent.isEmpty())
    }

    @Test
    fun `an amount that rounds to zero is refused`() {
        val cap = capture()
        val exception = assertFailsWith<IllegalArgumentException> {
            cap.client().transferOnLedger(
                chain = "niles", amount = "0", toIdentity = recipientIdentity, token = "0x$tokenAddress",
            )
        }
        assertTrue(exception.message!!.contains("rounds to zero"))
        assertTrue(cap.sent.isEmpty())
    }

    @Test
    fun `a token absent from the registry is refused rather than misscaled`() {
        val cap = capture()
        val unknown = "0x" + "a".repeat(40)

        val exception = assertFailsWith<VarnirException> {
            cap.client().send(chain = "niles", amount = "1", to = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH", token = unknown, settlement = Settlement.L1)
        }
        assertEquals(VarnirErrorCode.VALIDATION, exception.code)
        assertTrue(exception.message!!.contains("not in the token registry for niles"))
        assertTrue(exception.message!!.contains("decimals are unknown"))
        assertTrue(cap.sent.isEmpty())
    }

    @Test
    fun `send's ledger route scales the decimal amount exactly once`() {
        // send() routed to transferOnLedger() must forward the ORIGINAL
        // decimal amount, not something already scaled - else this would be
        // scaled twice and the raw value would be wildly wrong (or refused
        // outright as 'not a plain decimal').
        val cap = capture()
        val result = cap.client().send(chain = "sep", amount = "0.001", to = recipientIdentity)

        assertEquals(1, cap.sent.size)
        val owner = cap.sent[0].tx().getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals("1000000000000000", owner.get("amount").asString)
        assertEquals("ledger", result.settledOn)
    }
}
