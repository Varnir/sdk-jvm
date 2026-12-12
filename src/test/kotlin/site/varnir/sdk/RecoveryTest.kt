package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Recovery phrases, gated on values generated in other languages.
 *
 * The post-quantum identities below are copied from the TypeScript client's own
 * golden vectors; the secp256k1 key comes from Activeledger's **Go** SDK
 * (`eckeys.FromPhrase`, v2.3.0). Reproducing them here is the entire point: a
 * port that only agrees with itself proves nothing, and a recovery derivation
 * that disagrees with the reference by one byte returns a working key for an
 * identity nobody owns, with nothing throwing.
 */
class RecoveryTest {
    private val m1 =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val m2 = "legal winner thank year wave sausage worth useful legal winner thank yellow"

    // The activeledger-seed-v1 identities for M1, as the TypeScript client
    // produces them (chain-client/test/activeledger-phrase-scheme.test.ts).
    // NOT the legacy Varnir values - a different scheme this SDK deliberately
    // does not implement.
    private val falcon1Id = "71d634437de4e5baccbdafa242d275e19886322493b2cb082d55966c95c14f5d"
    private val mlDsa1Id = "4fbb4b128e8a12f1572196c4a94148c87d7c241b3df7328fec8d3dd46c5921fc"

    /** The legacy Varnir identity for the same phrase - asserted AGAINST below. */
    private val legacyFalcon1Id = "555abcb25d9d59eaf3a0903f1fa8936730256cfa0576b25deec08600e192d23e"

    // secp256k1 for M1, from Activeledger's GO SDK - the BIP-32 MASTER key,
    // HMAC-SHA512("Bitcoin seed", bip39Seed)[0..32]. Not taken from another
    // port of ours: two implementations agreeing is weak evidence when the
    // same person wrote both.
    private val secp1Private = "0x1837c1be8e2995ec11cda2b066151be2cfb48adf9e47b151d46adab3a21cdf67"
    private val secp1Public = "0x03d902f35f560e0470c63313c7369168d9d7df2d49bf295fd9fb7cb109ccee0494"
    private val secp1Id = "e2fdb1930d5d880ba71c26049004762ea4e49856b2e43e50ebb9b4b49640098f"

    /**
     * The BIP-44 child at `m/44'/1'/0'/0/0` - Varnir's own secp256k1 scheme
     * until it was deleted. Pinned so a revert is a failing test rather than a
     * silent change of identity.
     */
    private val legacySecp1Private = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"

    @Test
    fun `falcon-512 reproduces the TypeScript identity`() {
        val pair = Recovery.deriveKeyPairFromPhrase(m1, Keys.FALCON_512)
        assertEquals(falcon1Id, Keys.computeIdentity(pair.publicKey))
    }

    @Test
    fun `ml-dsa-65 reproduces the TypeScript identity`() {
        val pair = Recovery.deriveKeyPairFromPhrase(m1, Keys.ML_DSA_65)
        assertEquals(mlDsa1Id, Keys.computeIdentity(pair.publicKey))
    }

    @Test
    fun `it does not silently produce the legacy Varnir identity`() {
        // Passing would mean someone pointed the port at Varnir's old scheme -
        // minting identities into the scheme we are retiring, from a language
        // that never had any.
        assertNotEquals(
            legacyFalcon1Id,
            Keys.computeIdentity(Recovery.deriveKeyPairFromPhrase(m1, Keys.FALCON_512).publicKey),
        )
    }

    @Test
    fun `falcon-512 is the default`() {
        assertEquals(
            Recovery.deriveKeyPairFromPhrase(m1, Keys.FALCON_512).publicKey,
            Recovery.deriveKeyPairFromPhrase(m1).publicKey,
        )
    }

    @Test
    fun `derivation is deterministic`() {
        val a = Recovery.deriveKeyPairFromPhrase(m1)
        val b = Recovery.deriveKeyPairFromPhrase(m1)
        assertEquals(a.privateKey, b.privateKey)
        assertEquals(a.publicKey, b.publicKey)
    }

    @Test
    fun `one phrase backs a different identity per scheme`() {
        // The domain separation carried by the type in the HKDF info string.
        // Without it a user's Falcon and ML-DSA identities would collide.
        assertNotEquals(falcon1Id, mlDsa1Id)
        assertNotEquals(
            Recovery.deriveKeyPairFromPhrase(m1, Keys.FALCON_512).publicKey,
            Recovery.deriveKeyPairFromPhrase(m1, Keys.ML_DSA_65).publicKey,
        )
    }

    @Test
    fun `a different phrase yields a different key`() {
        assertNotEquals(
            Recovery.deriveKeyPairFromPhrase(m1).publicKey,
            Recovery.deriveKeyPairFromPhrase(m2).publicKey,
        )
    }

    @Test
    fun `the derived key is tagged and carries both halves`() {
        val pair = Recovery.deriveKeyPairFromPhrase(m1)
        assertEquals(Keys.FALCON_512, Keys.keyTypeOf(pair.publicKey))
        assertEquals(3, pair.privateKey.split(":").size)
    }

    @Test
    fun `the derived key signs and verifies`() {
        // The string encoding has to be accepted UNCHANGED by the rest of the
        // SDK - a derivation producing a correct key in a shape Signing rejects
        // would be useless.
        val pair = Recovery.deriveKeyPairFromPhrase(m1)
        val message = "recovered-and-signing"
        val signature = Signing.signPayload(message, pair.privateKey)
        assertTrue(Signing.verifyPayload(message, signature, pair.publicKey))
        assertFalse(Signing.verifyPayload("$message!", signature, pair.publicKey))
    }

    @Test
    fun `an invalid phrase is refused`() {
        // Upstream validates wordlist AND checksum. A typo must not land quietly
        // on a different valid key.
        assertFailsWith<Exception> {
            Recovery.deriveKeyPairFromPhrase(
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon",
            )
        }
    }

    @Test
    fun `secp256k1 reproduces the Go SDK key`() {
        val pair = Recovery.derivePrivateKeyFromPhrase(m1)

        assertEquals(secp1Private, pair.privateKey)
        assertEquals(secp1Public, pair.publicKey)
        assertEquals(secp1Id, Keys.computeIdentity(pair.publicKey))
        assertEquals(Keys.SECP256K1, Keys.keyTypeOf(pair.publicKey))
    }

    @Test
    fun `the key type selects the same classical path`() {
        // One derivation under two names, so a caller reaching for either
        // cannot land on a different identity.
        val byType = Recovery.deriveKeyPairFromPhrase(m1, Keys.SECP256K1)
        assertEquals(secp1Private, byType.privateKey)
        assertEquals(secp1Public, byType.publicKey)
    }

    @Test
    fun `secp256k1 is no longer the BIP-44 child`() {
        assertNotEquals(legacySecp1Private, Recovery.derivePrivateKeyFromPhrase(m1).privateKey)
    }

    @Test
    fun `a recovered classical key signs and verifies`() {
        val pair = Recovery.derivePrivateKeyFromPhrase(m1)
        val message = "recovered-classical"
        val signature = Signing.signPayload(message, pair.privateKey)
        assertTrue(Signing.verifyPayload(message, signature, pair.publicKey))
        assertFalse(Signing.verifyPayload("$message!", signature, pair.publicKey))
    }

    @Test
    fun `an invalid phrase is refused on the classical path too`() {
        assertFailsWith<Exception> {
            Recovery.derivePrivateKeyFromPhrase(
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon",
            )
        }
    }

    @Test
    fun `a different phrase yields a different classical key`() {
        assertNotEquals(
            Recovery.derivePrivateKeyFromPhrase(m1).privateKey,
            Recovery.derivePrivateKeyFromPhrase(m2).privateKey,
        )
    }
}
