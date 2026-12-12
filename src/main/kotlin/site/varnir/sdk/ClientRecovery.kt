package site.varnir.sdk

import com.google.gson.JsonArray as GsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonPrimitive
import io.activeledger.sdk.json.CanonicalJson
import io.activeledger.sdk.json.JsonArray
import io.activeledger.sdk.json.JsonObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Social recovery with guardian identities (Varnir.Recovery, scheme `identity-v1`). Port of
// the TypeScript SDK's src/recovery.ts and the VarnirClient recovery methods; shared vectors
// recovery-guardian.json (the Python SDK's tests/vectors, format README-recovery.md). The contract,
// Varnir.Recovery, is the source of truth. Every request goes straight to the ledger nodes
// and every read comes from them (never a gateway); every body is byte-identical to the TypeScript client's.

/** One refusal kind: the contract texts that identify it and the reason to show a person. */
data class RecoveryRefusalKind(val kind: String, val match: List<String>, val reason: String)

/** What [SocialRecovery.recoveryRefusal] finds: the kind, the plain reason and the message it matched. */
data class RecoveryRefusal(val kind: String, val reason: String, val message: String)

/** A transaction's `$i` and, when the entry has one, `$o`. */
data class RecoveryIo(val i: JsonObject, val o: JsonObject?)

/** An approval: its `$i`/`$o`, and [body], the hash the contract stores for it. */
data class RecoveryApproval(val i: JsonObject, val o: JsonObject, val body: String)

/** How a bond is split when the recovery completes: [refund] to the recovered account, [burnt] destroyed. */
data class RecoveryBondSplit(val refund: Long, val burnt: Long)

/**
 * The `recovery` block on an identity's state, as stored ([raw]). [SocialRecovery.effectiveConfig] applies a due
 * staged change; [SocialRecovery.isProtected] says whether enough guardians acknowledged.
 */
class RecoveryConfig(val raw: GsonObject) {
    /** `identity-v1` for a configuration of the current contract; null for an old emailed-code one or a disabled one. */
    val scheme: String? get() = SocialRecovery.str(raw, "scheme")
    /** Guardian identity ids. */
    val guardians: List<String> get() = SocialRecovery.strings(raw.get("guardians"))
    val threshold: Int? get() = SocialRecovery.int(raw.get("threshold"))?.toInt()
    val version: Int get() = SocialRecovery.int(raw.get("version"))?.toInt() ?: 0
    /** The umid of the setup or update that made this version: an acknowledgement names it. */
    val setupUmid: String? get() = SocialRecovery.str(raw, "setupUmid")
    /** A change staged by [updateRecovery] or [disableRecovery], applied once its `effectiveAt` passes. */
    val pending: GsonObject? get() = raw.get("pending")?.takeIf { it.isJsonObject }?.asJsonObject
    /** The open recovery record's id. */
    val active: String? get() = SocialRecovery.str(raw, "active")
    /** True while a recovery has met its threshold and is in its 48-hour wait. */
    val frozen: Boolean get() = raw.get("frozen")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
    val lastClosedAt: String? get() = SocialRecovery.str(raw, "lastClosedAt")
    /** Whether this is a guardian configuration the current contract accepts. */
    val isConfigured: Boolean get() = SocialRecovery.isConfigured(raw)
    override fun equals(other: Any?): Boolean = other is RecoveryConfig && other.raw == raw
    override fun hashCode(): Int = raw.hashCode()
    override fun toString(): String = "RecoveryConfig($raw)"
}

/** A recovery record: the stream [SocialRecovery.startRecovery] creates, owned by the new key. [raw] is its state without `_id`/`_rev`. */
class RecoveryRecord(val id: String, val raw: GsonObject) {
    /** The identity being recovered. */
    val target: String get() = SocialRecovery.str(raw, "target")!!
    /** `awaiting-approvals`, `waiting`, `completed`, `cancelled` or `expired`. */
    val status: String? get() = SocialRecovery.str(raw, "status")
    /** The new key's public key, as stored (`newKey.public`). */
    val newPublicKey: String? get() = raw.get("newKey")?.takeIf { it.isJsonObject }?.let { SocialRecovery.str(it.asJsonObject, "public") }
    val newIdentity: String? get() = SocialRecovery.str(raw, "newIdentity")
    val guardians: List<String> get() = SocialRecovery.strings(raw.get("guardians"))
    val carryKeys: List<String> get() = SocialRecovery.strings(raw.get("carryKeys"))
    val threshold: Int? get() = SocialRecovery.int(raw.get("threshold"))?.toInt()
    val startedAt: String? get() = SocialRecovery.str(raw, "startedAt")
    val expiresAt: String? get() = SocialRecovery.str(raw, "expiresAt")
    val thresholdMetAt: String? get() = SocialRecovery.str(raw, "thresholdMetAt")
    /** When the 48-hour wait ends and [finalizeRecovery] may run. */
    val finalAt: String? get() = SocialRecovery.str(raw, "finalAt")
    /** Guardian id to its approval (`at`, `umid`, `key`, `body`, `expiresAt`). */
    val approvals: GsonObject get() = raw.get("approvals")?.takeIf { it.isJsonObject }?.asJsonObject ?: GsonObject()
    override fun equals(other: Any?): Boolean = other is RecoveryRecord && other.id == id && other.raw == raw
    override fun hashCode(): Int = id.hashCode() * 31 + raw.hashCode()
    override fun toString(): String = "RecoveryRecord($id, $raw)"
}

/** What [SocialRecovery.startRecovery] returns. */
data class StartedRecovery(
    /** A client whose identity IS the record: the one [finalizeRecovery] and [expireRecovery] are called from. */
    val client: VarnirClient,
    val recordId: String,
    val newIdentity: String,
    val umid: String,
)

/** The record id and new identity id a given public key would get. */
data class RecoveryIds(val recordId: String, val newIdentity: String)

/** The clock recovery statements and `$expire` are stamped from (tests pin it). */
internal object RecoveryClock {
    @Volatile
    var now: () -> Long = { System.currentTimeMillis() }
}

/** Pure and static parts of social recovery (recovery.ts). */
object SocialRecovery {
    /** The only configuration scheme the contract accepts: guardians are Varnir identity ids. */
    const val SCHEME = "identity-v1"
    const val DOMAIN_APPROVE = "varnir.recovery.approve.v1"
    const val DOMAIN_WITHDRAW = "varnir.recovery.withdraw.v1"
    const val DOMAIN_ACKNOWLEDGE = "varnir.recovery.acknowledge.v1"
    const val DOMAIN_BOND = "varnir.recovery.bond.v1"
    const val MIN_GUARDIANS = 3
    const val MAX_GUARDIANS = 10
    const val MIN_THRESHOLD = 2
    /** A signed approve or withdraw statement's `expiresAt` must be at most this far ahead of the ledger's clock. */
    const val STATEMENT_WINDOW_MS: Long = 60 * 60 * 1000
    /** What this client signs: 50 minutes, inside the window so node clock skew does not refuse it. */
    const val STATEMENT_TTL_MS: Long = 50 * 60 * 1000
    /** A bond hold lasts this long; `start` must take it before then. */
    const val BOND_HOLD_MS: Long = 60 * 60 * 1000
    /** From the threshold being met to `finalAt`: the owner's window to cancel. */
    const val WAIT_MS: Long = 48 * 60 * 60 * 1000
    /** On a completed recovery this share of the bond is added to the recovered account; the rest is burnt. */
    const val BOND_REFUND_PERCENT = 90
    /** The bounds the contract puts on the bond amount (credits). The amount in force is contract data. */
    const val BOND_MIN_CREDITS: Long = 10_000
    const val BOND_MAX_CREDITS: Long = 100_000

    private const val RECOVERY_RECORD_STREAM_NAME = "recovery"
    private val ID = Regex("^[0-9a-f]{64}$")
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    /** sha256 hex of a UTF-8 string, as the contract's `this.sha256`. */
    @JvmStatic
    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun iso(ms: Long): String = ISO.format(Instant.ofEpochMilli(ms))

    private fun strArray(values: List<String>): JsonArray = JsonArray().also { a -> values.forEach { a.add(it) } }

    /** What a guardian signs for the carried keys: sha256 of the JSON of the list, sorted (UTF-16 order, as JS). */
    @JvmStatic
    fun carryKeysHash(carryKeys: List<String>): String = sha256(CanonicalJson.stringify(strArray(carryKeys.sorted())))

    private fun refuse(message: String) = VarnirException(VarnirErrorCode.VALIDATION, message)

    private fun requireId(value: String, what: String): String {
        if (!ID.matches(value)) throw refuse("$what must be a Varnir identity or stream id (64 lower-case hex).")
        return value
    }

    private fun guardianSet(method: String, owner: String, guardians: List<String>, threshold: Int) {
        if (guardians.size < MIN_GUARDIANS || guardians.size > MAX_GUARDIANS) {
            throw refuse("$method needs $MIN_GUARDIANS to $MAX_GUARDIANS guardians.")
        }
        guardians.forEachIndexed { i, g ->
            requireId(g, "$method: each guardian")
            if (guardians.indexOf(g) != i) throw refuse("$method: guardian $g is listed twice.")
            if (g == owner) throw refuse("$method: an identity cannot be its own guardian.")
        }
        if (threshold < MIN_THRESHOLD || threshold > guardians.size - 1) {
            throw refuse("$method: the threshold must be a whole number from $MIN_THRESHOLD to ${guardians.size - 1} (the guardian count minus 1).")
        }
    }

    private fun requirePayerAndTarget(method: String, payer: String, target: String) {
        requireId(target, "$method: the identity being recovered")
        requireId(payer, "$method: the payer")
        if (payer == target) throw refuse("$method: the payer must be a different identity from the one being recovered.")
    }

    private fun stream(id: String) = JsonObject().put("\$stream", id)

    // ── inputs, one per entry ─────────────────────────────────────────────

    /** `setup`, signed by the owner's single stake-100 key. */
    @JvmStatic
    fun setupInput(owner: String, guardians: List<String>, threshold: Int): JsonObject {
        guardianSet("setupRecovery", owner, guardians, threshold)
        return JsonObject().put("owner", stream(owner).put("scheme", SCHEME).put("guardians", strArray(guardians)).put("threshold", threshold))
    }

    /** `update`, signed by the owner: a new guardian set, applied after 48 hours. */
    @JvmStatic
    fun updateInput(owner: String, guardians: List<String>, threshold: Int): JsonObject {
        guardianSet("updateRecovery", owner, guardians, threshold)
        return JsonObject().put("owner", stream(owner).put("scheme", SCHEME).put("guardians", strArray(guardians)).put("threshold", threshold))
    }

    /** `update` with `revert: true`: drops a staged change. */
    @JvmStatic
    fun updateRevertInput(owner: String): JsonObject = JsonObject().put("owner", stream(owner).put("revert", true))

    /** `disable`, signed by the owner: turns recovery off after 48 hours. */
    @JvmStatic
    fun disableInput(owner: String): JsonObject = JsonObject().put("owner", stream(owner))

    /** `acknowledge`, signed by the guardian: bound to the owner's config version and the umid that made it. */
    @JvmStatic
    fun acknowledgeInput(guardian: String, owner: String, configVersion: Int, setupUmid: String): RecoveryIo = RecoveryIo(
        JsonObject().put(
            "guardian",
            stream(guardian).put("domain", DOMAIN_ACKNOWLEDGE).put("owner", owner).put("configVersion", configVersion).put("setupUmid", setupUmid),
        ),
        JsonObject().put("owner", stream(owner)),
    )

    /**
     * `bond`, signed by the payer: holds [credits] for a recovery of [target] by the key [newPublicKey] (on-wire form;
     * the hold is bound to its sha256). `notAfter` is 55 minutes from [now].
     */
    @JvmStatic
    fun bondInput(payer: String, newPublicKey: String, target: String, credits: Long, now: Long): JsonObject {
        requirePayerAndTarget("bondRecovery", payer, target)
        if (credits < BOND_MIN_CREDITS || credits > BOND_MAX_CREDITS) {
            throw refuse("bondRecovery: the bond must be a whole number of credits from $BOND_MIN_CREDITS to $BOND_MAX_CREDITS; got $credits.")
        }
        if (newPublicKey.isEmpty()) throw refuse("bondRecovery: give the recovery's new public key.")
        return JsonObject().put(
            "payer",
            stream(payer).put("domain", DOMAIN_BOND).put("keyHash", sha256(newPublicKey)).put("target", target)
                .put("credits", credits).put("notAfter", now + BOND_HOLD_MS - 5 * 60 * 1000),
        )
    }

    /** `releaseBond`, signed by the payer: gives an untaken bond hold back. */
    @JvmStatic
    fun releaseBondInput(payer: String): JsonObject = JsonObject().put("payer", stream(payer))

    /** `start`, self-signed by the new key (`$selfsign`, signature under `otk`), naming the payer whose hold it takes. */
    @JvmStatic
    @JvmOverloads
    fun startInput(newPublicKey: String, type: String, target: String, payer: String, carryKeys: List<String> = emptyList()): RecoveryIo {
        requirePayerAndTarget("startRecovery", payer, target)
        return RecoveryIo(
            JsonObject().put("otk", JsonObject().put("publicKey", newPublicKey).put("type", type).put("target", target).put("carryKeys", strArray(carryKeys))),
            JsonObject().put("target", stream(target)).put("payer", stream(payer)),
        )
    }

    /**
     * `approve`, signed by the guardian. [newPublicKey] is the record's `newKey.public`, [epoch] the guardian's withdraw
     * count on the record ([epochOf]); the statement expires [STATEMENT_TTL_MS] after [now].
     */
    @JvmStatic
    fun approveInput(guardian: String, record: String, newPublicKey: String, target: String, carryKeys: List<String>, epoch: Int, now: Long): RecoveryApproval {
        val newKey = sha256(newPublicKey)
        val carry = carryKeysHash(carryKeys)
        val expiresAt = iso(now + STATEMENT_TTL_MS)
        val statement = stream(guardian).put("domain", DOMAIN_APPROVE).put("record", record).put("newKey", newKey)
            .put("target", target).put("carryKeys", carry).put("epoch", epoch).put("expiresAt", expiresAt)
        val body = sha256(
            CanonicalJson.stringify(JsonArray().add(guardian).add(DOMAIN_APPROVE).add(record).add(newKey).add(target).add(carry).add(epoch).add(expiresAt)),
        )
        return RecoveryApproval(JsonObject().put("guardian", statement), JsonObject().put("record", stream(record)).put("target", stream(target)), body)
    }

    /** `cancel` (the owner's veto), signed by the target's single stake-100 key. */
    @JvmStatic
    fun cancelInput(owner: String, record: String): RecoveryIo = RecoveryIo(JsonObject().put("owner", stream(owner)), JsonObject().put("record", stream(record)))

    /** `finalize`, signed by the new key on the record stream, once `finalAt` has passed. */
    @JvmStatic
    fun finalizeInput(record: String, target: String): RecoveryIo = RecoveryIo(JsonObject().put("record", stream(record)), JsonObject().put("target", stream(target)))

    /** `expire`, signed by the new key on the record stream, once a record awaiting approvals is past `expiresAt`. */
    @JvmStatic
    fun expireInput(record: String, target: String): RecoveryIo = finalizeInput(record, target)

    /** One unsigned Varnir.Recovery transaction body, fields in the order the drill sends them. [contract] is `<id>@<version>`. */
    @JvmStatic
    fun txBody(contract: String, namespace: String, entry: String, i: JsonObject, o: JsonObject?, expire: Long): JsonObject {
        val tx = JsonObject().put("\$namespace", namespace).put("\$contract", contract).put("\$entry", entry).put("\$expire", expire).put("\$i", i)
        if (o != null) tx.put("\$o", o)
        return tx
    }

    // ── what the ledger stores ─────────────────────────────────────────────

    internal fun str(o: GsonObject, name: String): String? =
        o.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    internal fun strings(el: JsonElement?): List<String> =
        if (el != null && el.isJsonArray) el.asJsonArray.mapNotNull { if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else null } else emptyList()

    /** JavaScript's `Number.isInteger`: the whole value, or null. */
    internal fun int(el: JsonElement?): Long? {
        if (el == null || !el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) return null
        val d = el.asBigDecimal
        return if (d.stripTrailingZeros().scale() <= 0) d.toLong() else null
    }

    /** JavaScript truthiness of a JSON value: an object or array is always true. */
    private fun truthy(el: JsonElement?): Boolean = when {
        el == null || el.isJsonNull -> false
        el.isJsonObject || el.isJsonArray -> true
        el.asJsonPrimitive.isBoolean -> el.asBoolean
        el.asJsonPrimitive.isNumber -> el.asBigDecimal.compareTo(BigDecimal.ZERO) != 0
        else -> el.asString.isNotEmpty()
    }

    /** Whether [config] (an identity's `recovery` block) is a guardian configuration the current contract accepts. */
    @JvmStatic
    fun isConfigured(config: GsonObject?): Boolean =
        config != null && str(config, "scheme") == SCHEME && config.get("guardians")?.isJsonArray == true

    /**
     * The configuration in force at [now], as the contract's `effective()` reads it: a staged change whose
     * `effectiveAt` has passed is applied (unless a recovery is active), starting a new version with no
     * acknowledgements. An acknowledgement must name this version and its `setupUmid`.
     */
    @JvmStatic
    fun effectiveConfig(config: GsonObject?, now: Long): GsonObject? {
        if (config == null) return null
        val pendingEl = config.get("pending")
        if (!isConfigured(config) || !truthy(pendingEl) || truthy(config.get("active"))) return config
        val pending = if (pendingEl.isJsonObject) pendingEl.asJsonObject else GsonObject()
        val effectiveAt = str(pending, "effectiveAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        if (effectiveAt != null && now < effectiveAt) return config
        val base = GsonObject()
        val version = config.get("version")
        base.add("version", JsonPrimitive((int(version) ?: 0L) + 1))
        if (truthy(config.get("lastClosedAt"))) base.add("lastClosedAt", config.get("lastClosedAt"))
        val disable = pending.get("disable")
        if (disable != null && disable.isJsonPrimitive && disable.asJsonPrimitive.isBoolean && disable.asBoolean) return base
        val guardians = pending.get("guardians")
        val threshold = pending.get("threshold")
        if (guardians == null || !guardians.isJsonArray || int(threshold) == null) {
            return config.deepCopy().also { it.remove("pending") }
        }
        base.addProperty("scheme", SCHEME)
        base.add("guardians", guardians.deepCopy())
        base.add("threshold", threshold)
        base.addProperty("guardianCount", guardians.asJsonArray.size())
        if (pending.has("umid")) base.add("setupUmid", pending.get("umid"))
        base.add("acks", GsonObject())
        return base
    }

    /** Guardians that acknowledged the configuration's current version (a wallet shows "protected" only at threshold). */
    @JvmStatic
    fun acknowledgedGuardians(config: GsonObject?): List<String> {
        if (config == null || !isConfigured(config)) return emptyList()
        val acks = config.get("acks")?.takeIf { it.isJsonObject }?.asJsonObject ?: GsonObject()
        val version = config.get("version")
        return strings(config.get("guardians")).filter { g ->
            val a = acks.get(g)
            a != null && version != null && a.isJsonPrimitive && a.asJsonPrimitive.isNumber && version.isJsonPrimitive &&
                version.asJsonPrimitive.isNumber && a.asBigDecimal.compareTo(version.asBigDecimal) == 0
        }
    }

    /** Whether at least `threshold` guardians acknowledged the current version. */
    @JvmStatic
    fun isProtected(config: GsonObject?): Boolean {
        if (config == null || !isConfigured(config)) return false
        val t = config.get("threshold")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } ?: return false
        return BigDecimal(acknowledgedGuardians(config).size) >= t.asBigDecimal
    }

    /** The epoch a guardian's next approval must name: its withdraw count on the record, absent or malformed = 0. */
    @JvmStatic
    fun epochOf(record: GsonObject?, guardian: String): Int {
        val n = int(record?.get("withdrawals")?.takeIf { it.isJsonObject }?.asJsonObject?.get(guardian))
        return if (n != null && n > 0) n.toInt() else 0
    }

    /** How a bond of [credits] is split when the recovery completes. */
    @JvmStatic
    fun bondSplit(credits: Long): RecoveryBondSplit {
        val refund = credits * BOND_REFUND_PERCENT / 100
        return RecoveryBondSplit(refund, credits - refund)
    }

    // ── the contract's refusals, in plain words ────────────────────────────

    /** In recovery.ts RECOVERY_REFUSALS order; the first matching kind wins. Pinned by the vectors' `refusalTable`. */
    @JvmField
    val REFUSALS: List<RecoveryRefusalKind> = listOf(
        RecoveryRefusalKind("alreadySetUp", listOf("Recovery setup - already set up"), "Recovery is already set up on this identity. Change the guardians with an update instead."),
        RecoveryRefusalKind("notSetUp", listOf("recovery is not set up"), "Recovery is not set up on this identity."),
        RecoveryRefusalKind("emailedCodeConfig", listOf("emailed-code guardians are no longer supported"), "This identity still has the old email guardians, which no longer work. The owner must set up guardian identities."),
        RecoveryRefusalKind("emailRefused", listOf("email fields are refused"), "Guardians are Varnir identities. An email address is never accepted."),
        RecoveryRefusalKind("invalidGuardianSet", listOf("Recovery setup - between", "Recovery setup - each guardian", "Recovery setup - duplicate guardian", "Recovery setup - the owner cannot guard itself", "Recovery setup - threshold must be", "Recovery setup - scheme must be", "Recovery setup - unknown field"), "Choose 3 to 10 different guardian identities, not your own, and a threshold from 2 to the number of guardians minus 1."),
        RecoveryRefusalKind("guardianNotEligible", listOf("Recovery - guardian "), "One of the guardians cannot act as a guardian (not an ordinary identity with one owner key, recovered, frozen or a Varnir service). Choose another."),
        RecoveryRefusalKind("guardianKey", listOf("a guardian signs with its single stake-100 owner key alone"), "A guardian must sign with its own owner key. Agent, scoped and co-sign keys can't."),
        RecoveryRefusalKind("ownerKey", listOf("Recovery cancel - requires the identity's single live stake-100 owner key", "Recovery - requires the identity's stake-100 owner key"), "Only the identity's owner key can do this."),
        RecoveryRefusalKind("recoveryActive", listOf("a recovery is already active on this identity", "refused while a recovery is active"), "A recovery is already in progress on this identity."),
        RecoveryRefusalKind("cooldown", listOf("cooldown: wait 24h"), "A recovery closed less than 24 hours ago. Try again after the 24-hour cooldown."),
        RecoveryRefusalKind("frozen", listOf("Identity frozen - a social recovery is in its 48h waiting period"), "This identity is frozen while a recovery is in its 48-hour wait."),
        RecoveryRefusalKind("configChanged", listOf("Recovery acknowledge - the configuration is now version", "Recovery acknowledge - setupUmid does not name"), "The owner's guardian list has changed. Read it again and acknowledge the current version."),
        RecoveryRefusalKind("alreadyAcknowledged", listOf("already acknowledged at this version"), "You have already acknowledged this guardian list."),
        RecoveryRefusalKind("notGuardian", listOf("Recovery approve - not a guardian of this recovery", "Recovery acknowledge - not a guardian of this identity"), "This identity is not one of the guardians."),
        RecoveryRefusalKind("noBondConfigured", listOf("Recovery bond - no bond amount is configured", "Recovery start - recovery is not configured (no bond amount)"), "Recovery is not open on this network yet: no bond amount is set."),
        RecoveryRefusalKind("bondAmountChanged", listOf("Recovery bond - the bond in force is", "Recovery start - the payer's bond is not the"), "The bond amount has changed. Read it again; release the old hold if there is one, then bond again."),
        RecoveryRefusalKind("bondRequestExpired", listOf("Recovery bond - the signed request has expired", "Recovery bond - notAfter is too far ahead"), "The bond request expired before it reached the ledger. Sign it again."),
        RecoveryRefusalKind("bondHoldOpen", listOf("a bond hold is already open"), "The payer already holds a bond. Release it before holding another."),
        RecoveryRefusalKind("bondKeyUsed", listOf("a recovery already took a bond for that key"), "A recovery already used a bond for this key. Make a fresh key."),
        RecoveryRefusalKind("noBondHold", listOf("the payer holds no recovery bond", "Recovery releaseBond - no bond hold is open"), "The payer holds no bond. The payer must hold the bond before the recovery starts."),
        RecoveryRefusalKind("bondMismatch", listOf("the payer's bond is bound to another key", "the payer's bond is bound to another target"), "The payer's bond is for another key or another identity. Release it and bond again."),
        RecoveryRefusalKind("bondHoldExpired", listOf("the payer's bond hold has expired"), "The payer's bond hold has expired (it lasts one hour). Release it and bond again."),
        RecoveryRefusalKind("payerIsTarget", listOf("the payer cannot be the identity being recovered"), "The payer must be a different identity from the one being recovered."),
        RecoveryRefusalKind("memberPayer", listOf("the payer belongs to a tenancy; only a hub identity can pay a recovery bond"), "The payer belongs to a tenancy. Only a Varnir identity outside a tenancy can pay a recovery bond."),
        RecoveryRefusalKind("notEnoughCredits", listOf("Credits - not enough credits"), "The payer does not have enough credits for the bond."),
        RecoveryRefusalKind("keyHasIdentity", listOf("that key already has an identity"), "This key already has an identity. Make a fresh key for the recovery and never onboard it."),
        RecoveryRefusalKind("carryKeys", listOf("Recovery start - carryKeys"), "The keys to carry over are not valid: name only the identity's own non-owner keys, including every co-sign key and the treasury key."),
        RecoveryRefusalKind("statementExpired", listOf("the signed statement has expired", "expiresAt is more than 1 hour ahead", "expiresAt must be an ISO time"), "The signed statement expired before it reached the ledger. Sign it again."),
        RecoveryRefusalKind("alreadyApproved", listOf("Recovery approve - this guardian already approved"), "This guardian has already approved this recovery."),
        RecoveryRefusalKind("sameSigningKey", listOf("that signing key already approved for another guardian"), "The same key already approved as another guardian. Each guardian must use its own key."),
        RecoveryRefusalKind("oldEpoch", listOf("Recovery approve - the statement names epoch"), "This approval was signed before the guardian withdrew. Sign a new approval."),
        RecoveryRefusalKind("statementMismatch", listOf("the statement names another record", "the statement or \$o.target names another target", "the statement names another new key", "the statement names other carried keys", "the statement names another approval", "\$o.owner is not the identity named in the statement"), "The signed statement does not match the recovery on the ledger. Read the recovery again and sign afresh."),
        RecoveryRefusalKind("notAwaiting", listOf("the threshold is met; only the owner's cancel can stop this recovery now"), "Enough guardians have approved. Only the owner can stop this recovery now."),
        RecoveryRefusalKind("noApproval", listOf("this guardian has no approval to withdraw"), "This guardian has no approval to withdraw."),
        RecoveryRefusalKind("sessionExpired", listOf("session expired; submit an expire transaction"), "This recovery has passed its 7 days and can only be closed as expired."),
        RecoveryRefusalKind("notExpired", listOf("Recovery expire - not expired"), "This recovery has not expired yet."),
        RecoveryRefusalKind("notWaiting", listOf("Recovery finalize - record is not waiting"), "This recovery is not in its waiting period, so it cannot be completed."),
        RecoveryRefusalKind("finalAtNotReached", listOf("Recovery finalize - finalAt has not been reached"), "The 48-hour wait has not ended yet."),
        RecoveryRefusalKind("recordNotOpen", listOf("record is not open", "is not a guardian-key recovery record", "Recovery - not this identity's active recovery"), "This recovery is closed or is not the active recovery of that identity."),
        RecoveryRefusalKind("removedEntry", listOf("was removed with the emailed codes"), "Emailed recovery codes are gone. Guardians approve with their own Varnir keys."),
    )

    /** The plain reason for a Varnir.Recovery refusal, or null when [message] is not one. */
    @JvmStatic
    fun recoveryRefusal(message: String?): RecoveryRefusal? {
        if (message.isNullOrEmpty()) return null
        val r = REFUSALS.firstOrNull { k -> k.match.any { message.contains(it) } } ?: return null
        return RecoveryRefusal(r.kind, r.reason, message)
    }

    /** [recoveryRefusal] of the error the client threw (a [LedgerRejection] or any [VarnirException]). */
    @JvmStatic
    fun recoveryRefusal(error: Throwable?): RecoveryRefusal? = recoveryRefusal(error?.message)

    // ── ids and the start ──────────────────────────────────────────────────

    /**
     * The recovery record id and the new identity id a given public key would get, computed locally - no
     * transaction, no network call. Mirrors `runStart`'s `newActivityStream("recovery", publicKey)` and
     * `sha256(publicKey + "identity")` exactly.
     */
    @JvmStatic
    fun recoveryIds(publicKeyHex: String): RecoveryIds {
        val publicKey = Keys.onWirePublicKey(publicKeyHex)
        return RecoveryIds(recordId = sha256(publicKey + RECOVERY_RECORD_STREAM_NAME), newIdentity = sha256(publicKey + "identity"))
    }

    /**
     * Starts a recovery of [target] with a brand-new key ([privateKey]), self-signed (`$selfsign`), taking the bond the
     * [payer] identity holds for this key ([bondRecovery], first). Never onboard the recovery key: the contract refuses
     * a key that already has an identity. Returns a client whose identity IS the record, the one [finalizeRecovery] and
     * [expireRecovery] are called from.
     *
     * [carryKeys] names non-owner keys of [target] (their `hash`, from [VarnirClient.listLedgerKeys]) to keep on the
     * recovered identity; every co-sign (stake-80) key and the treasury key must be included.
     */
    @JvmStatic
    @JvmOverloads
    fun startRecovery(
        privateKey: String,
        target: String,
        payer: String,
        carryKeys: List<String> = emptyList(),
        network: String = VarnirNetworks.TESTNET,
        config: NetworkConfig? = null,
        transport: Transport = Transport(),
    ): StartedRecovery {
        val resolved = config ?: VarnirNetworks.get(network)
        val keyType = Keys.keyTypeOf(privateKey)
        val publicKey = Keys.onWirePublicKey(
            if (keyType == Keys.SECP256K1) Signing.publicKeyForPrivateKey(privateKey)
            else Keys.publicKeyOfPostQuantumPrivateKey(privateKey),
        )
        val ids = recoveryIds(publicKey)
        val contractId = resolved.contracts["recovery"] ?: throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "startRecovery needs the Varnir.Recovery contract id, which this network's config does not carry. " +
                "Pass it in the network config's contracts when constructing the client.",
        )
        val s = startInput(publicKey, keyType, target, payer, carryKeys)
        val tx = txBody(contractRef(contractId), resolved.namespace, "start", s.i, s.o, RecoveryClock.now() + Transactions.LEDGER_TX_TTL_MS)
        // Nothing on the ledger vouches for this key yet, so the transaction carries the public key inline and signs
        // for itself, as onboard does. Field order as the reference: $selfsign, $tx, $sigs.
        val signature = Signing.signPayload(Transactions.canonical(tx), privateKey)
        val envelope = JsonObject().put("\$selfsign", true).put("\$tx", tx).put("\$sigs", JsonObject().put("otk", signature))
        val response = transport.sendToAnyNode(resolved.ledgerNodes, Transactions.canonical(envelope))
        val umid = Json.str(response, "\$umid") ?: throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "The ledger accepted the recovery start but returned no transaction id to track it by.",
        )
        val client = VarnirClient(identity = ids.recordId, network = network, config = resolved, privateKey = privateKey, transport = transport)
        return StartedRecovery(client, ids.recordId, ids.newIdentity, umid)
    }
}

// ── the client ───────────────────────────────────────────────────────────────

private fun VarnirClient.requireRecoveryContract(action: String): String =
    config.contracts["recovery"] ?: throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "$action needs the Varnir.Recovery contract id, which this network's config does not carry. " +
            "Pass it in the network config's contracts when constructing the client.",
    )

/**
 * Signs a Varnir.Recovery transaction with this client's key, keyed by this identity, and sends it to the ledger nodes
 * as `{$tx, $sigs}` (the reference's order). `$expire` sits in the drill's field order ([SocialRecovery.txBody]).
 */
private fun VarnirClient.sendRecoveryTx(action: String, entry: String, i: JsonObject, o: JsonObject? = null): String {
    val contract = contractRef(requireRecoveryContract(action))
    val key = requireKey(action)
    val tx = SocialRecovery.txBody(contract, config.namespace, entry, i, o, RecoveryClock.now() + Transactions.LEDGER_TX_TTL_MS)
    val signature = Signing.signPayload(Transactions.canonical(tx), key)
    val body = Transactions.canonical(JsonObject().put("\$tx", tx).put("\$sigs", JsonObject().put(identity, signature)))
    val response = sendSigned(body)
    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "The ledger accepted the $action but returned no transaction id to track it by.",
    )
}

/**
 * Agreeing ledger nodes a recovery read needs: at least 2, with no testnet exception and never the gateway fallback.
 * Only [VarnirClient.allowSingleNodeRecoveryReads] (a private dev/test ledger) lowers it to `nodeReadQuorum`. One lying
 * node cannot set the epoch a guardian signs, the record fields, the config version, the acknowledgements, the active
 * recovery or the bond in force.
 */
private fun VarnirClient.recoveryQuorum(): Int = if (allowSingleNodeRecoveryReads) nodeReadQuorum else maxOf(nodeReadQuorum, 2)

/**
 * One stream's state from [recoveryQuorum] agreeing ledger nodes, or null when they agree it does not exist. Throws a
 * retryable NODE_UNREACHABLE when the nodes cannot be read or do not agree (nothing has been signed or sent), and
 * VALIDATION when fewer nodes are configured than the agreement needs.
 */
private fun VarnirClient.readRecoveryStream(action: String, id: String): GsonObject? {
    val need = recoveryQuorum()
    val have = config.ledgerNodes.size
    if (have < need) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "$action: give at least $need ledger nodes (recovery reads need $need agreeing nodes; " +
                "allowSingleNodeRecoveryReads = true is only for a private dev/test ledger). Got $have.",
        )
    }
    return when (val r = NodeRead.readStreams(transport, config.ledgerNodes, listOf(id), need).getValue(id)) {
        is NodeReadResult.Ok -> r.doc
        is NodeReadResult.Failed -> throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "$action could not read $id from $need agreeing ledger nodes, so nothing was sent: ${r.reason}",
        )
    }
}

/** A recovery record of the current contract, or null for anything else (a missing stream, an emailed-code record, no target). */
private fun asRecoveryRecord(id: String, doc: GsonObject?): RecoveryRecord? {
    if (doc == null || SocialRecovery.str(doc, "scheme") != SocialRecovery.SCHEME) return null
    if (SocialRecovery.str(doc, "target").isNullOrEmpty() || doc.get("guardians")?.isJsonArray != true) return null
    val state = doc.deepCopy().also { it.remove("_id"); it.remove("_rev") }
    return RecoveryRecord(id, state)
}

private fun VarnirClient.requireRecoveryRecord(action: String, recordId: String): RecoveryRecord =
    asRecoveryRecord(recordId, readRecoveryStream(action, recordId))
        ?: throw VarnirException(VarnirErrorCode.NOT_FOUND, "$action: $recordId is not a guardian-key recovery record on the ledger.")

private fun VarnirClient.requireOwnRecovery(action: String): RecoveryRecord =
    asRecoveryRecord(identity, readRecoveryStream(action, identity))
        ?: throw VarnirException(VarnirErrorCode.NOT_FOUND, "No recovery record found for $identity - was this client built from startRecovery?")

/**
 * Turns social recovery on for this identity, at once: 3 to 10 guardian identity ids and a threshold from 2 to the
 * guardian count minus 1. Signed with this identity's owner key. Refused by the contract when recovery is already set
 * up (use [updateRecovery]) or a recovery is active. Each guardian should then [acknowledgeGuardian]; a wallet shows
 * the identity as protected only once `threshold` of them have ([SocialRecovery.isProtected]). Returns the umid.
 */
fun VarnirClient.setupRecovery(guardians: List<String>, threshold: Int): String =
    sendRecoveryTx("setupRecovery", "setup", SocialRecovery.setupInput(identity, guardians, threshold))

/**
 * Stages a new guardian set, applied 48 hours later ([RecoveryConfig.pending]). The new version needs fresh
 * acknowledgements. Refused while a recovery is active. Returns the umid.
 */
fun VarnirClient.updateRecovery(guardians: List<String>, threshold: Int): String =
    sendRecoveryTx("updateRecovery", "update", SocialRecovery.updateInput(identity, guardians, threshold))

/** Drops a staged [updateRecovery] change (the reference's `updateRecovery({revert: true})`). Returns the umid. */
fun VarnirClient.revertRecoveryUpdate(): String =
    sendRecoveryTx("updateRecovery", "update", SocialRecovery.updateRevertInput(identity))

/** Stages turning recovery off, applied 48 hours later. Refused while a recovery is active. Returns the umid. */
fun VarnirClient.disableRecovery(): String = sendRecoveryTx("disableRecovery", "disable", SocialRecovery.disableInput(identity))

/**
 * The owner's veto: cancels this identity's active recovery at any point while it is open, during the 48-hour wait
 * too. The bond is burnt. Needs this identity's single live owner key. Returns the umid.
 */
fun VarnirClient.cancelRecovery(recordId: String): String {
    val c = SocialRecovery.cancelInput(identity, recordId)
    return sendRecoveryTx("cancelRecovery", "cancel", c.i, c.o)
}

/**
 * As a guardian of [owner]: "I agree to guard this identity at its current guardian list". Reads the owner's
 * configuration in force from the ledger nodes and signs its version and the umid of the setup or update that made it.
 * NOT_FOUND when [owner] has no guardian configuration, VALIDATION when this identity is not one of its guardians.
 * [expectedVersion] / [expectedSetupUmid] (both or neither): the version a person was shown; a list that changed since
 * is refused (VALIDATION) rather than acknowledged unseen.
 */
@JvmOverloads
fun VarnirClient.acknowledgeGuardian(owner: String, expectedVersion: Int? = null, expectedSetupUmid: String? = null): String {
    if ((expectedVersion == null) != (expectedSetupUmid == null)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "acknowledgeGuardian: give expectedVersion and expectedSetupUmid together, or neither.")
    }
    val doc = readRecoveryStream("acknowledgeGuardian", owner)
    val block = doc?.get("recovery")?.takeIf { it.isJsonObject }?.asJsonObject
    val config = SocialRecovery.effectiveConfig(block, RecoveryClock.now())
    val setupUmid = config?.let { SocialRecovery.str(it, "setupUmid") }
    if (config == null || !SocialRecovery.isConfigured(config) || setupUmid == null) {
        throw VarnirException(VarnirErrorCode.NOT_FOUND, "acknowledgeGuardian: $owner has no guardian configuration on the ledger.")
    }
    if (identity !in SocialRecovery.strings(config.get("guardians"))) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "acknowledgeGuardian: $identity is not a guardian of $owner.")
    }
    val version = SocialRecovery.int(config.get("version"))?.toInt() ?: 0
    if (expectedVersion != null && (expectedVersion != version || expectedSetupUmid != setupUmid)) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "acknowledgeGuardian: $owner's guardian list changed since it was shown (now version $version); nothing was sent. Review it again.",
        )
    }
    val a = SocialRecovery.acknowledgeInput(identity, owner, version, setupUmid)
    return sendRecoveryTx("acknowledgeGuardian", "acknowledge", a.i, a.o)
}

/**
 * The bond in force (credits) from Varnir.Recovery's contract data, read from every configured ledger node: the answer
 * MORE THAN HALF of them give (an amount, or "none set"). null means more than half agree no amount is set (recovery not
 * open on this network). When no answer has that majority it throws a retryable NODE_UNREACHABLE; one node's answer is
 * never enough on its own.
 */
fun VarnirClient.getRecoveryBond(): Long? {
    val dataId = "${requireRecoveryContract("getRecoveryBond")}:data"
    val body = GsonObject().apply { add("\$streams", GsonArray().also { it.add(dataId) }) }.toString()
    val nodes = config.ledgerNodes
    val replies: List<List<JsonElement>?> = if (nodes.isEmpty()) emptyList() else {
        val pool = Executors.newFixedThreadPool(nodes.size) { r -> Thread(r, "varnir-recovery-bond").apply { isDaemon = true } }
        try {
            val deadline = System.nanoTime() + NodeRead.DEFAULT_TIMEOUT_MS * 1_000_000L
            nodes.map { node -> pool.submit(Callable { askNodeForArray(node, body) }) }.map { f ->
                try {
                    f.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                } catch (_: Throwable) {
                    f.cancel(true)
                    null
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }
    val votes = LinkedHashMap<Long?, Int>()
    for (reply in replies) {
        if (reply == null) continue
        val doc = reply.firstOrNull { d ->
            d.isJsonObject && d.asJsonObject.get("_id")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == dataId } == true
        }?.asJsonObject
        val data = doc?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val answer = SocialRecovery.int(data?.get("bondCredits"))
        votes[answer] = (votes[answer] ?: 0) + 1
    }
    for ((answer, count) in votes) if (count * 2 > nodes.size) return answer
    throw VarnirException(
        VarnirErrorCode.NODE_UNREACHABLE,
        "getRecoveryBond: no answer from more than half of the ${nodes.size} ledger nodes (${votes.entries.joinToString(",", "[", "]") { "[${it.key},${it.value}]" }}).",
    )
}

/** One node asked: its reply array, or null for no answer (any failure, a non-2xx, junk, or too much). */
private fun VarnirClient.askNodeForArray(node: String, body: String): List<JsonElement>? = try {
    val (status, text) = transport.postStream(node, body, Duration.ofMillis(NodeRead.DEFAULT_TIMEOUT_MS))
    if (status !in 200..299) {
        null
    } else {
        val count = NodeRead.countValues(text)
        if (count == null || count > NodeRead.MAX_VALUES) null
        else NodeRead.parseStrict(text)?.takeIf { it.isJsonArray }?.asJsonArray?.toList()
    }
} catch (_: Throwable) {
    null
}

/**
 * As the PAYER (this identity, a hub identity holding the credits): holds the bond for a recovery of [target] by the
 * key [newPublicKey] (the hold is bound to its hash). [credits] defaults to the bond in force ([getRecoveryBond]). The
 * hold lasts one hour; [SocialRecovery.startRecovery] naming this payer takes it. The whole bond is lost if the owner
 * cancels or the recovery expires; 90% comes back to the recovered account if it completes. Returns the umid.
 */
@JvmOverloads
fun VarnirClient.bondRecovery(newPublicKey: String, target: String, credits: Long? = null): String {
    val amount = credits ?: getRecoveryBond()
        ?: throw VarnirException(VarnirErrorCode.NOT_FOUND, "bondRecovery: no recovery bond amount is set on this network, so nothing was sent.")
    val wire = Keys.onWirePublicKey(newPublicKey)
    return sendRecoveryTx("bondRecovery", "bond", SocialRecovery.bondInput(identity, wire, target, amount, RecoveryClock.now()))
}

/** As the payer: gives an untaken bond hold back to this identity's credits. Returns the umid. */
fun VarnirClient.releaseRecoveryBond(): String =
    sendRecoveryTx("releaseRecoveryBond", "releaseBond", SocialRecovery.releaseBondInput(identity))

/**
 * As a guardian (this identity): approves recovery [recordId]. Reads the record from the ledger nodes and signs a
 * statement naming the record, the hash of its new key, the target, the carried keys and this guardian's epoch (its
 * withdraw count on the record); the statement expires 50 minutes after signing. Only approve after checking the new
 * key's fingerprint with the person by phone or in person. Returns the umid.
 */
fun VarnirClient.approveRecovery(recordId: String): String {
    val record = requireRecoveryRecord("approveRecovery", recordId)
    if (identity !in record.guardians) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "approveRecovery: $identity is not a guardian of recovery $recordId.")
    }
    val a = SocialRecovery.approveInput(
        guardian = identity,
        record = recordId,
        newPublicKey = record.newPublicKey ?: "",
        target = record.target,
        carryKeys = record.carryKeys,
        epoch = SocialRecovery.epochOf(record.raw, identity),
        now = RecoveryClock.now(),
    )
    return sendRecoveryTx("approveRecovery", "approve", a.i, a.o)
}

/**
 * Completes the recovery once the 48-hour wait ([RecoveryRecord.finalAt]) has passed: the account moves to the new
 * identity derived from the new key, which also gets 90% of the bond, and the old identity is tombstoned. Called on the
 * client [SocialRecovery.startRecovery] returned. Work then continues from `newIdentity`. Returns the umid.
 */
fun VarnirClient.finalizeRecovery(): String {
    val record = requireOwnRecovery("finalizeRecovery")
    val f = SocialRecovery.finalizeInput(identity, record.target)
    return sendRecoveryTx("finalizeRecovery", "finalize", f.i, f.o)
}

/** Closes this recovery as expired once its 7-day session has passed without enough approvals. The bond is burnt. Returns the umid. */
fun VarnirClient.expireRecovery(): String {
    val record = requireOwnRecovery("expireRecovery")
    val e = SocialRecovery.expireInput(identity, record.target)
    return sendRecoveryTx("expireRecovery", "expire", e.i, e.o)
}

/**
 * The `recovery` block on an identity's state, as stored ([SocialRecovery.effectiveConfig] applies a due staged
 * change), read from 2 agreeing ledger nodes. Defaults to this client's own identity. null means the nodes agree there
 * is none. A read that failed or on which the nodes disagree THROWS a retryable NODE_UNREACHABLE: "could not read" is
 * never reported as "no recovery", so an owner cannot miss an active recovery.
 */
@JvmOverloads
fun VarnirClient.getRecoveryConfig(identityToRead: String? = null): RecoveryConfig? {
    val doc = readRecoveryStream("getRecoveryConfig", identityToRead ?: identity)
    return doc?.get("recovery")?.takeIf { it.isJsonObject }?.let { RecoveryConfig(it.asJsonObject) }
}

/**
 * A recovery record from 2 agreeing ledger nodes. null means the nodes agree [recordId] is not a guardian-key recovery
 * record. A read that failed or on which the nodes disagree THROWS a retryable NODE_UNREACHABLE, never null. Defaults to
 * this client's own identity, the record id for a client built by [SocialRecovery.startRecovery].
 */
@JvmOverloads
fun VarnirClient.getRecovery(recordId: String? = null): RecoveryRecord? {
    val id = recordId ?: identity
    return asRecoveryRecord(id, readRecoveryStream("getRecovery", id))
}
