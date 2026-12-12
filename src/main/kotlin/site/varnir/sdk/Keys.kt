package site.varnir.sdk

import java.security.MessageDigest

/**
 * How a key is encoded as a string, and which primitive that encoding selects.
 *
 * **This object deliberately implements no cryptography.** Post-quantum signing
 * comes from Activeledger's `KeyPair`; the classical half is [Signing]. What
 * lives here is only the Varnir-specific part.
 *
 * Key strings, from the TypeScript SDK's `src/pq-keys.ts`:
 *
 * - classical - `'0x'`-prefixed hex, and the default when nothing else matches
 * - post-quantum - `'<type>:<base64 secretKey>:<base64 publicKey>'`
 *
 * The tag prefix is load-bearing: it is how a key announces its own primitive,
 * so a key can be stored and passed around as one opaque string without a
 * second field saying what it is. An untagged key is secp256k1 by definition,
 * which is what keeps every pre-existing `'0x'` key working unchanged.
 */
object Keys {

    const val SECP256K1 = "secp256k1"
    const val FALCON_512 = "falcon-512"
    const val ML_DSA_65 = "ml-dsa-65"

    /** The tagged post-quantum types, in the order a key string is tested against. */
    @JvmField
    val POST_QUANTUM_KEY_TYPES = listOf(FALCON_512, ML_DSA_65)

    /**
     * Appended to the public key before hashing. It is the stream LABEL the
     * onboarding transaction uses, and it is part of the preimage - hashing the
     * bare key gives a different, wrong id.
     */
    const val IDENTITY_STREAM_NAME = "identity"

    /**
     * Which primitive a key string selects.
     *
     * Works on either half - a private or a public key - because both carry the
     * same tag. Anything untagged is [SECP256K1], which is what keeps a
     * pre-existing `'0x'` hex key resolving correctly.
     */
    @JvmStatic
    fun keyTypeOf(key: String): String =
        POST_QUANTUM_KEY_TYPES.firstOrNull { key.startsWith("$it:") } ?: SECP256K1

    /** Whether a key string names a post-quantum primitive. */
    @JvmStatic
    fun isPostQuantum(key: String): Boolean = keyTypeOf(key) != SECP256K1

    /** The type, secret and public halves carried inside a post-quantum private key. */
    data class PostQuantumHalves(val type: String, val secret: String, val publicKey: String)

    /**
     * Split a post-quantum private key into its parts.
     *
     * The encoding is `<type>:<base64 secret>:<base64 public>` and carries BOTH
     * halves precisely so this is possible without re-deriving the public one -
     * which for Falcon is not cheap, and for a key restored from backup is not
     * possible at all.
     *
     * @throws IllegalArgumentException the value is not a post-quantum private
     *   key carrying both halves - most often because it is a PUBLIC key, which
     *   looks similar and has one section fewer.
     */
    @JvmStatic
    fun splitPostQuantumPrivateKey(privateKey: String): PostQuantumHalves {
        val type = keyTypeOf(privateKey)
        require(type != SECP256K1) {
            "not a post-quantum private key - it carries no type tag."
        }

        val parts = privateKey.substring(type.length + 1).split(":")
        require(parts.size >= 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
            "a $type private key must be encoded '$type:<base64 secretKey>:<base64 " +
                "publicKey>'. Got a value that does not carry both halves - it may be a " +
                "public key, or a key from an older encoding."
        }
        return PostQuantumHalves(type, parts[0], parts[1])
    }

    /** The public half of a post-quantum private key, tagged as this SDK passes it around. */
    @JvmStatic
    fun publicKeyOfPostQuantumPrivateKey(privateKey: String): String {
        val halves = splitPostQuantumPrivateKey(privateKey)
        return "${halves.type}:${halves.publicKey}"
    }

    /**
     * The form the LEDGER stores, which is not always the form you hold.
     *
     * A post-quantum public key is handled tagged (`'falcon-512:AAAA...'`) so a
     * single string says what it is, but the ledger's `meta.authorities[]`
     * stores the bare base64. Comparing one against the other finds nothing,
     * and "this key is not an authority" is a confusing way to be told you
     * compared the wrong representations.
     */
    @JvmStatic
    fun onWirePublicKey(publicKey: String): String {
        val tag = keyTypeOf(publicKey)
        return if (tag == SECP256K1) publicKey else publicKey.substring(tag.length + 1)
    }

    /**
     * Whether two public keys are the same key, across representations.
     *
     * Exact match first, then a tolerance for hex case and a `'0x'` prefix -
     * and **never** a case-fold of base64, because base64 is case-sensitive and
     * two different post-quantum keys can differ only in case. This project
     * made that mistake in four separate files before the comparison was
     * centralised.
     */
    @JvmStatic
    fun samePublicKey(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        if (a == b) return true

        val left = onWirePublicKey(a)
        val right = onWirePublicKey(b)
        if (left == right) return true

        // Hex-only tolerance. If either side is post-quantum, stop here: the
        // comparison below would be a case-fold of base64.
        if (keyTypeOf(a) != SECP256K1 || keyTypeOf(b) != SECP256K1) return false

        return normaliseHex(left) == normaliseHex(right)
    }

    private fun normaliseHex(value: String): String =
        (if (value.startsWith("0x", ignoreCase = true)) value.substring(2) else value).lowercase()

    /**
     * The identity stream id derived from a public key.
     *
     * An identity's id IS `sha256(onWirePublicKey + "identity")` - which is why
     * a caller can prove ownership by signing with that key alone, with no
     * lookup, and why onboarding is idempotent: the id is computable before any
     * transaction exists.
     *
     * Two details that are easy to get wrong and silently produce a
     * valid-looking id for an identity that does not exist:
     *
     * - the ON-WIRE public key is hashed, not the tagged form a caller holds
     * - `"identity"` is part of the preimage
     *
     * The Python port hashed the bare key and produced entirely plausible ids
     * for identities that did not exist. Only the shared vectors caught it.
     */
    @JvmStatic
    fun computeIdentity(publicKey: String): String {
        val preimage = (onWirePublicKey(publicKey) + IDENTITY_STREAM_NAME).toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(preimage)
            .joinToString("") { "%02x".format(it) }
    }
}
