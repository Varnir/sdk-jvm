package site.varnir.sdk

/**
 * Signed messages: a person signs a short text with one of their identity's
 * keys, off-ledger, to prove they hold it. Ported from `signed-message.ts`.
 *
 * Modelled on EIP-191's `personal_sign` ("\u0019Ethereum Signed Message:\n" +
 * length + message), with Varnir's name in the prefix. The prefix is the point:
 * nothing a wallet signs as a message can ever also parse as a ledger
 * transaction (`{...}`, always starting with '{') or as an API request
 * (`ROUTE\n...`, starting with an HTTP verb), so a signature collected here
 * cannot be replayed as either.
 *
 * The length is the message's UTF-8 BYTE length, as EIP-191's is. Signing goes
 * through [Signing.signPayload], so every key type an identity can hold signs
 * here. Verify with the key as the signer's wallet reports it (0x-hex for
 * secp256k1, `<type>:<base64>` for post-quantum).
 */
object SignedMessages {
    /** The text every signed message's signature covers is prefixed with. */
    const val PREFIX: String = "\u0019Varnir Signed Message:\n"

    /** A message is something a person reads before signing; this keeps it readable, and bounded. */
    const val MAX_BYTES: Int = 2048

    private fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    /** The exact text a signed message's signature covers. */
    @JvmStatic
    fun signedMessageText(message: String): String = "$PREFIX${utf8Length(message)}$message"

    /** Why a message cannot be signed, or null when it can. */
    @JvmStatic
    fun signedMessageProblem(message: String?): String? {
        // JavaScript's `trim()` strips Unicode whitespace; Kotlin's trim() on a String strips isWhitespace chars.
        if (message == null || message.trim().isEmpty()) return "Enter a message to sign."
        if (utf8Length(message) > MAX_BYTES) return "A signed message can be at most $MAX_BYTES bytes."
        return null
    }

    /**
     * Signs [message] as a Varnir signed message. Returns the base64 signature.
     *
     * @throws IllegalArgumentException the message is empty or over [MAX_BYTES].
     */
    @JvmStatic
    fun signMessage(message: String, privateKeyHex: String): String {
        signedMessageProblem(message)?.let { throw IllegalArgumentException(it) }
        return Signing.signPayload(signedMessageText(message), privateKeyHex)
    }

    /**
     * True when [signatureBase64] is a Varnir signed-message signature over
     * [message] by [publicKey]. Never throws: anything malformed is false.
     *
     * This says the key signed the message, nothing more. Which identity the
     * key belongs to is a ledger question (the identity's authorities).
     */
    @JvmStatic
    fun verifyMessage(message: String, signatureBase64: String, publicKey: String): Boolean {
        if (signedMessageProblem(message) != null) return false
        return Signing.verifyPayload(signedMessageText(message), signatureBase64.trim(), publicKey.trim())
    }
}

/** See [SignedMessages.signMessage]. */
fun signMessage(message: String, privateKeyHex: String): String = SignedMessages.signMessage(message, privateKeyHex)

/** See [SignedMessages.verifyMessage]. */
fun verifyMessage(message: String, signatureBase64: String, publicKey: String): Boolean =
    SignedMessages.verifyMessage(message, signatureBase64, publicKey)
