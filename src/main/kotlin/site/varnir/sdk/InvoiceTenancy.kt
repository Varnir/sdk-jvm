package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import java.math.BigInteger

/** How an invoice is paid on the ledger. */
enum class PayInvoiceKind(val wire: String) {
    /** No tenancy (`tenantId` null or absent): `$o.invoiceTenant` must NOT be named. */
    HUB("hub"),

    /** A tenancy invoice the ledger pays fee-free (no fee terms): left unnamed. */
    MALFORMED("malformed"),

    /** A tenancy invoice: it names the creator's shard. */
    TENANCY("tenancy"),
}

/** The creator's shard of an invoice's tenancy, and its state as read. */
data class InvoiceShard(val id: String, val state: GsonObject)

/** The refusal [InvoiceTenancy.creatorShard] raises, with the reference's text. */
class InvoiceShardException(message: String) : RuntimeException(message)

/**
 * The tenancy side of paying a ledger invoice (Varnir.CryptoTransfer `payinvoice`, ledgerInvoiceFeeContext): which
 * invoices name a shard, which shard is the creator's, and whether the tenancy can price the payment now. A port of
 * the TypeScript reference's `invoice-tenancy.ts` (itself a copy of minigate's `hold-invoice.ts`), pinned by
 * `pay-invoice-tenancy.json`. Pure apart from the `readStream` callback, which the caller backs with agreed ledger
 * node reads.
 */
object InvoiceTenancy {
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val MAX_SAFE: BigInteger = BigInteger.valueOf(9_007_199_254_740_991L)

    private fun JsonElement?.obj(): GsonObject? = if (this != null && isJsonObject) asJsonObject else null

    private fun JsonElement?.str(): String? =
        if (this != null && isJsonPrimitive && asJsonPrimitive.isString) asString else null

    private fun JsonElement?.integer(): BigInteger? = Invoices.integerOf(this)

    private fun JsonElement?.safeInteger(): BigInteger? = integer()?.takeIf { it.abs() <= MAX_SAFE }

    /**
     * Whether [inv] is a tenancy invoice that must name `$o.invoiceTenant`: hub (`tenantId` null), malformed (not
     * checked: paid fee-free, named or not; left unnamed) or tenancy (the creator's shard).
     */
    @JvmStatic
    fun tenancyOf(inv: GsonObject): PayInvoiceKind {
        val tenantId = inv.get("tenantId")
        if (tenantId != null && tenantId.isJsonNull) return PayInvoiceKind.HUB
        val fees = inv.get("fees").obj()
        val id = tenantId.str()
        if (id == null || !HEX64.matches(id) || fees == null || fees.get("service").obj() == null) return PayInvoiceKind.MALFORMED
        return PayInvoiceKind.TENANCY
    }

    private fun copyFeeConfig(st: GsonObject?, tenantId: String): GsonObject? {
        val copy = st?.get("copy").obj() ?: return null
        return if (copy.get("tenantId").str() == tenantId) copy.get("feeConfig").obj() else null
    }

    private fun isShardOf(st: GsonObject?, tenantId: String, index: Int): Boolean =
        st != null && st.get("kind").str() == "varnir.tenant.shard" && st.get("tenantId").str() == tenantId &&
            st.get("index").integer() == BigInteger.valueOf(index.toLong())

    private fun followCopies(tenantId: String, creator: String, start: Int, readStream: (String) -> GsonObject?): InvoiceShard {
        var index = start
        val tried = ArrayList<Int>()
        while (true) {
            tried.add(index)
            val id = TenantTag.shardStreamId(tenantId, index)
            val st = readStream(id)
            if (!isShardOf(st, tenantId, index)) throw InvoiceShardException("the creator shard is not a shard of the tenancy")
            val fc = copyFeeConfig(st, tenantId) ?: return InvoiceShard(id, st!!)
            val next = try {
                TenantTag.shardIndexFor(creator, fc)
            } catch (_: RuntimeException) {
                // The copy cannot place anyone: the contract reads it as malformed and pays fee-free from any shard.
                return InvoiceShard(id, st!!)
            }
            if (next == index) return InvoiceShard(id, st!!)
            if (tried.contains(next) || tried.size >= 3) {
                throw InvoiceShardException("the tenancy's shard copies disagree on the creator's shard")
            }
            index = next
        }
    }

    /**
     * The creator's shard of the invoice's tenancy, as the contract proves it: the shard whose own copy's fee config
     * places the creator on it. Starts from the master's fee config, then follows the shard's copy (during a reshard
     * the copy may still place the creator elsewhere). The contract never reads the master, so when the master cannot
     * be read, cannot place the creator, or points at a shard the node does not have yet, it starts again from
     * shard 0's copy. A shard without a fee config copy is named as the master places it.
     *
     * @throws InvoiceShardException (or whatever [readStream] throws).
     */
    @JvmStatic
    fun creatorShard(tenantId: String, creator: String, readStream: (String) -> GsonObject?): InvoiceShard {
        val first: RuntimeException
        try {
            val master = readStream(tenantId)
            if (master == null || master.get("kind").str() != "varnir.tenant" || master.get("tenantId").str() != tenantId) {
                throw InvoiceShardException("not the tenant master")
            }
            return followCopies(tenantId, creator, TenantTag.shardIndexFor(creator, master.get("feeConfig").obj()), readStream)
        } catch (e: RuntimeException) {
            first = e
        }
        val start = try {
            val s0 = readStream(TenantTag.shardStreamId(tenantId, 0))
            val fc = if (isShardOf(s0, tenantId, 0)) copyFeeConfig(s0, tenantId) else null
            if (fc == null) throw first
            TenantTag.shardIndexFor(creator, fc)
        } catch (_: RuntimeException) {
            throw first
        }
        return followCopies(tenantId, creator, start, readStream)
    }

    /**
     * Why the contract would refuse a payment of an open invoice priced from shard state [st] as "retry later", or
     * null. Mirrors ledgerInvoiceFeeContext: the copy must be usable (epoch, validUntil, shape), and unless the
     * tenancy is off (suspended, a sub-tenant) it needs an `invoice.service` credit price of 1 to 1,000,000.
     */
    @JvmStatic
    fun unpriceable(st: GsonObject?, tenantId: String, nowMs: Long): String? {
        val copy = st?.get("copy").obj() ?: return "the shard holds no fee config copy yet"
        if (copy.get("epoch").integer() != BigInteger.valueOf(TenantTag.COPY_EPOCH.toLong())) {
            return "the shard's fee config copy is from another contract epoch"
        }
        val validUntil = copy.get("validUntil").safeInteger()
        if (validUntil == null || !(BigInteger.valueOf(nowMs) <= validUntil)) return "the shard's fee config copy has lapsed"
        val fc = copy.get("feeConfig").obj()
        if (copy.get("tenantId").str() != tenantId || copy.get("seq").safeInteger() == null || fc == null ||
            fc.get("version").integer() == null
        ) {
            return "the shard's fee config copy is malformed"
        }
        val suspended = copy.get("suspended")
        val off = suspended == null || !suspended.isJsonPrimitive || !suspended.asJsonPrimitive.isBoolean || suspended.asBoolean
        if (off || copy.get("parentId").str() != null) return null
        val price = copy.get("creditPrices").obj()?.get("invoice.service").integer()
        if (price == null || price < BigInteger.ONE || price > BigInteger.valueOf(1_000_000)) {
            return "the tenancy has no invoice.service credit price"
        }
        return null
    }
}
