package site.varnir.sdk

import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Verifying a Varnir webhook delivery - for the RECEIVER, which holds only the
 * webhook signing secret (`getWebhookSettings`), not a client or a key.
 * Nothing here needs a [VarnirClient]. Ported from the reference's
 * `webhooks.ts`.
 *
 * The scheme:
 *
 * ```
 * X-Varnir-Timestamp: <unix seconds>
 * X-Varnir-Signature: v1=<lowercase hex HMAC-SHA256>
 * ```
 *
 * The HMAC is over the bytes of `"{timestamp}.{rawBody}"`, keyed with the
 * secret's UTF-8 bytes. Signing the timestamp is what stops replay: a captured
 * delivery re-sent later has a stale timestamp, and changing the timestamp
 * breaks the signature. Receivers allow [WEBHOOK_TOLERANCE_SECONDS] either
 * side of their own clock.
 *
 * `v1=` versions the scheme. The pre-timestamp scheme sent a bare hex HMAC of
 * the body alone; this verifier refuses it rather than accepting an unstamped
 * (replayable) delivery.
 *
 * HMAC-SHA256 is the JDK's own `javax.crypto.Mac` - Varnir implements no
 * cryptography here either.
 *
 * **Verify the RAW body, exactly as received, before parsing any JSON.** A
 * re-serialised parse will not match.
 */
object Webhooks {

    /** The delivery's unix-seconds timestamp header (lowercase; HTTP header names are case-insensitive). */
    const val WEBHOOK_TIMESTAMP_HEADER = "x-varnir-timestamp"

    /** The delivery's `v1=<hex>` signature header (lowercase; HTTP header names are case-insensitive). */
    const val WEBHOOK_SIGNATURE_HEADER = "x-varnir-signature"

    /** How far, in seconds, a delivery's timestamp may be from the receiver's clock, either way. */
    const val WEBHOOK_TOLERANCE_SECONDS: Long = 300

    private const val SIGNATURE_PREFIX = "v1="

    /** A hex SHA-256 HMAC is exactly 64 characters. */
    private val SIGNATURE_HEX = Regex("^[0-9a-f]{64}$")

    /** Unix seconds: ASCII digits only - no sign, no fraction, no exponent. */
    private val TIMESTAMP = Regex("^[0-9]{1,15}$")

    /**
     * Whether a webhook delivery really came from Varnir, recently. Pass the
     * RAW body bytes exactly as received - before any JSON parsing - and
     * reject the delivery (do not process it) when this returns false.
     *
     * Returns false, never throws, for: a missing secret, timestamp or
     * signature; a signature without the `v1=` prefix; a timestamp that is
     * not a whole number of seconds; a timestamp more than [toleranceSeconds]
     * in the past OR the future (the boundary itself is accepted); and a
     * signature that does not match. The comparison is constant-time.
     *
     * [body] is appended to the signed message as-is, never decoded: decoding
     * would silently rewrite bytes that are not valid UTF-8 and the HMAC would
     * stop matching.
     *
     * @param nowMillis the receiver's clock, ms since the epoch; injectable for tests.
     */
    @JvmStatic
    @JvmOverloads
    fun verifyWebhookSignature(
        secret: String?,
        body: ByteArray?,
        timestamp: String?,
        signature: String?,
        toleranceSeconds: Long = WEBHOOK_TOLERANCE_SECONDS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = try {
        verify(secret, body, timestamp, signature, toleranceSeconds, nowMillis)
    } catch (_: Exception) {
        false
    }

    /**
     * [verifyWebhookSignature] for a body held as text. The text is encoded as
     * UTF-8, which is only correct when it IS the raw body - prefer the
     * [ByteArray] overload when the framework hands you bytes.
     */
    @JvmStatic
    @JvmOverloads
    fun verifyWebhookSignature(
        secret: String?,
        body: String?,
        timestamp: String?,
        signature: String?,
        toleranceSeconds: Long = WEBHOOK_TOLERANCE_SECONDS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = verifyWebhookSignature(
        secret, body?.toByteArray(Charsets.UTF_8), timestamp, signature, toleranceSeconds, nowMillis,
    )

    /**
     * [verifyWebhookSignature], reading `X-Varnir-Timestamp` and
     * `X-Varnir-Signature` out of [headers] case-insensitively. Takes a map of
     * header name to either a `String` or a list/array of values - so both a
     * plain `Map<String, String>` and `java.net.http.HttpHeaders.map()` /
     * Spring's `HttpHeaders` (`Map<String, List<String>>`) work. A header that
     * arrives more than once is treated as missing. Same rules otherwise:
     * pass the RAW body, before JSON parsing, and reject on false.
     */
    @JvmStatic
    @JvmOverloads
    fun verifyWebhookRequest(
        secret: String?,
        rawBody: ByteArray?,
        headers: Map<String, *>?,
        toleranceSeconds: Long = WEBHOOK_TOLERANCE_SECONDS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = try {
        val stamp = headerValue(headers, WEBHOOK_TIMESTAMP_HEADER)
        val signature = headerValue(headers, WEBHOOK_SIGNATURE_HEADER)
        verifyWebhookSignature(secret, rawBody, stamp, signature, toleranceSeconds, nowMillis)
    } catch (_: Exception) {
        false
    }

    /** [verifyWebhookRequest] for a body held as text (encoded as UTF-8). */
    @JvmStatic
    @JvmOverloads
    fun verifyWebhookRequest(
        secret: String?,
        rawBody: String?,
        headers: Map<String, *>?,
        toleranceSeconds: Long = WEBHOOK_TOLERANCE_SECONDS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = verifyWebhookRequest(
        secret, rawBody?.toByteArray(Charsets.UTF_8), headers, toleranceSeconds, nowMillis,
    )

    private fun verify(
        secret: String?,
        body: ByteArray?,
        timestamp: String?,
        signature: String?,
        toleranceSeconds: Long,
        nowMillis: Long,
    ): Boolean {
        if (secret.isNullOrEmpty() || body == null || timestamp == null || signature == null) return false

        val stamp = timestamp.trim()
        if (!TIMESTAMP.matches(stamp)) return false
        val nowSeconds = Math.floorDiv(nowMillis, 1000L)
        if (Math.abs(nowSeconds - stamp.toLong()) > toleranceSeconds) return false

        val presented = signature.trim()
        if (!presented.startsWith(SIGNATURE_PREFIX)) return false
        // Lowercased so a lenient sender's uppercase hex still verifies, as the reference does.
        val presentedHex = presented.substring(SIGNATURE_PREFIX.length).lowercase(Locale.ROOT)
        if (!SIGNATURE_HEX.matches(presentedHex)) return false

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update("$stamp.".toByteArray(Charsets.UTF_8))
        mac.update(body)
        val expectedHex = mac.doFinal().joinToString("") { "%02x".format(it) }

        // Constant-time over the (equal-length, ASCII) hex strings.
        return MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.US_ASCII),
            presentedHex.toByteArray(Charsets.US_ASCII),
        )
    }

    /** One header's value, looked up case-insensitively; null when absent or sent more than once. */
    private fun headerValue(headers: Map<String, *>?, name: String): String? {
        if (headers == null) return null
        for ((key, value) in headers) {
            if (key.lowercase(Locale.ROOT) != name) continue
            return when (value) {
                is String -> value
                is Collection<*> -> (value.singleOrNull() as? String)?.takeIf { value.size == 1 }
                is Array<*> -> (value.singleOrNull() as? String)?.takeIf { value.size == 1 }
                else -> null
            }
        }
        return null
    }
}
