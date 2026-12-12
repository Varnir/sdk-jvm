package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Byte-for-byte signature parity with the TypeScript client.
 *
 * This is the strongest conformance check in the package. Everything else can
 * be right while this is wrong, and the result is a transaction the ledger
 * refuses with 1220 "Signature Incorrect" - a message that points at the key
 * rather than at the cause.
 *
 * Comparison is possible at all because classical signing is RFC 6979
 * deterministic: the same (message, key) reproduces the same bytes in any
 * correct implementation.
 *
 * These same vectors caught **low-S normalisation** in the Python port, where
 * three of five cases passed without it. That is the failure mode worth
 * naming: an implementation missing it works most of the time.
 */
class SigningTest {

    private val signing: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("core.json")
            ?: error("core.json missing - it is copied from the Python SDK at build time")
        Gson().fromJson(stream.reader(), JsonObject::class.java).getAsJsonObject("signing")
    }

    private val privateKey get() = signing.get("privateKey").asString
    private val publicKey get() = signing.get("publicKey").asString

    @Test
    fun `public key derivation matches TypeScript and is compressed`() {
        val derived = Signing.publicKeyForPrivateKey(privateKey)
        assertEquals(publicKey, derived)
        // 0x + 66 hex chars = 33 bytes. The uncompressed form is supported
        // nowhere in this system.
        assertEquals(68, derived.length)
    }

    @Test
    fun `signatures are byte-identical to TypeScript`() {
        val cases = signing.getAsJsonArray("cases")
        assertTrue(cases.size() > 0, "vectors present")
        for (element in cases) {
            val case = element.asJsonObject
            val message = case.get("message").asString
            assertEquals(
                case.get("signature").asString,
                Signing.signPayload(message, privateKey),
                "sign($message) - if this fails, the ledger will refuse what this SDK signs",
            )
        }
    }

    @Test
    fun `signatures produced by TypeScript verify here`() {
        for (element in signing.getAsJsonArray("cases")) {
            val case = element.asJsonObject
            assertTrue(
                Signing.verifyPayload(
                    case.get("message").asString,
                    case.get("signature").asString,
                    publicKey,
                ),
            )
        }
    }

    @Test
    fun `a tampered message does not verify`() {
        val case = signing.getAsJsonArray("cases")[0].asJsonObject
        assertFalse(
            Signing.verifyPayload(
                case.get("message").asString + " ",
                case.get("signature").asString,
                publicKey,
            ),
        )
    }

    @Test
    fun `a malformed signature is false rather than an exception`() {
        assertFalse(Signing.verifyPayload("{}", "not-base64!!", publicKey))
    }

    @Test
    fun `a high-S signature still verifies`() {
        // The opposite mistake to low-S signing, and the more dangerous of the
        // pair. The ledger verifies through OpenSSL, which accepts either form,
        // and it PRODUCES high-S signatures freely - seven of the twelve
        // published cross-language vectors are high-S. A verifier that enforces
        // low-S therefore refuses signatures the chain itself honours, on
        // roughly half of traffic, which presents as intermittent auth failure
        // rather than a signature-format problem.
        //
        // This project made exactly that mistake once, in chain-client's
        // manual-sign.ts. It was invisible until a signer that does not
        // normalise appeared, so the high form is constructed here rather than
        // waited for.
        val case = signing.getAsJsonArray("cases")[0].asJsonObject
        val message = case.get("message").asString
        val canonical = case.get("signature").asString
        val highS = toHighS(canonical)

        assertTrue(canonical != highS, "the fixture must actually differ")
        assertTrue(
            Signing.verifyPayload(message, highS, publicKey),
            "verification must stay permissive about s - the ledger produces high-S",
        )
    }

    /** The same signature with `s` negated: valid, and non-canonical. */
    private fun toHighS(signatureBase64: String): String {
        val decoded = java.util.Base64.getDecoder().decode(signatureBase64)
        val sequence = org.bouncycastle.asn1.ASN1Sequence.getInstance(decoded)
        val r = (sequence.getObjectAt(0) as org.bouncycastle.asn1.ASN1Integer).value
        val s = (sequence.getObjectAt(1) as org.bouncycastle.asn1.ASN1Integer).value
        val n = org.bouncycastle.asn1.sec.SECNamedCurves.getByName("secp256k1").n

        val flipped = org.bouncycastle.asn1.DERSequence(
            org.bouncycastle.asn1.ASN1EncodableVector().apply {
                add(org.bouncycastle.asn1.ASN1Integer(r))
                add(org.bouncycastle.asn1.ASN1Integer(n.subtract(s)))
            }
        )
        return java.util.Base64.getEncoder().encodeToString(flipped.encoded)
    }

    @Test
    fun `bare and 0x-prefixed private keys sign identically`() {
        assertEquals(
            Signing.signPayload("{}", privateKey),
            Signing.signPayload("{}", privateKey.removePrefix("0x")),
        )
    }
}
