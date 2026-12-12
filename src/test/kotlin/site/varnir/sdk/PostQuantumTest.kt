package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Post-quantum identities, and key generation.
 *
 * Falcon-512 is the ledger's onboarding DEFAULT, so this is the common path
 * rather than the exotic one. This port refused it outright until now, which
 * meant it could not sign for a typical new identity.
 *
 * These cannot be golden-vector tests the way secp256k1 is: post-quantum
 * signing is HEDGED - fresh entropy on every call, so signing the same message
 * twice gives different bytes. That is upstream's deliberate choice and matches
 * the reference implementation. A signature can therefore only be verified,
 * never compared, and these are sign-then-verify round trips.
 */
class PostQuantumTest {

    private val pqTypes = listOf(Keys.FALCON_512, Keys.ML_DSA_65)

    @Test
    fun `a generated post-quantum key signs and verifies`() {
        for (keyType in pqTypes) {
            val key = Signing.generateKey(keyType)

            // The SDK's own encoding: one opaque string that says what it is.
            assertTrue(key.privateKey.startsWith("$keyType:"), keyType)
            assertTrue(key.publicKey.startsWith("$keyType:"), keyType)
            assertEquals(keyType, Keys.keyTypeOf(key.privateKey))
            assertTrue(Keys.isPostQuantum(key.privateKey))

            val message = """{"${'$'}contract":"c","amount":"1500000"}"""
            val signature = Signing.signPayload(message, key.privateKey)

            assertTrue(Signing.verifyPayload(message, signature, key.publicKey), keyType)
            assertFalse(Signing.verifyPayload("$message ", signature, key.publicKey), keyType)
        }
    }

    @Test
    fun `post-quantum signing is hedged and must never be compared`() {
        // Asserted rather than assumed, because it is the reason there are no
        // byte vectors here. Code comparing two PQ signatures for equality is
        // wrong, and would pass by luck under a deterministic scheme.
        for (keyType in pqTypes) {
            val key = Signing.generateKey(keyType)

            val first = Signing.signPayload("{}", key.privateKey)
            val second = Signing.signPayload("{}", key.privateKey)

            assertNotEquals(first, second, keyType)
            assertTrue(Signing.verifyPayload("{}", first, key.publicKey))
            assertTrue(Signing.verifyPayload("{}", second, key.publicKey))
        }
    }

    @Test
    fun `a generated classical key is compressed hex and round-trips`() {
        val key = Signing.generateKey(Keys.SECP256K1)

        assertTrue(key.privateKey.startsWith("0x"))
        assertTrue(key.publicKey.startsWith("0x"))
        // 0x + 66 hex chars = 33 bytes. The uncompressed form hashes to a
        // DIFFERENT identity id, so emitting it would silently address another
        // identity.
        assertEquals(68, key.publicKey.length)
        assertEquals(key.publicKey, Signing.publicKeyForPrivateKey(key.privateKey))

        val signature = Signing.signPayload("{}", key.privateKey)
        assertTrue(Signing.verifyPayload("{}", signature, key.publicKey))
    }

    @Test
    fun `generation defaults to the type the ledger onboards with`() {
        assertEquals(Keys.FALCON_512, Keys.keyTypeOf(Signing.generateKey().privateKey))
    }

    @Test
    fun `every generated key is different`() {
        // A generator returning a constant would pass every test above.
        val keys = (1..5).map { Signing.generateKey().privateKey }
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun `an identity derives from a post-quantum key without a network call`() {
        val key = Signing.generateKey(Keys.FALCON_512)

        // The ON-WIRE public key is hashed, not the tagged form - so the tag
        // must come off first or the id is valid-looking and wrong.
        val identity = Keys.computeIdentity(key.publicKey)
        assertEquals(64, identity.length)
        assertEquals(identity, Keys.computeIdentity(Keys.onWirePublicKey(key.publicKey)))
    }

    @Test
    fun `splitting a public key as though it were private is refused`() {
        // The two look alike - same tag, base64 body - and differ only by
        // section count. Reading one as the other would hand the signer a
        // public key as its secret.
        val key = Signing.generateKey(Keys.FALCON_512)

        val exception = assertFailsWith<IllegalArgumentException> {
            Keys.splitPostQuantumPrivateKey(key.publicKey)
        }
        assertContains(exception.message!!, "both halves")
    }

    @Test
    fun `a classical key is not a post-quantum private key`() {
        assertFailsWith<IllegalArgumentException> {
            Keys.splitPostQuantumPrivateKey("0xdeadbeef")
        }
    }
}
