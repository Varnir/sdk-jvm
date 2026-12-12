package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonWriter
import java.io.StringWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cross-language conformance: the REQUEST bodies this SDK sends.
 *
 * `tests/vectors/requests.json` (shared with the Python port, and copied in
 * the same way `core.json` is - see `build.gradle.kts`) is generated FROM
 * `@varnir/chain-client`. `core.json` pins what the SDKs COMPUTE; this pins
 * what they SEND - verb, path and body, byte for byte after the run-varying
 * fields (`$sigs`, `$expire`) are placeholdered out exactly the way the
 * generator does it.
 *
 * Scoped to the repeat-payment guard's four new records
 * (`send.toIdentity.ref`, `send.toIdentity.repeat`,
 * `send.toExternalAddress.ref`, `transferOnLedger.ref`): this port has no
 * broader request-recorder test yet, so this drives just those four through
 * [FakeTransport] and asserts the POST body matches its named vector exactly,
 * order included.
 */
class RequestVectorTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val externalAddress = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
    private val chain = "niles"

    private val committed = """{"${'$'}umid":"umid-1","${'$'}summary":{"vote":3,"commit":1},"${'$'}streams":{"new":[]}}"""

    private val requestVectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("requests.json")
            ?: error(
                "requests.json missing. It is copied from the Python SDK at " +
                    "build time - run from the SDK root so the relative path resolves."
            )
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    /**
     * Every gateway lookup this SDK makes before falling back to L1 is
     * answered "not found" - the same as the TypeScript recorder's 404 for an
     * address it does not know, which is what routes
     * `send.toExternalAddress.ref` to the L1 path. Every POST (the submission
     * itself) is answered committed.
     */
    private fun transport(): FakeTransport {
        val transport = FakeTransport { _, body -> if (body != null) committed else "{}" }
        transport.checkedRespond = { _, _ -> 404 to """{"error":"not found"}""" }
        return transport
    }

    /** The one POST body recorded for [method] (the GET probes have none). */
    private fun vectorBody(method: String): JsonElement {
        for (element in requestVectors.getAsJsonArray("requests")) {
            val entry = element.asJsonObject
            if (entry.get("method")?.asString != method) continue
            // The transaction body: an on-ledger transfer's own-stream node read (POST /a/stream) also has one.
            if (entry.has("body") && entry.get("path")?.asString != "/a/stream") return entry.get("body")
        }
        error("no body vector recorded for '$method'")
    }

    /**
     * Mirrors `generate-requests.ts`'s `normalise`: substitutes the
     * identities, and placeholders `$sigs` values and `$expire` - the fields
     * that change every run.
     */
    private fun canonicalise(rawBody: String): String {
        val substituted = rawBody.replace(identity, "{identity}").replace(other, "{other}")
        val element = com.google.gson.JsonParser.parseString(substituted)
        return canonicalise(element)
    }

    private fun canonicalise(element: JsonElement): String {
        val writer = StringWriter()
        JsonWriter(writer).use { w -> writeCanonical(w, element, null) }
        return writer.toString()
    }

    private fun writeCanonical(w: JsonWriter, element: JsonElement, propertyName: String?) {
        if (propertyName == "\$expire") {
            w.value("{expire}")
            return
        }
        if (propertyName == "\$sigs" && element.isJsonObject) {
            w.beginObject()
            for ((key, _) in element.asJsonObject.entrySet()) {
                w.name(key)
                w.value("{sig}")
            }
            w.endObject()
            return
        }
        when {
            element.isJsonObject -> {
                w.beginObject()
                for ((key, value) in element.asJsonObject.entrySet()) {
                    w.name(key)
                    writeCanonical(w, value, key)
                }
                w.endObject()
            }
            element.isJsonArray -> {
                w.beginArray()
                for (item in element.asJsonArray) writeCanonical(w, item, null)
                w.endArray()
            }
            element.isJsonNull -> w.nullValue()
            else -> {
                val prim = element.asJsonPrimitive
                when {
                    prim.isBoolean -> w.value(prim.asBoolean)
                    prim.isNumber -> w.value(prim.asNumber)
                    else -> w.value(prim.asString)
                }
            }
        }
    }

    @Test
    fun `send to identity with ref matches TypeScript`() {
        val transport = transport()
        val client = transport.client(identity = identity, privateKey = testKey)

        client.send(chain = chain, amount = "1.5", to = other, ref = "inv-42")

        assertEquals(canonicalise(vectorBody("send.toIdentity.ref")), canonicalise(transport.bodies.last()))
    }

    @Test
    fun `send to identity with repeat matches TypeScript`() {
        val transport = transport()
        val client = transport.client(identity = identity, privateKey = testKey)

        client.send(chain = chain, amount = "1.5", to = other, ref = "inv-42", repeat = true)

        assertEquals(canonicalise(vectorBody("send.toIdentity.repeat")), canonicalise(transport.bodies.last()))
    }

    @Test
    fun `send to external address with ref matches TypeScript`() {
        val transport = transport()
        val client = transport.client(identity = identity, privateKey = testKey)

        client.send(chain = chain, amount = "1.5", to = externalAddress, ref = "inv-42")

        assertEquals(
            canonicalise(vectorBody("send.toExternalAddress.ref")),
            canonicalise(transport.bodies.last()),
        )
    }

    /**
     * Answers a confirm's three reads as `generate-requests.ts` does for
     * `confirmTransfer.heldTransfer`: a held ON-LEDGER transfer, and this key
     * at stake 80. [withRecipient] false is a proposal raised before the
     * ledger stored one. Every POST is answered committed.
     */
    private fun heldTransferTransport(withRecipient: Boolean, tenantFee: String = ""): FakeTransport {
        val wire = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(testKey))
        val recipient = if (withRecipient) {
            """
            "recipient":{"stream":"$other","wallet":"WALLETSTREAM1","toAddress":"TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7"},
            """.trimIndent()
        } else {
            ""
        }
        val d = '$'
        return FakeTransport { path, body ->
            when {
                body != null -> committed
                path.endsWith("/console/stream/PROPXFER") ->
                    """{"requiresTreasury":true,"umid":"UMIDRAISE","entry":"transfer",""" +
                        """"request":{"${d}stream":"$identity","network":"TRX-NILE","token":"#native","amount":"1500000"},""" +
                        recipient + tenantFee +
                        """"proposedBy":"${"f".repeat(64)}","expiresAt":"2099-01-01T00:00:00.000Z"}"""
                path.endsWith("/console/stream/$identity%3Astream") || path.endsWith("/console/stream/$identity:stream") ->
                    """{"authorities":[{"public":"$wire","type":"secp256k1","stake":80,"label":"treasury"}]}"""
                path.endsWith("/console/stream/$identity") -> """{"restrictions":{}}"""
                else -> "{}"
            }
        }
    }

    /**
     * `confirmTransfer.heldTransfer`: the confirm names the stored recipient
     * stream on `$o.to` - the contract credits it and refuses a confirm naming
     * any other stream. Body pinned byte for byte, order included.
     */
    @Test
    fun `confirm of a held transfer matches TypeScript`() {
        val transport = heldTransferTransport(withRecipient = true)
        transport.client(identity = identity, privateKey = testKey).confirmTransfer("PROPXFER")

        assertEquals(canonicalise(vectorBody("confirmTransfer.heldTransfer")), canonicalise(transport.bodies.single()))
    }

    /** R2 (tag-free tenancy fees): a proposal holding its fee in escrow names that shard on `$o.tenant`. */
    @Test
    fun `confirm names the escrowed tenancy fee shard`() {
        val shard = "5".repeat(64)
        for ((state, named) in listOf("held" to true, "paid" to false)) {
            val transport = heldTransferTransport(withRecipient = true, tenantFee = """"tenantFee":{"state":"$state","shard":"$shard","fee":"12"},""")
            transport.client(identity = identity, privateKey = testKey).confirmTransfer("PROPXFER")
            val outputs = com.google.gson.JsonParser.parseString(transport.bodies.single()).asJsonObject
                .getAsJsonObject("\$tx").getAsJsonObject("\$o")
            assertEquals(if (named) listOf("approved", "to", "tenant") else listOf("approved", "to"), outputs.keySet().toList(), state)
            if (named) assertEquals(shard, outputs.getAsJsonObject("tenant").get("\$stream").asString)
        }
    }

    @Test
    fun `confirm of a legacy transfer proposal is refused before sending`() {
        val transport = heldTransferTransport(withRecipient = false)
        val error = assertFailsWith<VarnirException> {
            transport.client(identity = identity, privateKey = testKey).confirmTransfer("PROPXFER")
        }
        assertEquals(VarnirErrorCode.VALIDATION, error.code)
        assertTrue(error.message!!.contains("proposal predates recipient storage; void and resubmit"))
        assertTrue(transport.bodies.isEmpty(), "nothing may be submitted for a legacy proposal")
    }

    /** Every recorded request for [method], in order. */
    private fun vectorRequests(method: String): List<JsonObject> =
        requestVectors.getAsJsonArray("requests").map { it.asJsonObject }.filter { it.get("method")?.asString == method }

    /**
     * `send.toExternalAddress.speed`: the generator answers THIS withdrawal
     * (committed, umid `c0ffee...`) so the speed record that follows it is
     * reached. Pinned here: the withdrawal's `$tx` (identical to one without
     * a speed), then the signed `POST {api}/api/withdrawals/speed` - its body
     * byte for byte (`{"umid":...,"speed":...}`, that order) and its header
     * names.
     */
    @Test
    fun `send to external address with explicit speed matches TypeScript`() {
        val method = "send.toExternalAddress.speed"
        val recorded = vectorRequests(method)
        val speedUmid = "c0ffee".padEnd(64, '0')

        val transport = FakeTransport { _, body ->
            if (body != null) """{"${'$'}umid":"$speedUmid","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[],"updated":[]}}"""
            else "{}"
        }
        transport.checkedRespond = { _, _ -> 404 to """{"error":"not found"}""" }
        val client = transport.client(identity = identity, privateKey = testKey)
        client.withdrawalSpeedRetryDelayMs = 0

        val result = client.send(chain = chain, amount = "1.5", to = externalAddress, speed = PayoutSpeed.INSTANT)
        assertEquals(PayoutSpeed.INSTANT, result.speed)
        assertEquals(true, result.speedRecorded)

        // The own-stream node read (W2: is this sender a tenancy member?) is a POST too; this fake transport
        // answers it with no node, so the sender counts as a hub user and the plain withdrawal goes out.
        val ledgerPost = recorded.single {
            it.get("base").asString == "gateway" && it.get("verb").asString == "POST" && it.get("path").asString != "/a/stream"
        }
        assertEquals(canonicalise(ledgerPost.get("body")), canonicalise(transport.bodies.single()))

        val speedPost = recorded.single { it.get("base").asString == "api" }
        assertEquals("POST", speedPost.get("verb").asString)
        val call = transport.apiCalls.single()
        assertEquals(client.config.apiBaseUrl.trimEnd('/') + speedPost.get("path").asString, call.url)
        // Byte for byte: the vector body re-serialised compactly in its own key order.
        assertEquals(Gson().toJson(speedPost.get("body")), call.body)
        assertEquals(
            speedPost.getAsJsonArray("headers").map { it.asString }.sorted(),
            call.headers.keys.sorted(),
        )
        // Omitted, the same send makes no API request (every other send vector).
        assertEquals(1, recorded.count { it.get("base").asString == "api" })
    }

    @Test
    fun `transferOnLedger with ref matches TypeScript`() {
        val transport = transport()
        val client = transport.client(identity = identity, privateKey = testKey)

        client.transferOnLedger(chain = chain, amount = "1.5", toIdentity = other, ref = "inv-42")

        assertEquals(canonicalise(vectorBody("transferOnLedger.ref")), canonicalise(transport.bodies.last()))
    }

    @Test
    fun `ref outside 1 to 256 chars raises VALIDATION before any request`() {
        val transport = transport()
        val client = transport.client(identity = identity, privateKey = testKey)

        val error = assertFailsWith<VarnirException> {
            client.send(chain = chain, amount = "1.5", to = other, ref = "")
        }
        assertEquals(VarnirErrorCode.VALIDATION, error.code)
        assertTrue(transport.bodies.isEmpty())

        val tooLong = "x".repeat(257)
        val error2 = assertFailsWith<VarnirException> {
            client.transferOnLedger(chain = chain, amount = "1.5", toIdentity = other, ref = tooLong)
        }
        assertEquals(VarnirErrorCode.VALIDATION, error2.code)
        assertTrue(transport.bodies.isEmpty())
    }
}
