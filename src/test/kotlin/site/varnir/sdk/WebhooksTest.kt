package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [Webhooks.verifyWebhookSignature] / [Webhooks.verifyWebhookRequest] - the
 * receiver's half of the X-Varnir-Signature scheme. Mirrors the reference's
 * `webhook-verify.test.ts`.
 *
 * The expected signatures are NOT produced by the code under test (the JDK's
 * `javax.crypto.Mac`). They were computed outside the JVM and hard-coded:
 *
 * ```
 * python3 -c 'import hmac,hashlib; print(hmac.new(SECRET, b"1767225600." + BODY, hashlib.sha256).hexdigest())'
 * printf '%s' '1767225600.<BODY>' | openssl dgst -sha256 -hmac '<SECRET>'
 * ```
 *
 * Python's `hmac` and OpenSSL agreed on [GOOD_HEX]. A verifier that agreed
 * only with itself would prove nothing.
 */
class WebhooksTest {

    private companion object {
        const val SECRET = "whsec_3f9a1c2e7b4d6a8f0e1d2c3b4a5f6e7d"
        const val NOW_MS = 1_767_225_600_000L // 2026-01-01T00:00:00Z
        const val TIMESTAMP = "1767225600"

        // Non-ASCII on purpose: the message is BYTES, and a UTF-8 slip shows up here.
        const val BODY = """{"event":"invoice.paid","invoiceId":"inv_42","amount":"1.5","memo":"café ☕"}"""

        const val GOOD_HEX = "f829d9ba9182c3277dcab44d9f2fefe9ce3e6d56e7fa8e3b61b355d289e3c065"
        const val GOOD = "v1=$GOOD_HEX"

        /** Python hmac over "<TIMESTAMP + offset>." + BODY, keyed by SECRET. */
        val AT_OFFSET = mapOf(
            -300L to "942346097358a77ce11f958d7bbefac4b2f64507e676c5d7f3563ceb83988f9a",
            300L to "5513fa0b680bb4dda05c26335e1cdfd64462cff9567cd47c4667ff93764f2d66",
            -301L to "030072f64df07c8fe4454744c06ca7efcf503c8a865943e95850c031997dbafa",
            301L to "0a9b25c5576886a300b559c112d839acb9a5ff889e87f0fd50a2c03024a4a13f",
            -600L to "0975d5da5fbf197cd29b00a892c22a065d5861ef535b7799801d6afbf94d0d2e",
            -10L to "701c90bc3643cef94b5f29e7b872b8598bf6b96a9b9d891846260f2c0acdba96",
        )

        /** Not valid UTF-8, and its Python hmac over "1767225600." + these bytes. */
        val RAW_BYTES = byteArrayOf(0x7b, 0xff.toByte(), 0xfe.toByte(), 0x00, 0x7d)
        const val RAW_HEX = "5f2694c19543b21bc9de52fae563d0bcf8bc1a6bb2202b7544599a7f681aa2ce"
    }

    private fun verify(
        secret: String? = SECRET,
        body: String? = BODY,
        timestamp: String? = TIMESTAMP,
        signature: String? = GOOD,
        tolerance: Long = Webhooks.WEBHOOK_TOLERANCE_SECONDS,
    ): Boolean = Webhooks.verifyWebhookSignature(secret, body, timestamp, signature, tolerance, NOW_MS)

    private fun at(offset: Long, tolerance: Long = Webhooks.WEBHOOK_TOLERANCE_SECONDS): Boolean =
        verify(timestamp = (TIMESTAMP.toLong() + offset).toString(), signature = "v1=${AT_OFFSET.getValue(offset)}", tolerance = tolerance)

    @Test
    fun `constants match the sender`() {
        assertEquals("x-varnir-timestamp", Webhooks.WEBHOOK_TIMESTAMP_HEADER)
        assertEquals("x-varnir-signature", Webhooks.WEBHOOK_SIGNATURE_HEADER)
        assertEquals(300L, Webhooks.WEBHOOK_TOLERANCE_SECONDS)
    }

    @Test
    fun `an independently computed vector verifies`() {
        assertTrue(verify())
        assertTrue(verify(signature = "v1=" + GOOD_HEX.uppercase()), "uppercase hex from a lenient sender")
        assertTrue(Webhooks.verifyWebhookSignature(SECRET, BODY.toByteArray(Charsets.UTF_8), TIMESTAMP, GOOD, 300, NOW_MS))
    }

    @Test
    fun `tampering fails`() {
        assertFalse(verify(body = BODY.replace("1.5", "15")), "tampered body")
        assertFalse(verify(body = BODY + "\n"), "trailing newline - raw bytes, exactly")
        assertFalse(verify(body = BODY.replace(",", ", ")), "re-serialised JSON")
        assertFalse(verify(timestamp = (TIMESTAMP.toLong() + 1).toString()), "tampered timestamp in tolerance")
        val flipped = GOOD.dropLast(1) + (if (GOOD.endsWith("0")) "1" else "0")
        assertFalse(verify(signature = flipped), "one hex digit")
        assertFalse(verify(secret = SECRET + "x"), "wrong secret")
        assertFalse(verify(secret = ""), "empty secret")
        assertFalse(verify(secret = null), "null secret")
    }

    @Test
    fun `tolerance is 300 s either way, inclusive`() {
        assertTrue(at(-300), "exactly 300 s old")
        assertTrue(at(300), "exactly 300 s ahead")
        assertFalse(at(-301), "301 s old")
        assertFalse(at(301), "301 s ahead")
        assertTrue(at(-600, tolerance = 900), "tolerance widens")
        assertTrue(at(-10))
        assertFalse(at(-10, tolerance = 5), "tolerance narrows")
    }

    @Test
    fun `the default clock is the system clock`() {
        // The vector is dated 2026-01-01, far more than 300 s before any clock
        // this test runs on, so with no nowMillis it must be stale.
        assertFalse(Webhooks.verifyWebhookSignature(SECRET, BODY, TIMESTAMP, GOOD))
        assertTrue(Webhooks.verifyWebhookSignature(SECRET, BODY, TIMESTAMP, GOOD, nowMillis = NOW_MS))
    }

    @Test
    fun `malformed headers are false, never a throw`() {
        assertFalse(verify(signature = GOOD_HEX), "bare hex without v1= (the old scheme)")
        assertFalse(verify(signature = "v2=$GOOD_HEX"))
        assertFalse(verify(signature = null))
        assertFalse(verify(timestamp = null))
        for (ts in listOf("", "abc", "1767225600.5", "-1767225600", "1.7672256e9", " ", "0x69559b00", "١٧٦٧٢٢٥٦٠٠")) {
            assertFalse(verify(timestamp = ts), "timestamp '$ts'")
        }
        assertFalse(verify(signature = GOOD.take(20)), "truncated")
        assertFalse(verify(body = null), "null body")
        assertFalse(Webhooks.verifyWebhookSignature(null, null as ByteArray?, null, null))
    }

    @Test
    fun `byte bodies are used byte for byte`() {
        assertTrue(Webhooks.verifyWebhookSignature(SECRET, RAW_BYTES, TIMESTAMP, "v1=$RAW_HEX", 300, NOW_MS))
        val flipped = RAW_BYTES.copyOf().also { it[3] = 0x01 }
        assertFalse(Webhooks.verifyWebhookSignature(SECRET, flipped, TIMESTAMP, "v1=$RAW_HEX", 300, NOW_MS))
    }

    @Test
    fun `verifyWebhookRequest reads the headers case-insensitively`() {
        fun request(headers: Map<String, *>?, body: String = BODY, now: Long = NOW_MS) =
            Webhooks.verifyWebhookRequest(SECRET, body, headers, nowMillis = now)

        assertTrue(request(mapOf("X-Varnir-Timestamp" to TIMESTAMP, "X-Varnir-Signature" to GOOD)))
        assertTrue(request(mapOf("x-varnir-timestamp" to TIMESTAMP, "x-varnir-signature" to GOOD, "host" to "example.test")))
        assertTrue(
            Webhooks.verifyWebhookRequest(
                SECRET, BODY.toByteArray(Charsets.UTF_8),
                mapOf("X-VARNIR-TIMESTAMP" to TIMESTAMP, "X-Varnir-Signature" to GOOD), nowMillis = NOW_MS,
            ),
        )
        // java.net.http.HttpHeaders.map() / Spring HttpHeaders shape.
        assertTrue(request(mapOf("x-varnir-timestamp" to listOf(TIMESTAMP), "x-varnir-signature" to listOf(GOOD))))
        assertTrue(request(mapOf("x-varnir-timestamp" to arrayOf(TIMESTAMP), "x-varnir-signature" to arrayOf(GOOD))))
        assertFalse(request(mapOf("x-varnir-timestamp" to TIMESTAMP, "x-varnir-signature" to listOf(GOOD, GOOD))), "sent twice")
        assertFalse(request(mapOf("x-varnir-signature" to GOOD)), "missing timestamp")
        assertFalse(request(emptyMap<String, String>()))
        assertFalse(request(mapOf("x-varnir-timestamp" to TIMESTAMP, "x-varnir-signature" to GOOD), now = NOW_MS + 301_000), "stale")
        assertFalse(request(null))
        assertFalse(request(mapOf("x-varnir-timestamp" to 1767225600L, "x-varnir-signature" to GOOD)), "non-string value")
    }
}
