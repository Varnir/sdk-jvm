package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest

/**
 * The tenant fee, in the transfer's own asset: [fee] is what the tag carries
 * as `maxFee`, [total] is amount + fee, and a sub-tenant's [base] and
 * [overlay] are the two parts of it.
 */
data class TenantQuote(
    val fee: String,
    val total: String,
    val base: String? = null,
    val overlay: String? = null,
)

/** What a tagged [SendResult] says about the tenant leg: the shard written and the quoted fee. */
data class TenantTagInfo(val shardId: String, val quote: TenantQuote)

/**
 * The tenancy fee one operation carries ([TenantTag.quoteMemberFee]), raw in the asset's smallest unit; a
 * sub-tenancy's [base] (the parent's adjusted rate) and [overlay] (the sub's own) are the two parts of it.
 */
data class MemberFee(val fee: String, val base: String? = null, val overlay: String? = null)

/**
 * The tenancy fee a member's send pays, per route, as [VarnirClient.quoteTenantFee] returns it: [transfer] for a
 * send that settles on the ledger (and an invoice payment), [withdrawal] for an L1 withdrawal (W2).
 */
data class TenantFeeQuote(
    /** The tenancy the sender's own membership record names (`tm.m`). */
    val tenantId: String,
    /** The sender's one valid shard of it. */
    val shardId: String,
    val transfer: MemberFee,
    val withdrawal: MemberFee,
)

/** The member-paid L1 withdrawal (W2), ready to be signed and sent. */
class MemberWithdrawal(
    /** The `$tx`, keys in the order that is signed. */
    val tx: JsonObject,
    val shardId: String,
    val quote: TenantQuote,
    /** The entry-node label: the tenant family root (the parent's id for a sub-tenant). */
    val entryLabel: String,
)

/** Inputs of [TenantTag.buildMemberWithdrawal]. */
class MemberWithdrawalInput(
    /** The plain withdrawal `$tx` (`$entry` `sign`, as [Transactions.send] builds it); never changed. */
    val tx: JsonObject,
    /** The sender identity (the member). */
    val from: String,
    /** Raw smallest-unit amount, a whole-number string. */
    val amount: String,
    val tenantId: String,
    /** The tenant's master stream state. */
    val master: GsonObject?,
    /** The parent's master state, when [master] is a sub-tenant. */
    val parent: GsonObject? = null,
    /** The sender's own stream state (its `tm` record). */
    val senderState: GsonObject?,
    /** The caller's cap on the withdrawal fee (`maxTenantFee`), signed as `maxFee`; null for none. */
    val maxFee: String? = null,
    /** Clock for the membership check. */
    val now: Long = System.currentTimeMillis(),
)

/** Names the tenant a [VarnirClient.transferOnLedger] is tagged for. */
data class TenantRef(val id: String)

/** The unsigned tagged transfer, ready to be signed and sent. */
class MembershipTransfer(
    /** The unsigned `$tx`, keys in the order that is signed. */
    val tx: JsonObject,
    val shardId: String,
    val quote: TenantQuote,
    /** The entry-node label: the tenant family root (the parent's id for a sub-tenant). */
    val entryLabel: String,
)

/** Inputs of [TenantTag.buildMembershipTransfer]; see the spec, section 4. */
class MembershipTransferInput(
    /** Varnir.CryptoTransfer's contract id. */
    val cryptoTransferId: String,
    val namespace: String,
    /** The sender identity (the member). */
    val from: String,
    val to: String,
    /** Ledger network code (`SEP`), as `$i.owner.network`. */
    val network: String,
    /** L2 partition token key (`#native` or the normalised contract address). */
    val token: String,
    /** Raw smallest-unit amount, a whole-number string. */
    val amount: String,
    val tenantId: String,
    /** The tenant's master stream state, read off the ledger. */
    val master: GsonObject?,
    /** The parent's master state, when [master] is a sub-tenant. */
    val parent: GsonObject? = null,
    /** The sender's own stream state (its `tm` record). */
    val senderState: GsonObject?,
    /** `$expire` (ms since epoch), signed with the rest. */
    val expire: Long,
    /** Clock for the shard-copy and membership checks. */
    val now: Long = System.currentTimeMillis(),
    /** Extra `$i.owner` fields written after the tag, in order (String or Boolean values). */
    val ownerExtra: Map<String, Any> = emptyMap(),
    /** Extra `$o.to` fields written after `$stream` (`wallet`), in order. */
    val toExtra: Map<String, Any> = emptyMap(),
    /** The `$entry` of the built transaction (`transfer`; `payinvoice` for a member paying an invoice). */
    val entry: String = "transfer",
    /** Extra `$o` outputs written after `tenant`, in order: name to stream id, each as `{$stream: id}`. */
    val outputStreams: Map<String, String> = emptyMap(),
)

/**
 * Tenant-tagged transfers (the sub-tenancy design
 * section 4.5) and the pure functions they need. Ported from
 * `tenant-tag.ts`; the port spec is
 * the tenant-tag and node-reads port spec.
 *
 * The shard and fee functions mirror the `tenant-fee` block every fee-taking
 * contract carries. The ledger recomputes every one of them, so these exist to
 * build the exact transaction it expects and to refuse early with a clear
 * reason. Key order of the built `$tx` is part of the signed bytes.
 */
object TenantTag {
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val DIGITS = Regex("^[0-9]{1,40}$")
    private val TEN_THOUSAND = BigInteger.valueOf(10_000)

    /** Reserved (priority) shards start here, past every hashed range. */
    const val RESERVED_BASE: Int = 256
    const val PRIORITY_SHARDS_MAX: Int = 8
    const val COPY_EPOCH: Int = 1
    const val COPY_LEASE_MARGIN_MS: Long = 15 * 60_000

    private const val MAX_SAFE = 9_007_199_254_740_991L

    private fun sha256Hex(v: String): String =
        MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun refuse(message: String) = VarnirException(VarnirErrorCode.VALIDATION, message)

    // -- tolerant reads of schemaless documents (JavaScript semantics where it matters) -------------------------

    private fun GsonObject?.child(name: String): JsonElement? {
        val v = this?.get(name)
        return if (v == null || v.isJsonNull) null else v
    }

    /** JavaScript truthiness of a parsed JSON value. */
    private fun jsTruthy(v: JsonElement?): Boolean {
        if (v == null || v.isJsonNull) return false
        if (!v.isJsonPrimitive) return true
        val p = v.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isString -> p.asString.isNotEmpty()
            else -> try { val d = p.asBigDecimal; d.signum() != 0 } catch (_: Exception) { true }
        }
    }

    private fun JsonElement?.obj(): GsonObject? = if (this != null && isJsonObject) asJsonObject else null

    private fun JsonElement?.str(): String? =
        if (this != null && isJsonPrimitive && asJsonPrimitive.isString) asString else null

    /** `Number.isInteger`: a JSON number with no fractional part. */
    private fun JsonElement?.integral(): BigInteger? {
        if (this == null || !isJsonPrimitive || !asJsonPrimitive.isNumber) return null
        val bd: BigDecimal = asJsonPrimitive.asBigDecimal
        return try {
            bd.toBigIntegerExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    /** `Number.isSafeInteger`. */
    private fun JsonElement?.safeLong(): Long? {
        val i = integral() ?: return null
        return if (i.abs() <= BigInteger.valueOf(MAX_SAFE)) i.toLong() else null
    }

    /** JavaScript truthiness of a JSON value. */
    private fun JsonElement?.truthy(): Boolean {
        if (this == null || isJsonNull) return false
        if (!isJsonPrimitive) return true
        val p = asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isNumber -> p.asBigDecimal.signum() != 0
            else -> p.asString.isNotEmpty()
        }
    }

    /** `BigInt(value)` for a number (integer) or a digit string; throws like BigInt does. */
    private fun bigInt(v: JsonElement?): BigInteger {
        if (v == null || v.isJsonNull) throw IllegalArgumentException("cannot convert $v to a BigInt")
        if (v.isJsonPrimitive) {
            val p = v.asJsonPrimitive
            if (p.isNumber) return v.integral() ?: throw IllegalArgumentException("${p.asString} is not a whole number")
            if (p.isString) {
                val s = p.asString.trim()
                return if (s.isEmpty()) BigInteger.ZERO else
                    try { BigInteger(s) } catch (_: NumberFormatException) { throw IllegalArgumentException("cannot convert '$s' to a BigInt") }
            }
            if (p.isBoolean) return if (p.asBoolean) BigInteger.ONE else BigInteger.ZERO
        }
        throw IllegalArgumentException("cannot convert $v to a BigInt")
    }

    // -- shard and fee functions ------------------------------------------------------------------------------

    /** Which shard a sender uses: the first 8 hex chars of sha256(sender stream id), mod the shard count. */
    fun shardIndex(senderStreamId: String, shards: Int): Int {
        require(shards >= 1) { "shards must be a positive whole number" }
        return (sha256Hex(senderStreamId).substring(0, 8).toLong(16) % shards).toInt()
    }

    /** The id of a tenant's shard stream: sha256(tenantId + "tenant.shard." + index). */
    fun shardStreamId(tenantId: String, index: Int): String = sha256Hex(tenantId + "tenant.shard." + index)

    /**
     * Which shard a sender uses under [feeConfig]: its reserved shard when
     * `feeConfig.priority` names it, otherwise [shardIndex]. A malformed
     * priority map is refused.
     */
    fun shardIndexFor(senderStreamId: String, feeConfig: GsonObject?): Int {
        val p = feeConfig.child("priority")
        if (p != null && p.isJsonObject && p.asJsonObject.has(senderStreamId)) {
            val i = p.asJsonObject.get(senderStreamId).integral()
            if (i == null || i < BigInteger.valueOf(RESERVED_BASE.toLong()) || i >= BigInteger.valueOf((RESERVED_BASE + PRIORITY_SHARDS_MAX).toLong())) {
                throw IllegalArgumentException("the tenant's priority shard map is malformed")
            }
            return i.toInt()
        }
        val shards = feeConfig.child("shards").integral()
        require(shards != null && shards >= BigInteger.ONE && shards <= BigInteger.valueOf(Int.MAX_VALUE.toLong())) {
            "shards must be a positive whole number"
        }
        return shardIndex(senderStreamId, shards!!.toInt())
    }

    /** Every shard index a tenant ever created, hashed then reserved. */
    fun allShardIndexes(master: GsonObject?): List<Int> {
        val n = master.child("shardsCreated").integral()?.takeIf { it.signum() > 0 }?.toInt() ?: 0
        val r = master.child("reservedCreated").integral()?.takeIf { it.signum() > 0 }?.toInt() ?: 0
        return (0 until n).toList() + (0 until r).map { RESERVED_BASE + it }
    }

    /**
     * Whether the master records that EVERY shard holds its current copy of the
     * fee config, so a transfer can leave out `$r.tenant`: a `copySeq`, the
     * current `copyEpoch`, a lease that outlasts [now] by the margin, and
     * `copySynced` listing every shard index.
     */
    fun shardsSynced(master: GsonObject?, now: Long = System.currentTimeMillis()): Boolean {
        if (master == null) return false
        val seq = master.child("copySeq").safeLong()
        val synced = master.child("copySynced")
        if (seq == null || seq < 1 || synced == null || !synced.isJsonArray) return false
        if (master.child("copyEpoch").integral() != BigInteger.valueOf(COPY_EPOCH.toLong())) return false
        val until = master.child("copyValidUntil").safeLong()
        if (until == null || until <= now + COPY_LEASE_MARGIN_MS) return false
        val listed = synced.asJsonArray.mapNotNull { it.integral() }.toSet()
        val all = allShardIndexes(master)
        return all.isNotEmpty() && all.all { listed.contains(BigInteger.valueOf(it.toLong())) }
    }

    private class Rate(val bps: BigInteger, val flat: BigInteger)

    private fun rateOf(rates: JsonElement?, op: String): Rate? {
        val rate = rates.obj().child(op) ?: return null
        if (!rate.truthy()) return null
        val r = rate.obj() ?: throw IllegalArgumentException("the fee rate for $op is malformed")
        return Rate(bigInt(r.get("bps")), bigInt(r.get("flat")))
    }

    private fun feeOf(rate: Rate?, amount: String): BigInteger {
        require(DIGITS.matches(amount)) { "amount must be a whole-number string" }
        if (rate == null) return BigInteger.ZERO
        return BigInteger(amount).multiply(rate.bps).divide(TEN_THOUSAND).add(rate.flat)
    }

    /** The fee for [amount] under [op]: bps of the amount rounded down, plus the flat part. */
    fun quoteFee(feeConfig: GsonObject?, op: String, amount: String): String =
        feeOf(rateOf(feeConfig.child("rates"), op), amount).toString()

    // -- tenant deposit fee (the tenant deposit-fee decision) ---------------------------------

    /** The hard maximum of a deposit fee's percentage part, 3% (DEPOSIT_FEE_BPS_MAX in Varnir.Tenants). */
    const val DEPOSIT_FEE_BPS_MAX: Int = 300

    /** Varnir's ceiling bps on a tenant it has set none for: 1%, no asset caps. */
    const val DEPOSIT_FEE_CEILING_DEFAULT_BPS: Int = 100

    private val ROW_DIGITS = Regex("^[0-9]{1,30}$")

    private val HEX_TOKEN = Regex("^(0x)?[0-9A-Fa-f]+$")
    private val BPS_MAX = BigInteger.valueOf(DEPOSIT_FEE_BPS_MAX.toLong())

    private fun JsonElement?.rowDigits(): String? = str()?.takeIf { ROW_DIGITS.matches(it) }

    /** The key a rule row is looked up under (Varnir.Deposit tdAssetKey): "<network>:<token>", a hex token in lower case, no token "#native". */
    private fun depositFeeKey(assetKey: String): String {
        val i = assetKey.indexOf(':')
        if (i < 0) return assetKey
        val token = assetKey.substring(i + 1).ifEmpty { "#native" }
        return assetKey.substring(0, i) + ":" + (if (HEX_TOKEN.matches(token)) token.lowercase() else token)
    }

    private class DepositFeeRow(val min: BigInteger, val activation: BigInteger)

    /** A rule's row for [key], or null for none or a malformed one (Varnir.Deposit tdRow). */
    private fun depositFeeRow(assets: JsonElement?, key: String): DepositFeeRow? {
        val row = assets.obj().child(key).obj() ?: return null
        val min = row.child("min").rowDigits() ?: return null
        val activation = row.child("activation").rowDigits() ?: return null
        return DepositFeeRow(BigInteger(min), BigInteger(activation))
    }

    /** The fee on [a] under [bps] and a row (Varnir.Deposit tdFee). */
    private fun depositFeeOn(bps: BigInteger, row: DepositFeeRow?, a: BigInteger, first: Boolean): BigInteger {
        if (row == null || a.signum() <= 0) return BigInteger.ZERO
        var fee = a.multiply(bps).divide(TEN_THOUSAND).max(row.min)
        if (first) fee = fee.add(row.activation)
        return fee.min(a.multiply(BigInteger.valueOf(5_000)).divide(TEN_THOUSAND))
    }

    /** `Number.isInteger(v) && v >= 0`, as the whole number, or null. */
    private fun JsonElement?.wholeBps(): BigInteger? = integral()?.takeIf { it.signum() >= 0 }

    /**
     * The tenant deposit fee on one credited amount under one rule (a fee config's `depositFee` or a wallet's
     * `depositFeeRule`), in the asset's smallest unit: max(floor(amount x min(bps, 300) / 10000), min), plus the
     * activation when [first], never more than half the amount. A hex token in [assetKey] ("<network>:<token>") is
     * looked up in lower case. No rule, a bps that is not a whole number >= 0, no row (or a malformed row) for the
     * asset, or a zero amount: "0". Mirrors Varnir.Deposit tdFee; for what a deposit to a wallet is actually charged,
     * use [depositFeeCharged].
     */
    fun quoteDepositFee(rule: GsonObject?, assetKey: String, amount: String, first: Boolean): String {
        require(DIGITS.matches(amount)) { "amount must be a whole-number string" }
        val bps = rule.child("bps").wholeBps() ?: return "0"
        return depositFeeOn(bps.min(BPS_MAX), depositFeeRow(rule.child("assets"), depositFeeKey(assetKey)), BigInteger(amount), first).toString()
    }

    /**
     * What the ledger charges on one deposit of [amount] in [assetKey] to a tenant deposit wallet, from the wallet's
     * stream state (`tenant`, `depositFeeRule`, `depositFeeActivated`), the tenant's current rule
     * (`feeConfig.depositFee`) and Varnir's ceiling (the master's `depositFeeCeiling`; null is the 1% default, no
     * asset caps). Mirrors Varnir.Deposit tdRuleOf, tdAssetKey, tdRow, tdFee and tdTake: the snapshot counts only on
     * a wallet whose `tenant` is the snapshot's `tenantId`; the activation only when the snapshot row has one and the
     * wallet has no `depositFeeActivated`; the fee is the lower of the snapshot's and the current rule's clamped to
     * the ceiling (a malformed current row is no row). A second deposit to a new wallet in the same ledger
     * transaction pays no activation: pass the wallet with `depositFeeActivated` set for it.
     */
    fun depositFeeCharged(walletState: GsonObject?, current: GsonObject?, ceiling: GsonObject?, assetKey: String, amount: String): String {
        require(DIGITS.matches(amount)) { "amount must be a whole-number string" }
        val a = BigInteger(amount)
        val tenant = walletState.child("tenant").str()?.takeIf { HEX64.matches(it) } ?: return "0"
        val r = walletState.child("depositFeeRule").obj() ?: return "0"
        if (r.child("tenantId").str() != tenant) return "0"
        val bps = r.child("bps").wholeBps()?.takeIf { it <= BPS_MAX } ?: return "0"
        val snapAssets = r.child("assets").obj() ?: return "0"
        val key = depositFeeKey(assetKey)
        val snapRow = depositFeeRow(snapAssets, key) ?: return "0"
        if (a.signum() <= 0) return "0"
        val first = snapRow.activation.signum() > 0 && !jsTruthy(walletState.child("depositFeeActivated"))
        val ceilBps: BigInteger? = if (ceiling == null) BigInteger.valueOf(DEPOSIT_FEE_CEILING_DEFAULT_BPS.toLong()) else ceiling.child("bps").wholeBps()
        var curFee = BigInteger.ZERO
        val curBps = current.child("bps").wholeBps()
        if (current != null && curBps != null && ceilBps != null) {
            val curRow = depositFeeRow(current.child("assets"), key)
            val capRow = depositFeeRow(ceiling.child("assets"), key) ?: DepositFeeRow(BigInteger.ZERO, BigInteger.ZERO)
            if (curRow != null) {
                curFee = depositFeeOn(curBps.min(ceilBps).min(BPS_MAX), DepositFeeRow(curRow.min.min(capRow.min), curRow.activation.min(capRow.activation)), a, first)
            }
        }
        return depositFeeOn(bps, snapRow, a, first).min(curFee).toString()
    }

    /**
     * The `depositFeeRule` snapshot a tenant deposit wallet carries, read from its stream state as
     * `{tenantId, version, bps, assets}`, or null when it is absent, not for the wallet's tenant (the wallet's
     * `tenant` not a tenant id, or not the rule's `tenantId`: the ledger charges nothing then), or malformed: version
     * not a whole number >= 0, bps not a whole number 0..300, assets not an object, or a row's min or activation not
     * a whole-number string.
     */
    fun parseDepositFeeRule(walletState: GsonObject?): GsonObject? {
        val r = walletState.child("depositFeeRule").obj() ?: return null
        val tenant = walletState.child("tenant").str()?.takeIf { HEX64.matches(it) } ?: return null
        val tenantId = r.child("tenantId").str()?.takeIf { it == tenant } ?: return null
        val version = r.child("version").safeLong()?.takeIf { it >= 0 } ?: return null
        val bps = r.child("bps").integral()?.takeIf { it.signum() >= 0 && it <= BigInteger.valueOf(DEPOSIT_FEE_BPS_MAX.toLong()) } ?: return null
        val raw = r.child("assets").obj() ?: return null
        val assets = GsonObject()
        for ((key, value) in raw.entrySet()) {
            val row = value.obj() ?: return null
            val min = row.child("min").rowDigits() ?: return null
            val activation = row.child("activation").rowDigits() ?: return null
            assets.add(key, GsonObject().apply { addProperty("min", min); addProperty("activation", activation) })
        }
        return GsonObject().apply {
            addProperty("tenantId", tenantId)
            addProperty("version", version)
            addProperty("bps", bps.toInt())
            add("assets", assets)
        }
    }

    /**
     * A parent's rate for [op] adjusted for one partner: bps and flat each
     * scaled by (10000 + adjust) / 10000, rounded down, the factor never
     * below 0 and bps never above 10000.
     */
    private fun adjustedBase(rates: JsonElement?, op: String, adjust: BigInteger?): Rate? {
        val a = adjust ?: BigInteger.ZERO
        if (a < BigInteger.valueOf(-10_000) || a > TEN_THOUSAND) throw IllegalArgumentException("the partner's baseAdjustBps is malformed")
        val rate = rateOf(rates, op) ?: return null
        val factor = BigInteger.ZERO.max(TEN_THOUSAND.add(a))
        val bps = rate.bps.multiply(factor).divide(TEN_THOUSAND)
        return Rate(bps.min(TEN_THOUSAND), rate.flat.multiply(factor).divide(TEN_THOUSAND))
    }

    /** What a sender under a sub-tenant pays: `base` from the parent's rates adjusted by the sub's terms, `overlay` from the sub's own. */
    fun quoteSplit(sub: GsonObject?, parent: GsonObject?, op: String, amount: String): Triple<String, String, String> {
        val cfg = sub.child("feeConfig").obj()
        val adjust = cfg.child("terms").obj().child("baseAdjustBps")
        val adjustInt: BigInteger? = if (adjust == null) null else (adjust.integral() ?: throw IllegalArgumentException("the partner's baseAdjustBps is malformed"))
        val parentRates = parent.child("feeConfig").obj().child("rates")
        val base = feeOf(adjustedBase(parentRates, op, adjustInt), amount)
        val overlay = feeOf(rateOf(cfg.child("rates"), op), amount)
        return Triple(base.toString(), overlay.toString(), base.add(overlay).toString())
    }

    /** How a tenant proves a sender belongs to it: absent is "live", as on the ledger. */
    fun signingMode(master: GsonObject?): String {
        val s = master.child("signing") ?: return "live"
        val mode = s.obj()?.child("mode").str()
        if (mode != "live" && mode != "membership") throw IllegalArgumentException("the tenant's signing mode is malformed")
        return mode
    }

    /**
     * The membership record's hash `join` writes for [senderId] under
     * [master]: sha256(tenantId|subId|senderId|"varnir.tenant.member"), where
     * a sub names its parent and itself and a tenant with no parent names
     * itself and "".
     */
    fun tenantMemberHash(master: GsonObject?, senderId: String): String {
        val parentId = master.child("parentId").str()
        val tenantId = if (parentId != null) parentId else master.child("tenantId").str()
        val subId = if (parentId != null) master.child("tenantId").str() else ""
        return sha256Hex("${tenantId ?: "undefined"}|${subId ?: "undefined"}|$senderId|varnir.tenant.member")
    }

    /**
     * Why [senderState] holds no usable membership of [master], or null. The
     * same checks as the ledger's tenantAssertMember, in its order: the record
     * (its hash), then the tenant's `revokedBefore`. There is no membership
     * lease (2026-11-30): `tm.expires` is not read. [at] is kept for callers.
     */
    @Suppress("UNUSED_PARAMETER")
    fun membershipProblem(master: GsonObject?, senderId: String, senderState: GsonObject?, at: Long): VarnirException? {
        val tenant = master.child("tenantId").str()
        val tm = senderState.child("tm").obj()
        if (tm == null || tm.child("h").str() != tenantMemberHash(master, senderId)) {
            return VarnirException(
                VarnirErrorCode.TENANT_NOT_MEMBER,
                "This identity is not a member of tenant $tenant: join it first (through the tenant's own app or gateway).",
            )
        }
        // No membership lease (2026-11-30): tm.expires is not read.
        val before = master.child("revokedBefore").safeLong() ?: 0L
        val issued = tm.child("issued").safeLong()
        if (issued == null || issued <= before) {
            return VarnirException(
                VarnirErrorCode.TENANT_NOT_MEMBER,
                "This identity's membership of tenant $tenant was revoked: join again.",
            )
        }
        return null
    }

    private fun contractRefOf(id: String) = site.varnir.sdk.contractRef(id)

    /**
     * The unsigned tagged transfer a member signs in `membership` signing,
     * shaped exactly as the tenant gateway's `/v1/prepare` builds it: the tag
     * `$i.owner.tenant = {id, version, [parentVersion,] maxFee}` with maxFee
     * the fee quoted now, the sender's shard as an unsigned `$o.tenant`,
     * `$r.tenant` (the master) unless every shard holds a current copy
     * ([shardsSynced]), and `$r.parent` for a sub-tenant.
     *
     * Check order, the first failure wins: ids and amount, master kind
     * (NOT_FOUND), suspended (CONTRACT_REJECTED), fee config, signing mode
     * (TENANT_NEEDS_GATEWAY for `live`), parent, membership (hash and
     * revoke; no lease), then fee and shard.
     *
     * @throws VarnirException TENANT_NEEDS_GATEWAY, TENANT_NOT_MEMBER,
     *   NOT_FOUND, CONTRACT_REJECTED or VALIDATION (no membership lease: `tm.expires` is not read).
     */
    @JvmStatic
    fun buildMembershipTransfer(input: MembershipTransferInput): MembershipTransfer {
        val now = input.now
        val master = input.master
        val tenantId = input.tenantId
        if (!HEX64.matches(tenantId)) throw refuse("tenant.id must be the 64-character hex id of a tenant master")
        if (!HEX64.matches(input.from) || !HEX64.matches(input.to)) throw refuse("from and to must be 64-character hex identity ids")
        if (!DIGITS.matches(input.amount) || BigInteger(input.amount) < BigInteger.ONE) throw refuse("amount must be a positive whole-number string")
        if (master == null || master.child("kind").str() != "varnir.tenant" || master.child("tenantId").str() != tenantId) {
            throw VarnirException(VarnirErrorCode.NOT_FOUND, "$tenantId is not a tenant stream")
        }
        if (master.child("suspended").truthy()) {
            throw VarnirException(VarnirErrorCode.CONTRACT_REJECTED, "This tenant is suspended: its tagged transfers are refused.")
        }
        val cfg = master.child("feeConfig").obj()
        val version = cfg.child("version").integral()
        if (cfg == null || version == null || cfg.child("shards").integral() == null) throw refuse("The tenant has no usable fee config.")
        val mode = try {
            signingMode(master)
        } catch (e: IllegalArgumentException) {
            throw refuse(e.message ?: "the tenant's signing mode is malformed")
        }
        if (mode != "membership") {
            throw VarnirException(
                VarnirErrorCode.TENANT_NEEDS_GATEWAY,
                "This tenant signs every transfer (signing live): its tenant key must sign the shard, so send through the tenant gateway (/v1/prepare and /v1/submit).",
            )
        }

        val parentIdEl = master.child("parentId")
        val parentId = parentIdEl.str()
        val isSub = parentId != null
        if (parentIdEl != null && !isSub) throw refuse("the tenant's parentId is malformed")
        var parentVersion: BigInteger? = null
        if (isSub) {
            val parent = input.parent
            val parentCfgEl = parent.child("feeConfig")
            if (parent == null || parent.child("kind").str() != "varnir.tenant" || parent.child("tenantId").str() != parentId || !jsTruthy(parentCfgEl)) {
                throw VarnirException(VarnirErrorCode.NOT_FOUND, "The sub-tenant's parent master could not be read.")
            }
            if (parent.child("parentId") != null) throw refuse("A sub-tenant's parent cannot itself be a sub-tenant.")
            val suspended = parent.get("suspended")
            if (!(suspended != null && suspended.isJsonPrimitive && suspended.asJsonPrimitive.isBoolean && !suspended.asBoolean)) {
                throw VarnirException(VarnirErrorCode.CONTRACT_REJECTED, "This sub-tenant's parent is suspended: its tagged transfers are refused.")
            }
            // Truthy but not an object (a string, a number, an array): TS reads `.version` off it, finds none, and refuses here.
            parentVersion = parentCfgEl.obj().child("version").integral() ?: throw refuse("The parent has no usable fee config.")
        }

        // The ledger checks the lease at its own clock, at most at $expire: refuse a lease that ends before then.
        membershipProblem(master, input.from, input.senderState, maxOf(now, input.expire))?.let { throw it }

        val fee: String
        val split: Triple<String, String, String>?
        val index: Int
        try {
            split = if (isSub) quoteSplit(master, input.parent, "transfer", input.amount) else null
            fee = split?.third ?: quoteFee(cfg, "transfer", input.amount)
            index = shardIndexFor(input.from, cfg)
        } catch (e: IllegalArgumentException) {
            throw refuse(e.message ?: "the tenant's fee config is malformed")
        }
        val shardId = shardStreamId(tenantId, index)

        val tag = JsonObject().put("id", tenantId).put("version", version.toLong())
        if (isSub) tag.put("parentVersion", parentVersion!!.toLong())
        tag.put("maxFee", fee)

        val owner = JsonObject()
            .put("\$stream", input.from)
            .put("network", input.network)
            .put("token", input.token)
            .put("amount", input.amount)
            .put("tenant", tag)
        putExtras(owner, input.ownerExtra)

        val to = JsonObject().put("\$stream", input.to)
        putExtras(to, input.toExtra)

        val outputs = JsonObject().put("to", to).put("tenant", JsonObject().put("\$stream", shardId))
        for ((name, stream) in input.outputStreams) outputs.put(name, JsonObject().put("\$stream", stream))

        // Built in the gateway's key order, including where `$r` lands when it is dropped and re-added for a
        // synced sub-tenant (after `$expire`), so the JSON the sender signs is the same bytes.
        val synced = shardsSynced(master, now)
        val tx = JsonObject()
            .put("\$contract", contractRefOf(input.cryptoTransferId))
            .put("\$namespace", input.namespace)
            .put("\$entry", input.entry)
            .put("\$i", JsonObject().put("owner", owner))
            .put("\$o", outputs)
        if (!synced) {
            val r = JsonObject().put("tenant", tenantId)
            if (isSub) r.put("parent", parentId!!)
            tx.put("\$r", r)
        }
        tx.put("\$expire", input.expire)
        if (synced && isSub) tx.put("\$r", JsonObject().put("parent", parentId!!))

        val total = BigInteger(input.amount).add(BigInteger(fee)).toString()
        val quote = if (split != null) TenantQuote(fee, total, split.first, split.second) else TenantQuote(fee, total)
        return MembershipTransfer(tx, shardId, quote, if (isSub) parentId!! else tenantId)
    }

    // ---- tag-free tenancy fees, client side (plan
    // the tenancy-leave and tag-free-fees design B7;
    // review M3/M4/R2 in the backlog). Mirrors chain-client tenant-tag.ts. ----

    /** The ledger's refusals of a tagged transfer that mean tag-free fees are off: a self-added tag is then sent once more untagged. */
    val SWITCH_OFF_TAG_REFUSALS: List<String> = listOf(
        "a shard named without a tenant id needs tag-free fees",
        "a tenant-tagged transfer cannot be held for co-signing yet",
        "a key with a spending policy cannot send a tenant-tagged transfer",
        "this tenant is out of credits",
    )

    /** The untagged retry's refusal once tag-free fees are on: the first refusal is then the one thrown. */
    const val NAME_ITS_SHARD: String = "belongs to a tenancy: name its shard"

    /** The tenancy the sender's own membership record names (`tm.m`, 64 lowercase hex), or null. */
    fun membershipTenancyId(senderState: GsonObject?): String? =
        senderState.child("tm").obj().child("m").str()?.takeIf { HEX64.matches(it) }

    /**
     * The tenancy whose shard a send with no caller-named tenancy must name,
     * or null to send untagged as before. Mirrors Varnir.CryptoTransfer's
     * `tenantOfIdentity`: the record names `tm.m`; [master] is the tenant
     * master there; `tm.h` hashes to it; `tm.issued` is after its
     * `revokedBefore`; `suspended` is exactly false; a sub's [parent] is a
     * tenant master at its `parentId` that is not suspended; and it signs in
     * `membership` mode. Never names a tenancy the sender is not a member of.
     */
    fun identityTenancy(senderId: String, senderState: GsonObject?, master: GsonObject?, parent: GsonObject?): String? {
        val m = membershipTenancyId(senderState) ?: return null
        val tm = senderState.child("tm").obj()
        if (master == null || master.child("kind").str() != "varnir.tenant" || master.child("tenantId").str() != m) return null
        if (tm.child("h").str() != tenantMemberHash(master, senderId)) return null
        val before = master.child("revokedBefore").safeLong() ?: 0L
        val issued = tm.child("issued").safeLong() ?: return null
        if (issued <= before) return null
        if (!isFalse(master.child("suspended"))) return null
        val parentId = master.child("parentId").str()
        if (parentId != null) {
            if (parent == null || parent.child("kind").str() != "varnir.tenant" || parent.child("tenantId").str() != parentId) return null
            if (!isFalse(parent.child("suspended"))) return null
        }
        val mode = try { signingMode(master) } catch (e: IllegalArgumentException) { return null } catch (e: VarnirException) { return null }
        return if (mode == "membership") m else null
    }

    private fun isFalse(v: JsonElement?): Boolean =
        v != null && v.isJsonPrimitive && v.asJsonPrimitive.isBoolean && !v.asBoolean

    /** Whether a ledger refusal is one of [SWITCH_OFF_TAG_REFUSALS]. */
    fun isSwitchOffTagRefusal(message: String): Boolean = SWITCH_OFF_TAG_REFUSALS.any { message.contains(it) }

    /** R2: the shard a confirm of a co-sign proposal must name as `$o.tenant` (its tenancy fee is held in escrow), or null. */
    fun proposalEscrowShard(proposalDoc: GsonObject?): String? {
        val e = proposalDoc.child("tenantFee").obj() ?: return null
        if (e.child("state").str() != "held") return null
        return e.child("shard").str()?.takeIf { HEX64.matches(it) }
    }

    /**
     * The shape a member's self-tagged transfer is sent in (chain-client
     * `feeBoundShape`), from the gateway-shape [tx] [buildMembershipTransfer]
     * returns, the fee quoted at build time and the caller's OPTIONAL cap
     * [maxFee] (smallest unit; optional by Adam's decision of 2026-11-30,
     * HIGHLY RECOMMENDED: pass the fee the user was shown). The ledger: no
     * cap, the send processes (refused if the fee is above 3% of the amount, and
     * refused right after a fee rise until a cap is signed); fee <= cap, it
     * processes; fee > cap, it fails.
     *
     * - A cap: the tagged form, `maxFee` = the cap (`id` and `$r.tenant` kept).
     *   Below the quote, or not a whole-number string: VALIDATION, nothing signed.
     * - No cap: the tag-free form: no `id`, no `maxFee`, no `$r.tenant`
     *   (`parentVersion` and `$r.parent` kept for a sub). Returns a new object.
     */
    fun feeBoundShape(tx: JsonObject, quoteFee: String, maxFee: String?): JsonObject {
        fun copy(o: JsonObject, vararg drop: String): JsonObject {
            val out = JsonObject()
            for (k in o.keys) if (k !in drop) out.put(k, o[k]!!)
            return out
        }
        val inputs = tx.getObject("\$i")
        val owner = inputs.getObject("owner")
        val tag = owner.getObject("tenant")
        val newTag = if (maxFee != null) {
            if (!DIGITS.matches(maxFee)) throw refuse("maxTenantFee must be a whole-number string in the asset's smallest unit")
            if (BigInteger(quoteFee) > BigInteger(maxFee)) {
                throw refuse("This identity's tenancy now charges a fee of $quoteFee on this transfer, above the $maxFee agreed. Nothing was signed; review the fee and send again.")
            }
            copy(tag).put("maxFee", maxFee)
        } else {
            copy(tag, "id", "maxFee")
        }
        val out = JsonObject()
        for (k in tx.keys) {
            val v = tx[k]!!
            when {
                k == "\$i" -> out.put(k, copy(inputs).put("owner", copy(owner).put("tenant", newTag)))
                k == "\$r" && maxFee == null -> {
                    val r = copy(v as JsonObject, "tenant")
                    if (r.keys.isNotEmpty()) out.put(k, r)
                }
                else -> out.put(k, v)
            }
        }
        return out
    }

    /**
     * The fee [op] (`transfer` or `withdrawal`) carries for [amount] under [master] (and [parent] for a
     * sub-tenancy): [quoteSplit] for a sub, [quoteFee] otherwise (chain-client `quoteMemberFee`).
     *
     * @throws IllegalArgumentException for a fee config the quote cannot use.
     */
    fun quoteMemberFee(master: GsonObject?, parent: GsonObject?, op: String, amount: String): MemberFee {
        if (master.child("parentId").str() != null) {
            val (base, overlay, fee) = quoteSplit(master, parent, op, amount)
            return MemberFee(fee, base, overlay)
        }
        return MemberFee(quoteFee(master.child("feeConfig").obj(), op, amount))
    }

    /**
     * W2, the member-paid L1 withdrawal (chain-client `buildMemberWithdrawal`; B6 of
     * the tenancy-leave and tag-free-fees design).
     *
     * Returns a copy of the plain withdrawal that names the member's shard UNSIGNED in `$o.tenant` with the fee
     * bound `$i.owner.tenant = {version, [parentVersion,] [maxFee]}`: never an `id` and never `$r.tenant`. A
     * sub-tenancy adds `parentVersion` and `$r.parent`. `$expire` stays last. The quote is priced from
     * `rates.withdrawal`.
     *
     * Check order, the first failure wins: tenancy id and amount (VALIDATION), master kind (NOT_FOUND), fee
     * config (VALIDATION), signing mode (TENANT_NEEDS_GATEWAY for `live`), a sub's parent (NOT_FOUND),
     * membership (TENANT_NOT_MEMBER), fee and shard, then the cap (VALIDATION: malformed, or below the fee).
     */
    @JvmStatic
    fun buildMemberWithdrawal(input: MemberWithdrawalInput): MemberWithdrawal {
        val tenantId = input.tenantId
        val master = input.master
        if (!HEX64.matches(tenantId)) throw refuse("the tenancy id must be the 64-character hex id of a tenant master")
        if (!DIGITS.matches(input.amount) || BigInteger(input.amount) < BigInteger.ONE) throw refuse("amount must be a positive whole-number string")
        if (master == null || master.child("kind").str() != "varnir.tenant" || master.child("tenantId").str() != tenantId) {
            throw VarnirException(VarnirErrorCode.NOT_FOUND, "$tenantId is not a tenant stream")
        }
        val cfg = master.child("feeConfig").obj()
        val version = cfg.child("version").integral()
        if (cfg == null || version == null || cfg.child("shards").integral() == null) throw refuse("The tenant has no usable fee config.")
        val mode = try {
            signingMode(master)
        } catch (e: IllegalArgumentException) {
            throw refuse(e.message ?: "the tenant's signing mode is malformed")
        }
        if (mode != "membership") {
            throw VarnirException(
                VarnirErrorCode.TENANT_NEEDS_GATEWAY,
                "This tenant signs every operation (signing live): withdraw through the tenant gateway.",
            )
        }
        val parentId = master.child("parentId").str()
        val parent = input.parent
        var parentVersion: BigInteger? = null
        if (parentId != null) {
            val parentCfg = parent.child("feeConfig")
            parentVersion = parentCfg.obj().child("version").integral()
            if (parent == null || parent.child("kind").str() != "varnir.tenant" || parent.child("tenantId").str() != parentId ||
                !jsTruthy(parentCfg) || parentVersion == null
            ) {
                throw VarnirException(VarnirErrorCode.NOT_FOUND, "The sub-tenant's parent master could not be read.")
            }
        }
        membershipProblem(master, input.from, input.senderState, input.now)?.let { throw it }
        val quote: MemberFee
        val index: Int
        try {
            quote = quoteMemberFee(master, parent, "withdrawal", input.amount)
            index = shardIndexFor(input.from, cfg)
        } catch (e: IllegalArgumentException) {
            throw refuse(e.message ?: "the tenant's fee config is malformed")
        }
        val maxFee = input.maxFee
        if (maxFee != null) {
            if (!DIGITS.matches(maxFee)) throw refuse("maxTenantFee must be a whole-number string in the asset's smallest unit")
            if (BigInteger(quote.fee) > BigInteger(maxFee)) {
                throw refuse(
                    "This identity's tenancy now charges a fee of ${quote.fee} on this withdrawal, above the $maxFee agreed. " +
                        "Nothing was signed; review the fee and send again.",
                )
            }
        }
        val shardId = shardStreamId(tenantId, index)

        val tag = JsonObject().put("version", version.toLong())
        if (parentVersion != null) tag.put("parentVersion", parentVersion.toLong())
        if (maxFee != null) tag.put("maxFee", maxFee)

        fun copyOf(o: JsonObject, drop: String? = null): JsonObject {
            val out = JsonObject()
            for (k in o.keys) if (k != drop) out.put(k, o[k]!!)
            return out
        }
        val src = input.tx
        val shard = JsonObject().put("\$stream", shardId)
        // Built anew, never mutating the input. `$expire` goes last (key order is the signed bytes): the
        // reference stamps it at signing, after `$o` is added.
        val tx = JsonObject()
        for (k in src.keys) {
            if (k == "\$expire" || (k == "\$o" && src[k] !is JsonObject)) continue
            when (k) {
                "\$i" -> {
                    val inputs = src.getObject(k)
                    tx.put(k, copyOf(inputs).put("owner", copyOf(inputs.getObject("owner")).put("tenant", tag)))
                }
                "\$o" -> tx.put(k, copyOf(src.getObject(k)).put("tenant", shard))
                "\$r" -> {
                    val r = src[k]
                    val out = if (r is JsonObject) copyOf(r, "tenant") else JsonObject()
                    if (parentId != null) out.put("parent", parentId)
                    tx.put(k, out)
                }
                else -> tx.put(k, src[k]!!)
            }
        }
        // `$o` is added before a new `$r`, as the reference spreads `$o` first and then `$r` for a sub.
        if (src["\$o"] !is JsonObject) tx.put("\$o", JsonObject().put("tenant", shard))
        if (parentId != null && !src.keys.contains("\$r")) tx.put("\$r", JsonObject().put("parent", parentId))
        src["\$expire"]?.let { tx.put("\$expire", it) }

        val total = BigInteger(input.amount).add(BigInteger(quote.fee)).toString()
        return MemberWithdrawal(tx, shardId, TenantQuote(quote.fee, total, quote.base, quote.overlay), parentId ?: tenantId)
    }

    private fun putExtras(target: JsonObject, extras: Map<String, Any>) {
        for ((k, v) in extras) {
            when (v) {
                is String -> target.put(k, v)
                is Boolean -> target.put(k, v)
                else -> throw IllegalArgumentException("extra field '$k' must be a String or Boolean")
            }
        }
    }
}
