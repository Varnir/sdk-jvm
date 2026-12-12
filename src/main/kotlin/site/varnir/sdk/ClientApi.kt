package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** A key pair, both halves, as this SDK encodes them. */
data class KeyPairHex(val privateKey: String, val publicKey: String) {
    init {
        require(privateKey.isNotEmpty() && publicKey.isNotEmpty()) {
            "a key pair needs both halves - a client left holding only one cannot " +
                "sign and cannot be repaired"
        }
    }
}

/** URL-encode a path segment. */
internal fun encodeSegment(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

/**
 * Sign REST calls with an already-attached key instead of this identity's own
 * onboarding key.
 *
 * Attach the key once with [addKey] using [KeyRole.OFFLEDGER], keep the private
 * half somewhere of your own, and pass both halves back here every time you
 * construct a client. Nothing is generated or registered by this call; it only
 * chooses which key signs.
 *
 * **That cuts both ways.** The attached key is scoped - that is the point of it
 * - so every LATER call on this client is scoped too, including ones that have
 * nothing to do with why you attached it. A key with only `invoices:create`
 * then calling [setWebhookUrl] fails with "does not have the 'webhooks:manage'
 * permission", even while you are still holding the onboarding key that would
 * have been allowed. Call [useOwnKey] to switch back.
 */
fun VarnirClient.useApiKey(keyPair: KeyPairHex) {
    // Validated by KeyPairHex's own init, because the unvalidated version
    // reached the exact state useOwnKey refuses to create: a client left with
    // no signing key at all and no way back.
    apiKey = keyPair
}

/** Sign REST calls with this identity's own key again. */
fun VarnirClient.useOwnKey() {
    if (privateKey.isNullOrEmpty()) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "useOwnKey: this client was constructed without the identity's own key, " +
                "so there is nothing to switch back to. Construct it with privateKey.",
        )
    }
    apiKey = null
}

/** Which key signs a REST call right now. */
internal fun VarnirClient.signingKeyForApi(): KeyPairHex {
    apiKey?.let { return it }
    privateKey?.let { return KeyPairHex(it, Signing.publicKeyForPrivateKey(it)) }

    throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "this client has no signing key at all - construct it with privateKey, " +
            "or call useApiKey.",
    )
}

/**
 * The identity's OWN key pair - the onboarding key this client was
 * constructed with - regardless of any [useApiKey]. Null for a read client.
 *
 * For the few routes that accept only the identity's own key (they derive the
 * identity from the signing public key, which an attached off-ledger key does
 * not hash to). Handles both encodings: a classical key derives its public
 * half, a post-quantum key carries it.
 */
internal fun VarnirClient.ownKeyPair(): KeyPairHex? {
    val key = privateKey?.takeIf { it.isNotEmpty() } ?: return null
    val publicKey = if (Keys.isPostQuantum(key)) Keys.publicKeyOfPostQuantumPrivateKey(key)
    else Signing.publicKeyForPrivateKey(key)
    return KeyPairHex(key, publicKey)
}

/**
 * The three auth headers a signed scanner route verifies, in the order they
 * are sent: `X-Varnir-Api-Key` (the signer's public key),
 * `X-Varnir-Timestamp` (ms since the epoch) and `X-Varnir-Signature` over
 * `"{routeTag}\n{timestamp}\n{body}"`. The port of the reference's
 * `buildApiKeyAuthHeaders`.
 *
 * [body] must be the exact string that is sent. Built fresh per attempt: the
 * timestamp is part of the signed message and the API refuses one more than
 * five minutes off its clock.
 */
internal fun apiKeyAuthHeaders(routeTag: String, body: String, signingKey: KeyPairHex): Map<String, String> {
    val timestamp = System.currentTimeMillis().toString()
    val signature = Signing.signPayload("$routeTag\n$timestamp\n$body", signingKey.privateKey)
    return linkedMapOf(
        "X-Varnir-Api-Key" to signingKey.publicKey,
        "X-Varnir-Timestamp" to timestamp,
        "X-Varnir-Signature" to signature,
    )
}

/**
 * An unsigned read against the scanner API.
 *
 * Deliberately no extra request headers: this has to stay a CORS "simple
 * request" so a browser sends it without a preflight.
 */
internal fun VarnirClient.apiGet(path: String): JsonElement {
    val answer = try {
        transport.apiExchange("GET", config.apiBaseUrl.trimEnd('/') + path, emptyMap(), null, Transport.DEFAULT_TIMEOUT)
    } catch (exception: Exception) {
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE, "GET $path did not answer", cause = exception
        )
    }

    if (answer.status !in 200..299) {
        throw VarnirException(
            VarnirErrorCode.NOT_FOUND, "GET $path responded ${answer.status}."
        )
    }
    return parseJson(answer.body, path)
}

/**
 * A signed call against the scanner API.
 *
 * The signature covers `"{routeTag}\n{timestamp}\n{body}"`, and the body is
 * signed and sent as the **same string** - re-encoding a parsed object is not
 * guaranteed to round-trip identically, and a different key order is a
 * different signature.
 *
 * These routes are scope-gated, so a refusal is classified rather than thrown
 * as a generic failure: a key lacking a permission must surface as
 * [VarnirErrorCode.SCOPE_DENIED].
 */
internal fun VarnirClient.apiSigned(
    method: String,
    path: String,
    routeTag: String,
    body: String?,
): JsonElement {
    val signingKey = signingKeyForApi()

    val headers = LinkedHashMap<String, String>()
    headers.putAll(apiKeyAuthHeaders(routeTag, body ?: "", signingKey))
    if (body != null) headers["content-type"] = "application/json"

    val answer = try {
        transport.apiExchange(method, config.apiBaseUrl.trimEnd('/') + path, headers, body, Transport.DEFAULT_TIMEOUT)
    } catch (exception: Exception) {
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE, "$routeTag did not answer", cause = exception
        )
    }

    if (answer.status !in 200..299) {
        val message = tryReadError(answer.body)
            ?: "$routeTag failed (HTTP ${answer.status})."
        throw VarnirException(Errors.classifyRejectionMessage(message), message)
    }

    return if (answer.body.isBlank()) JsonParser.parseString("{}")
    else parseJson(answer.body, routeTag)
}

private fun tryReadError(body: String): String? = try {
    val parsed = JsonParser.parseString(body)
    if (parsed.isJsonObject) Json.str(parsed, "error") else null
} catch (_: JsonSyntaxException) {
    null
}

private fun parseJson(body: String, what: String): JsonElement = try {
    JsonParser.parseString(body)
} catch (exception: JsonSyntaxException) {
    throw VarnirException(
        VarnirErrorCode.NODE_UNREACHABLE,
        "$what answered with something that is not JSON.",
        cause = exception,
    )
}

/**
 * A minimal JSON object writer that preserves the order fields are added in.
 *
 * The scanner routes sign the request body as a string, so the bytes matter
 * here for the same reason they matter in a `$tx`. This builds that string
 * once, and the identical string is what gets sent.
 *
 * An unsupplied optional field is ABSENT, never present-and-null - the same
 * rule the transaction builders follow.
 */
internal fun jsonBody(vararg fields: Pair<String, Any?>): String {
    val builder = StringBuilder("{")
    var first = true

    for ((key, value) in fields) {
        if (value == null) continue
        if (!first) builder.append(',')
        first = false

        appendJsonString(builder, key)
        builder.append(':')

        when (value) {
            is String -> appendJsonString(builder, value)
            is Boolean -> builder.append(if (value) "true" else "false")
            is List<*> -> {
                builder.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) builder.append(',')
                    appendJsonString(builder, item.toString())
                }
                builder.append(']')
            }
            else -> builder.append(value.toString())
        }
    }

    return builder.append('}').toString()
}

/**
 * Writes a JSON string the way `JSON.stringify` does: the two characters JSON
 * requires plus control characters below 0x20, and everything else - including
 * all non-ASCII - through as raw UTF-8.
 *
 * Gson is deliberately not used for this. Its writer escapes HTML-sensitive
 * characters by default, which would make the body this SDK signs differ from
 * the body the reference client sends for the same invoice. Both are valid
 * JSON; only one matches the signature.
 */
private fun appendJsonString(builder: StringBuilder, value: String) {
    builder.append('"')
    for (c in value) {
        when {
            c == '"' -> builder.append("\\\"")
            c == '\\' -> builder.append("\\\\")
            c == '\b' -> builder.append("\\b")
            c == '' -> builder.append("\\f")
            c == '\n' -> builder.append("\\n")
            c == '\r' -> builder.append("\\r")
            c == '\t' -> builder.append("\\t")
            c < ' ' -> builder.append("\\u").append("%04x".format(c.code))
            else -> builder.append(c)
        }
    }
    builder.append('"')
}
