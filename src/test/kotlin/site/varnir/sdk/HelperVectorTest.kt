package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pure helpers (G2 hold parsers, G4 `recoveryIds`, G6), pinned to the
 * golden vectors in `core.json` generated from `@varnir/chain-client`.
 */
class HelperVectorTest {

    private val vectors: JsonObject = run {
        val stream = javaClass.classLoader.getResourceAsStream("core.json")
            ?: error("core.json missing - it is copied from the Python SDK at build time")
        Gson().fromJson(stream.reader(), JsonObject::class.java)
    }

    private fun cases(key: String): JsonArray = vectors.getAsJsonArray(key)

    private fun str(o: JsonObject, name: String): String = o.get(name).asString

    private fun holdJson(h: TransferHold?): JsonElement {
        if (h == null) return JsonNull.INSTANCE
        return JsonObject().apply {
            addProperty("id", h.id)
            addProperty("until", h.until)
            addProperty("state", h.state.wire)
            addProperty("reason", h.reason)
            if (h.emailed == null) add("emailed", JsonNull.INSTANCE) else addProperty("emailed", h.emailed)
            addProperty("kind", h.kind)
            addProperty("attemptsLeft", h.attemptsLeft)
        }
    }

    // -- G6 ---------------------------------------------------------------

    @Test
    fun `signed messages match TypeScript`() {
        val v = vectors.getAsJsonObject("signedMessages")
        assertEquals(str(v, "prefix"), SignedMessages.PREFIX)
        assertEquals(v.get("maxBytes").asInt, SignedMessages.MAX_BYTES)
        val privateKey = str(v, "privateKey")
        val publicKey = str(v, "publicKey")

        for (e in v.getAsJsonArray("sign")) {
            val c = e.asJsonObject
            val message = str(c, "message")
            assertEquals(str(c, "text"), SignedMessages.signedMessageText(message), "text of '${message.take(20)}'")
            // secp256k1 signatures are deterministic (RFC 6979), so they pin byte for byte.
            assertEquals(str(c, "signature"), signMessage(message, privateKey), "signature of '${message.take(20)}'")
            assertTrue(verifyMessage(message, str(c, "signature"), publicKey))
        }
        for (e in v.getAsJsonArray("refuse")) {
            val c = e.asJsonObject
            assertEquals(str(c, "problem"), SignedMessages.signedMessageProblem(str(c, "message")))
            val refused = runCatching { signMessage(str(c, "message"), privateKey) }
            assertTrue(refused.isFailure, "signing must refuse: ${str(c, "problem")}")
        }
        for (e in v.getAsJsonArray("verify")) {
            val c = e.asJsonObject
            assertEquals(
                c.get("expected").asBoolean,
                verifyMessage(str(c, "message"), str(c, "signature"), str(c, "publicKey")),
                "verify '${str(c, "message").take(20)}' / '${str(c, "signature").take(12)}'",
            )
        }
    }

    @Test
    fun `post-quantum signed messages round-trip`() {
        // Falcon-512 and ML-DSA-65 signatures are hedged upstream, so they are
        // not byte-pinned: sign then verify, and a changed message must not verify.
        for (type in listOf(Keys.FALCON_512, Keys.ML_DSA_65)) {
            val pair = Signing.generateKey(type)
            val signature = signMessage("I control this wallet.", pair.privateKey)
            assertTrue(verifyMessage("I control this wallet.", signature, pair.publicKey), type)
            assertFalse(verifyMessage("I control this wallet!", signature, pair.publicKey), type)
        }
    }

    @Test
    fun `the length in a signed message is the UTF-8 byte length`() {
        // 'e acute' is two bytes.
        assertEquals("\u0019Varnir Signed Message:\n2é", SignedMessages.signedMessageText("é"))
        assertTrue(SignedMessages.signedMessageProblem("é".repeat(1025)) != null)
        assertEquals(null, SignedMessages.signedMessageProblem("é".repeat(1024)))
    }

    @Test
    fun `findLookalike matches TypeScript`() {
        for (e in cases("findLookalike")) {
            val c = e.asJsonObject
            val trusted = c.getAsJsonArray("trusted").map { it.asString }
            val got = findLookalike(str(c, "network"), str(c, "candidate"), trusted)
            val expected = c.get("expected")
            if (expected.isJsonNull) {
                assertEquals(null, got, str(c, "name"))
            } else {
                val x = expected.asJsonObject
                assertEquals(
                    Lookalike(str(x, "of"), if (str(x, "level") == "strong") LookalikeLevel.STRONG else LookalikeLevel.WEAK, x.get("start").asInt, x.get("end").asInt),
                    got,
                    str(c, "name"),
                )
            }
        }
    }

    @Test
    fun `payoutStatus matches TypeScript`() {
        for (e in cases("payoutStatus")) {
            val c = e.asJsonObject
            val input = c.getAsJsonObject("input")
            fun opt(name: String) = input.get(name)?.takeIf { !it.isJsonNull }?.asString
            val got = payoutStatus(str(input, "status"), opt("outcome"), opt("kind"), opt("hold"), opt("refundAt"))
            val x = c.getAsJsonObject("expected")
            assertEquals(str(x, "tone"), got.tone.wire, input.toString())
            assertEquals(str(x, "label"), got.label, input.toString())
            assertEquals(x.get("detail").takeIf { !it.isJsonNull }?.asString, got.detail, input.toString())
            assertEquals(x.get("final").asBoolean, got.final, input.toString())
        }
    }

    @Test
    fun `parsePlanLimit matches TypeScript`() {
        for (e in cases("parsePlanLimit")) {
            val c = e.asJsonObject
            val got = PlanLimits.parsePlanLimit(c.get("body"))
            val expected = c.get("expected")
            if (expected.isJsonNull) {
                assertEquals(null, got, c.get("body").toString())
                continue
            }
            val x = expected.asJsonObject
            checkNotNullRefusal(got, c.get("body").toString())
            got!!
            assertEquals(str(x, "limit"), got.limit)
            assertEquals(str(x, "planId"), got.planId)
            assertEquals(str(x, "planName"), got.planName)
            assertEquals(x.get("count").asLong, got.count)
            assertEquals(x.get("cap").asLong, got.cap)
            assertEquals(x.get("network")?.asString, got.network)
            assertEquals(x.get("over")?.asBoolean ?: false, got.over)
            assertEquals(x.get("stale")?.asBoolean ?: false, got.stale)
            assertEquals(str(x, "error"), got.error, c.get("body").toString())
            assertEquals("plan_limit", got.code)
        }
    }

    private fun checkNotNullRefusal(got: PlanLimitRefusal?, what: String) = assertTrue(got != null, "a refusal for $what")

    @Test
    fun `advancedOfferedOn matches TypeScript`() {
        for (e in cases("advancedOfferedOn")) {
            val c = e.asJsonObject
            assertEquals(
                c.get("expected").asBoolean,
                advancedOfferedOn(str(c, "network"), str(c, "environment")),
                "${str(c, "network")} on ${str(c, "environment")}",
            )
        }
    }

    @Test
    fun `marketsAccessMessage matches TypeScript`() {
        for (e in cases("marketsAccessMessage")) {
            val c = e.asJsonObject
            val f = c.getAsJsonObject("fields")
            val fields = MarketsAccessFields(str(f, "operator"), str(f, "tenant"), str(f, "identity"), str(f, "nonce"), f.get("at").asLong)
            assertEquals(str(c, "expected"), marketsAccessMessage(fields, str(c, "action")))
        }
        val f = cases("marketsAccessMessage").first().asJsonObject.getAsJsonObject("fields")
        val fields = MarketsAccessFields(str(f, "operator"), str(f, "tenant"), str(f, "identity"), str(f, "nonce"), f.get("at").asLong)
        // The action defaults to join.
        assertEquals(marketsAccessMessage(fields, "join"), marketsAccessMessage(fields))
    }

    @Test
    fun `membershipMasterOf matches TypeScript`() {
        for (e in cases("membershipMasterOf")) {
            val c = e.asJsonObject
            val expected = c.get("expected").takeIf { !it.isJsonNull }?.asString
            assertEquals(expected, membershipMasterOf(c.get("tm")), c.get("tm").toString())
        }
    }

    @Test
    fun `orderNeedsApproval matches TypeScript`() {
        for (e in cases("orderNeedsApproval")) {
            val c = e.asJsonObject
            val key = c.getAsJsonObject("key")
            val give = c.getAsJsonObject("give")
            val got = orderNeedsApproval(
                c.get("state"),
                key.get("stake").asInt,
                key.get("policy")?.takeIf { it.isJsonObject }?.asJsonObject,
                str(give, "network"), str(give, "token"), str(give, "amount"),
            )
            assertEquals(c.get("expected").asBoolean, got, str(c, "name"))
        }
    }

    // -- G4 ---------------------------------------------------------------

    @Test
    fun `recoveryIds matches TypeScript`() {
        for (e in cases("recoveryIds")) {
            val c = e.asJsonObject
            val ids = SocialRecovery.recoveryIds(str(c, "publicKey"))
            assertEquals(str(c, "recordId"), ids.recordId, str(c, "publicKey"))
            assertEquals(str(c, "newIdentity"), ids.newIdentity, str(c, "publicKey"))
        }
    }

    // -- G2 ---------------------------------------------------------------

    private val hold = vectors.getAsJsonObject("withdrawalHold")
    private val now: Long = WithdrawalHolds.parseIso(hold.get("now").asString)!!

    @Test
    fun `hold constants and keys match TypeScript`() {
        val constants = hold.getAsJsonObject("constants")
        assertEquals(constants.get("holdMs").asLong, WithdrawalHolds.HOLD_MS)
        assertEquals(constants.get("disableDelayMs").asLong, WithdrawalHolds.DISABLE_DELAY_MS)
        assertEquals(constants.get("maxAttempts").asInt, WithdrawalHolds.MAX_ATTEMPTS)
        assertEquals(str(constants, "codePattern"), WithdrawalHolds.CODE_PATTERN.pattern)
        assertEquals(20, WithdrawalHolds.LEARN_BATCH)

        for (e in hold.getAsJsonArray("withdrawalHoldKey")) {
            val c = e.asJsonObject
            assertEquals(str(c, "expected"), WithdrawalHolds.withdrawalHoldKey(str(c, "network"), str(c, "address")))
        }
        for (e in hold.getAsJsonArray("ledgerHoldKey")) {
            val c = e.asJsonObject
            assertEquals(str(c, "expected"), WithdrawalHolds.ledgerHoldKey(str(c, "identity")))
        }
        for (e in hold.getAsJsonArray("holdKeyNetwork")) {
            val c = e.asJsonObject
            assertEquals(str(c, "expected"), WithdrawalHolds.holdKeyNetwork(str(c, "network")))
        }
        for (e in hold.getAsJsonArray("code")) {
            val c = e.asJsonObject
            assertEquals(str(c, "normalised"), WithdrawalHolds.normaliseCode(str(c, "code")))
            assertEquals(c.get("plausible").asBoolean, WithdrawalHolds.isPlausibleCode(str(c, "code")), str(c, "code"))
        }
        for (e in hold.getAsJsonArray("holdKindOfDoc")) {
            val c = e.asJsonObject
            assertEquals(str(c, "expected"), WithdrawalHolds.holdKindOfDoc(c.get("doc")), c.get("doc").toString())
        }
    }

    @Test
    fun `parseTransferHold matches TypeScript`() {
        for (e in hold.getAsJsonArray("parseTransferHold")) {
            val c = e.asJsonObject
            val fallback = c.getAsJsonObject("fallback")
            val got = WithdrawalHolds.parseTransferHold(
                c.get("raw"), fallback.get("id")?.asString, fallback.get("kind")?.asString, now,
            )
            assertEquals(c.get("expected"), holdJson(got), str(c, "name"))
        }
    }

    @Test
    fun `holdFromResponses matches TypeScript`() {
        for (e in hold.getAsJsonArray("holdFromResponses")) {
            val c = e.asJsonObject
            val got = WithdrawalHolds.holdFromResponses(c.get("responses"), str(c, "kind"), now)
            assertEquals(c.get("expected"), holdJson(got), str(c, "name"))
        }
    }

    @Test
    fun `readWithdrawalHoldSetting matches TypeScript`() {
        for (e in hold.getAsJsonArray("readWithdrawalHoldSetting")) {
            val c = e.asJsonObject
            val got = WithdrawalHolds.readWithdrawalHoldSetting(c.get("stream"), now)
            val x = c.getAsJsonObject("expected")
            assertEquals(x.get("enabled").asBoolean, got.enabled, str(c, "name"))
            assertEquals(x.get("disableAt").takeIf { !it.isJsonNull }?.asString, got.disableAt, str(c, "name"))
            assertEquals(x.get("configured").asBoolean, got.configured, str(c, "name"))
            assertEquals(x.getAsJsonArray("known").map { it.asString }, got.known, str(c, "name"))
        }
    }
}
