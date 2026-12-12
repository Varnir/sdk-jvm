package site.varnir.sdk

import io.activeledger.sdk.crypto.KeyPair
import io.activeledger.sdk.crypto.KeyType

/**
 * Recovering a Varnir identity from its 12-word BIP-39 phrase.
 *
 * **This SDK implements no part of the derivation.** [KeyPair.fromPhrase] does
 * the whole job — the phrase validated against the wordlist AND its checksum,
 * the seed, and the key generation — so what is left here is a call and
 * Varnir's string encoding. An earlier draft carried an HKDF in this file, and
 * the same HKDF again in the .NET and Python ports: three copies of one
 * derivation, in three languages, none of which was Varnir's business to own.
 *
 * **Varnir carries no phrase derivation of its own any more.** Every key type
 * goes through upstream's — whatever upstream's is for that type, and it is
 * not one scheme:
 *
 * - post-quantum: `HKDF-SHA512(bip39Seed, info = "activeledger-seed-v1:<type>")`
 * - secp256k1: `HMAC-SHA512("Bitcoin seed", bip39Seed)[0..32]`, the ordinary
 *   BIP-32 **master** scalar — no HKDF and no `activeledger-seed-v1` anywhere
 *   near it, because secp phrases predate the post-quantum ones and upstream
 *   would not break them
 *
 * What is unified is the RESULT: every SDK now agrees on what a phrase
 * derives. Not the scheme name.
 *
 * secp256k1 was refused here until recently, and the reason was real at the time:
 * Varnir took the BIP-44 child at `m/44'/1'/0'/0/0`, so upstream's `fromPhrase`
 * returned a different key for the same words, silently. That child step has
 * been deleted from `@varnir/signing` — one scheme across seven ports — so
 * upstream's call is now the correct answer rather than a trap.
 *
 * **It does NOT recover an identity created before those switches.** Varnir's
 * browser wallet derived post-quantum keys by its own older scheme
 * (`HKDF-SHA256`, info `varnir/pq-keygen/v1:<type>`) and secp256k1 keys at the
 * BIP-44 child, and the same twelve words give a different key under each.
 * Nothing throws — you would simply hold a working key for an identity nobody
 * owns. No legacy reader was kept anywhere, deliberately: keeping one is how a
 * retired scheme survives long enough to be depended on again. Anyone holding
 * a private key is unaffected; only a words-only backup is.
 *
 * Gated on the identities other languages produce for the same phrase — the
 * TypeScript client for the post-quantum schemes, Activeledger's Go SDK for
 * secp256k1. A port that agrees only with itself proves nothing.
 */
object Recovery {

    /**
     * The key pair a Varnir recovery phrase derives, in this SDK's own
     * encoding.
     *
     * Post-quantum keys come back as `<type>:<b64 sk>:<b64 pk>` so a single
     * string says what it is; a secp256k1 key comes back as `0x`-hex, both
     * halves, with the public one **compressed** — the uncompressed form of
     * the same key hashes to a different identity id.
     *
     * @param phrase the 12-word BIP-39 phrase
     * @param keyType [Keys.FALCON_512] (the default, matching what a new
     *   identity onboards with), [Keys.ML_DSA_65] or [Keys.SECP256K1]
     * @throws IllegalArgumentException if the phrase fails wordlist or
     *   checksum validation, which is upstream's check rather than ours
     */
    @JvmStatic
    @JvmOverloads
    fun deriveKeyPairFromPhrase(phrase: String, keyType: String = Keys.FALCON_512): KeyPairHex {
        if (keyType == Keys.SECP256K1) return derivePrivateKeyFromPhrase(phrase)

        val type = KeyType.fromWire(keyType)

        // The whole derivation, upstream's. No KDF on this side.
        val pair = KeyPair.fromPhrase(type, phrase, "", true)

        return KeyPairHex(
            "$keyType:${pair.exportPrivate()}:${pair.exportPublic()}",
            "$keyType:${pair.exportPublic()}",
        )
    }

    /**
     * The classical secp256k1 key pair a recovery phrase derives, as
     * `0x`-prefixed hex.
     *
     * The same call [deriveKeyPairFromPhrase] makes for [Keys.SECP256K1], kept
     * as its own name because the classical path takes no key type and returns
     * an untagged pair — which is what the rest of this SDK expects for a
     * classical key.
     *
     * Verified against upstream rather than reasoned about: Activeledger's Go
     * SDK derives `0x1837c1be…` from the standard `abandon … about` phrase,
     * and so does this.
     */
    @JvmStatic
    fun derivePrivateKeyFromPhrase(phrase: String): KeyPairHex {
        val pair = KeyPair.fromPhrase(KeyType.SECP256K1, phrase, "", true)
        return KeyPairHex(pair.exportPrivate(), pair.exportPublic())
    }

}
