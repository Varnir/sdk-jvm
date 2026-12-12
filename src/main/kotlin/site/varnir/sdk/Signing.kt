package site.varnir.sdk

import io.activeledger.sdk.crypto.KeyPair
import io.activeledger.sdk.crypto.KeyType
import io.activeledger.sdk.crypto.Secp256k1
import java.math.BigInteger
import java.util.Base64

/**
 * Classical secp256k1 signing.
 *
 * See the SDK core contract, section 2.
 *
 * **Signing and verification are Activeledger's, not ours.** Upstream's
 * [KeyPair] covers both post-quantum and classical schemes, and is
 * conformance-tested on every release against the twelve cross-language vectors
 * `SDK-JS` publishes. Delegating means there is ONE byte-exact signer in this
 * system rather than two that can drift apart.
 *
 * That was not always true. Upstream shipped secp256k1 with a random `k` and no
 * low-S normalisation, which this SDK could not have used; it now does RFC 6979
 * and normalises, and our own golden vectors are the gate that says so. **If
 * those vectors ever stop matching, this delegation is what broke** - not the
 * transaction builders.
 *
 * **What is still ours:** deriving a public key from a private one. Upstream's
 * `fromKeys` requires both halves and offers no derivation, so the point
 * multiply below stays - on upstream's OWN curve parameters, so there is not a
 * second definition of secp256k1 in this system. It carries none of the hazards
 * the signing path does: no nonce, no malleability, no encoding choice.
 *
 * **The message is the canonical JSON bytes, and nothing else** - no hash
 * prefix, no length prefix, no domain separator. Upstream hashes with SHA-256
 * internally; a caller passes the message, not a digest.
 */
object Signing {

    /**
     * The `0x`-prefixed hex upstream requires.
     *
     * Upstream refuses a bare hex key, and says why: the prefix is part of what
     * the ledger stores rather than decoration, and hex without it can decode
     * as base64 into plausible bytes of the wrong length. This SDK has always
     * accepted either spelling from a caller, so the normalisation happens here
     * instead of becoming a breaking change.
     */
    private fun prefixed(key: String): String =
        if (key.startsWith("0x", ignoreCase = true)) key else "0x$key"

    /**
     * SHA-256 over the message, then ECDSA secp256k1, DER, base64.
     *
     * Two properties of upstream's implementation are what make this usable at
     * all, and both were absent from its first secp256k1 release:
     *
     * **RFC 6979 deterministic k.** The same (message, key) reproduces the same
     * signature, which is what allows differential testing against the
     * TypeScript client. A random-k signer still produces valid signatures but
     * cannot be compared to a golden vector - so the defect below would be
     * undetectable.
     *
     * **Low-S normalisation.** For any valid `(r, s)`, `(r, n - s)` signs the
     * same message. `@noble/curves`, which the reference signs with, always
     * returns the LOWER of the two; Bouncy Castle returns whichever the maths
     * produced, and anything verifying with noble's defaults rejects the high
     * form. Roughly half of all signatures already agree without it, so an
     * implementation missing it **works most of the time**.
     */
    @JvmStatic
    fun signPayload(message: String, privateKeyHex: String): String {
        // A key announces its own primitive through its tag, so a caller signs
        // without choosing an algorithm - which is what lets an identity be
        // post-quantum or classical without any calling code knowing.
        // Falcon-512 is the onboarding DEFAULT, so this branch is the common
        // case rather than the exotic one.
        if (Keys.isPostQuantum(privateKeyHex)) {
            val halves = Keys.splitPostQuantumPrivateKey(privateKeyHex)
            val pqPair = KeyPair.fromKeys(
                KeyType.fromWire(halves.type), halves.publicKey, halves.secret
            )
            return Base64.getEncoder()
                .encodeToString(pqPair.sign(message.toByteArray(Charsets.UTF_8)))
        }

        // fromKeys takes both halves - upstream cannot derive one from the
        // other - so the public key is computed here first. The multiply costs
        // microseconds and keeps this method's signature unchanged for callers,
        // who hold only the private half.
        val pair = KeyPair.fromKeys(
            KeyType.SECP256K1,
            publicKeyForPrivateKey(privateKeyHex),
            prefixed(privateKeyHex),
        )
        return Base64.getEncoder().encodeToString(pair.sign(message.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Whether [signatureBase64] is a valid signature over [message].
     *
     * **Permissive about `s`, deliberately.** The ledger verifies through
     * OpenSSL and accepts either form, and it PRODUCES high-S signatures freely
     * - so rejecting them here would refuse signatures the chain itself
     * honours. Upstream's verification is permissive for the same reason. This
     * SDK made the opposite mistake once, in `manual-sign.ts`, where it
     * presented as intermittent auth failure rather than as a signature-format
     * problem.
     *
     * Returns false for a malformed signature rather than throwing: the caller
     * asked a yes/no question, and "this signature is the wrong shape" and
     * "this signature is invalid" mean the same thing at the call site.
     */
    @JvmStatic
    fun verifyPayload(message: String, signatureBase64: String, publicKeyHex: String): Boolean = try {
        // Dispatches on the tag, same as signing. A post-quantum public key is
        // handled tagged so one string says what it is, but upstream wants the
        // bare base64 the ledger stores.
        val type = Keys.keyTypeOf(publicKeyHex)
        val pair = if (type == Keys.SECP256K1) {
            KeyPair.fromPublic(KeyType.SECP256K1, prefixed(publicKeyHex))
        } else {
            KeyPair.fromPublic(KeyType.fromWire(type), Keys.onWirePublicKey(publicKeyHex))
        }
        pair.verify(message.toByteArray(Charsets.UTF_8), Base64.getDecoder().decode(signatureBase64))
    } catch (_: Exception) {
        false
    }

    /**
     * Generate a fresh key pair, using the platform's secure random source.
     *
     * Defaults to **Falcon-512**, matching what the ledger onboards new
     * identities with. Pass [Keys.SECP256K1] for a classical key - smaller and
     * hardware-wallet compatible, but not what an identity created today uses.
     *
     * The returned strings are this SDK's own encoding, which is what every
     * other method here takes: `0x`-hex for classical, and
     * `<type>:<secret>:<public>` for post-quantum so a single string says what
     * it is. Upstream returns the halves untagged; the tagging happens here.
     *
     * **This is not a recovery phrase.** A key generated here exists only in
     * the value returned - there is no phrase that reproduces it, and losing it
     * loses the identity. No Varnir SDK mints a phrase; to recover from twelve
     * words you already hold, see [Recovery].
     */
    @JvmStatic
    @JvmOverloads
    fun generateKey(keyType: String = Keys.FALCON_512): KeyPairHex {
        if (keyType == Keys.SECP256K1) {
            val classical = KeyPair.generateSecp256k1(true)
            return KeyPairHex(classical.exportPrivate(), classical.exportPublic())
        }

        val pair = KeyPair.generate(KeyType.fromWire(keyType))
        return KeyPairHex(
            "$keyType:${pair.exportPrivate()}:${pair.exportPublic()}",
            "$keyType:${pair.exportPublic()}",
        )
    }

    /**
     * The public half of a classical private key, **compressed** (33 bytes).
     *
     * Ours rather than upstream's, because upstream has no derivation from a
     * private key alone: `fromKeys` requires both halves and `generate` makes a
     * fresh pair.
     *
     * The uncompressed 65-byte form is valid on the ledger and upstream can
     * emit it, but it is not produced anywhere in this system - and the two
     * forms of the same key hash to DIFFERENT identity ids, so a port that
     * switched would silently address a different identity.
     */
    @JvmStatic
    fun publicKeyForPrivateKey(privateKeyHex: String): String {
        val clean = if (privateKeyHex.startsWith("0x", ignoreCase = true)) {
            privateKeyHex.substring(2)
        } else {
            privateKeyHex
        }
        val d = BigInteger(clean, 16)
        val point = Secp256k1.domain.g.multiply(d).normalize()
        return "0x" + point.getEncoded(true).joinToString("") { "%02x".format(it) }
    }
}
