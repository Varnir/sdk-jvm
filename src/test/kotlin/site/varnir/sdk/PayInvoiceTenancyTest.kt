package site.varnir.sdk

import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * `payInvoice` of a TENANCY invoice, and as a tenancy MEMBER, end to end against [InvoiceWorld]: which shard the
 * payment names, which tag it carries, and every refusal before anything is signed (decisions 2026-11-29: Q1 members
 * always pay tagged, Q2 automatic only for the invoice's own tenancy, Q4 no approval step, Q5 live signing refused).
 */
class PayInvoiceTenancyTest {

    private val key = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val id = Keys.computeIdentity(Signing.publicKeyForPrivateKey(key))
    private val ownWire = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(key))
    private val w1 = "a1".repeat(32)
    private val inv = "d4".repeat(32)
    private val merchant = "e5".repeat(32)
    private val tid = "7e".repeat(32) // the invoice's tenancy
    private val ptid = "8f".repeat(32) // the payer's own, other tenancy
    private val usdt = "9b28202c90af764ffa36279857a6d7cd928bb06c"
    private val amount = "2500000"
    private val indexKey = Invoices.indexKey("TRX-NILE", usdt, amount)
    private val future = 4_102_444_800_000L
    private val day = 86_400_000L

    private class Env(val id: String, key: String) {
        val world = InvoiceWorld(id).also { it.gatewayServesStreams = true }
        val client = VarnirClient(identity = id, privateKey = key, transport = world, nodeReadQuorum = 1).also {
            it.invoiceRegisterRetryDelayMs = 0
        }
    }

    private fun fc(): Doc = linkedMapOf(
        "version" to 3, "shards" to 4,
        "rates" to linkedMapOf("transfer" to linkedMapOf("bps" to 10, "flat" to "1000")),
    )

    private fun fcJson(): JsonObject = com.google.gson.Gson().toJsonTree(fc()).asJsonObject

    private fun master(tenantId: String, vararg extra: Pair<String, Any?>): Doc = linkedMapOf<String, Any?>(
        "kind" to "varnir.tenant", "tenantId" to tenantId, "feeConfig" to fc(),
        "signing" to linkedMapOf("mode" to "membership"), "suspended" to false,
    ).also { it.putAll(extra) }

    private fun creatorShard(): String = TenantTag.shardStreamId(tid, TenantTag.shardIndexFor(merchant, fcJson()))

    private fun keyHash() = keyHashHex(ownWire)

    private fun staged(
        balance: String = "9000000",
        invoice: Map<String, Any?> = emptyMap(),
        copy: Map<String, Any?> = emptyMap(),
        policy: Map<String, Any?>? = null,
    ): Env {
        val e = Env(id, key)
        val w = e.world
        w.streams[w1] = w.walletDoc(
            w1, mapOf("openInvoices" to linkedMapOf(indexKey to linkedMapOf("invoiceId" to inv, "expires" to future))),
        )
        w.streams[inv] = linkedMapOf<String, Any?>(
            "kind" to "varnir.invoice", "state" to "open", "creator" to merchant, "wallet" to w1, "key" to indexKey,
            "network" to "TRX-NILE", "token" to usdt, "amount" to amount, "expires" to future, "tenantId" to tid,
            "fees" to linkedMapOf("service" to linkedMapOf("bps" to 100, "min" to "250000", "flat" to "0"), "deposit" to null),
        ).also { it.putAll(invoice) }
        w.streams[tid] = master(tid)
        w.streams[creatorShard()] = linkedMapOf(
            "kind" to "varnir.tenant.shard", "tenantId" to tid, "index" to TenantTag.shardIndexFor(merchant, fcJson()),
            "copy" to linkedMapOf<String, Any?>(
                "epoch" to 1, "validUntil" to future, "tenantId" to tid, "seq" to 1, "feeConfig" to fc(),
                "suspended" to false, "creditPrices" to linkedMapOf("invoice.service" to 5),
            ).also { it.putAll(copy) },
        )
        w.streams[id] = linkedMapOf<String, Any?>(
            "layer2" to mapOf("TRX-NILE" to mapOf(usdt to mapOf("balance" to balance))),
        ).also { if (policy != null) it["restrictions"] = mapOf(keyHash() to mapOf("policy" to policy)) }
        w.streams["$id:stream"] = linkedMapOf(
            "authorities" to listOf(linkedMapOf("public" to ownWire, "stake" to 100, "type" to "secp256k1")),
        )
        return e
    }

    /** Makes the payer a member of [m] (default: the invoice's tenancy). */
    private fun Env.member(m: Doc = master(tid), tm: Map<String, Any?> = emptyMap()) {
        val mid = m["tenantId"] as String
        world.streams[mid] = m
        world.streams.getValue(id)["tm"] = linkedMapOf<String, Any?>(
            "h" to TenantTag.tenantMemberHash(com.google.gson.Gson().toJsonTree(m).asJsonObject, id),
            "issued" to 10, "expires" to System.currentTimeMillis() + 10 * day, "m" to mid,
        ).also { it.putAll(tm) }
    }

    private inline fun <reified T : Throwable> fails(block: () -> Unit): T =
        try { block(); error("expected ${T::class.simpleName}") } catch (e: Throwable) {
            if (e is T) e else throw e
        }

    private fun Env.ownerOf(): JsonObject =
        world.sent.single().getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner")

    private fun Env.outputs(): JsonObject = world.sent.single().getAsJsonObject("\$tx").getAsJsonObject("\$o")

    private fun refuses(code: VarnirErrorCode, e: Env, name: String, vararg call: Any?, block: (Env) -> Unit = { it.client.payInvoice(inv) }) {
        assertEquals(code, fails<VarnirException> { block(e) }.code, name)
        assertTrue(e.world.sent.isEmpty(), "$name: nothing is signed")
    }

    @Test
    fun `a non-member pays a tenancy invoice naming the creator shard`() {
        val e = staged()
        val paid = e.client.payInvoice(inv)
        assertEquals(listOf("invoice", "wallet", "to", "invoiceTenant"), e.outputs().keySet().toList())
        assertEquals(creatorShard(), e.outputs().getAsJsonObject("invoiceTenant").get("\$stream").asString)
        assertFalse(e.ownerOf().has("tenant"))
        assertEquals("250000", paid.serviceFee)
        assertEquals("0", paid.payerFee)
        assertEquals(mapOf("invoice" to creatorShard()), paid.shardIds)
        val label = tid
        assertEquals(EntryNode.order(VarnirNetworks.get().ledgerNodes, label).first(), e.world.firstNodes.last())
    }

    @Test
    fun `a member of the invoice's own tenancy pays tagged, automatically`() {
        val e = staged()
        e.member()
        val paid = e.client.payInvoice(inv)
        val owner = e.ownerOf()
        assertEquals("payinvoice", e.world.sent.single().getAsJsonObject("\$tx").get("\$entry").asString)
        assertEquals(tid, owner.getAsJsonObject("tenant").get("id").asString)
        assertEquals(inv, owner.get("invoiceId").asString)
        assertEquals(inv, owner.get("ref").asString)
        assertEquals(paid.shardIds["payer"], e.outputs().getAsJsonObject("tenant").get("\$stream").asString)
        assertEquals(creatorShard(), e.outputs().getAsJsonObject("invoiceTenant").get("\$stream").asString)
        assertEquals(owner.getAsJsonObject("tenant").get("maxFee").asString, paid.payerFee)
        assertNotEquals("0", paid.payerFee)
    }

    @Test
    fun `a member of another tenancy must name it`() {
        val e = staged()
        e.member(master(ptid))
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.contains("pass tenant"))
        assertTrue(err.message!!.contains("Nothing was signed"))
        assertTrue(e.world.sent.isEmpty())

        val paid = e.client.payInvoice(inv, tenantId = ptid)
        assertEquals(ptid, e.ownerOf().getAsJsonObject("tenant").get("id").asString)
        assertTrue(paid.shardIds.keys.containsAll(listOf("invoice", "payer")))
    }

    @Test
    fun `a member paying a hub invoice is tagged too (Q1)`() {
        val e = staged(invoice = mapOf("tenantId" to null, "fees" to null))
        e.member(master(ptid))
        refuses(VarnirErrorCode.VALIDATION, e, "unnamed")
        val paid = e.client.payInvoice(inv, tenantId = ptid)
        assertFalse(e.outputs().has("invoiceTenant"))
        assertEquals("0", paid.serviceFee)
        assertNotEquals("0", paid.payerFee)
    }

    @Test
    fun `a payer whose tenancy revoked its record pays untagged`() {
        val e = staged()
        e.member(master(tid, "revokedBefore" to 50))
        e.client.payInvoice(inv)
        assertFalse(e.ownerOf().has("tenant"))
    }

    @Test
    fun `refuses before signing - the balance must cover the amount and the fee`() {
        val e = staged(balance = "2500000")
        e.member()
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, err.code)
        assertTrue(err.message!!.contains("tenancy fee"))
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `refuses before signing - a live-signing tenancy`() {
        val e = staged()
        e.member(master(tid, "signing" to linkedMapOf("mode" to "live")))
        refuses(VarnirErrorCode.TENANT_NEEDS_GATEWAY, e, "live")
    }

    @Test
    fun `refuses before signing - a suspended tenancy`() {
        val e = staged()
        e.member(master(ptid, "suspended" to true))
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code)
        assertTrue(err.message!!.contains("Nothing was signed"))
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `refuses before signing, retryable - an unpriceable tenancy`() {
        for ((name, copy) in listOf(
            "no credit price" to mapOf("creditPrices" to linkedMapOf<String, Any?>()),
            "a lapsed copy" to mapOf("validUntil" to 1),
            "another epoch" to mapOf("epoch" to 2),
        )) {
            val e = staged(copy = copy)
            val err = fails<VarnirException> { e.client.payInvoice(inv) }
            assertEquals(VarnirErrorCode.NODE_UNREACHABLE, err.code, name)
            assertTrue(err.message!!.contains("Nothing was signed"), name)
            assertTrue(e.world.sent.isEmpty(), name)
        }
    }

    @Test
    fun `refuses before signing, retryable - the creator shard is unreadable`() {
        val e = staged()
        e.world.unreadable.add(creatorShard())
        refuses(VarnirErrorCode.NODE_UNREACHABLE, e, "unreadable")
    }

    @Test
    fun `refuses before signing - a key over its co-sign limit on a tenancy invoice`() {
        val e = staged(policy = mapOf("coSignOver" to "0"))
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.contains("approval"))
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `refuses before signing - a governed key paying tagged`() {
        val e = staged(policy = mapOf("coSignOver" to "-1"))
        e.member()
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.contains("spending policy"))
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `refuses before signing, retryable - the key is not among the identity's`() {
        val e = staged()
        e.world.streams["$id:stream"] = linkedMapOf("authorities" to emptyList<Any?>())
        refuses(VarnirErrorCode.NODE_UNREACHABLE, e, "unlisted key")
    }

    @Test
    fun `asMember refuse - a member signs nothing, a non-member still pays`() {
        val e = staged()
        e.member()
        val err = fails<VarnirException> { e.client.payInvoice(inv, asMember = PayInvoiceAsMember.REFUSE) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.contains("not available here yet"))
        assertTrue(err.message!!.contains("Nothing was signed"))
        assertTrue(e.world.sent.isEmpty())

        val plain = staged()
        plain.client.payInvoice(inv, asMember = PayInvoiceAsMember.REFUSE)
        assertEquals(1, plain.world.sent.size)
    }

    @Test
    fun `tenantId must be 64 hex`() {
        val e = staged()
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.client.payInvoice(inv, tenantId = "x") }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a malformed tenancy invoice is paid naming no shard`() {
        val e = staged(invoice = mapOf("fees" to null))
        val paid = e.client.payInvoice(inv)
        assertFalse(e.outputs().has("invoiceTenant"))
        assertEquals("0", paid.serviceFee)
    }

    // -- M-B: tag-free fees on, a member's tagged payment is held, not refused ------------------------------------
    // the held-fee decision for policy members; the TypeScript SDK first.

    private val switchData = "${VarnirNetworks.get().contracts.getValue("cryptoTransfer")}:data"

    /** The tag-free switch as every ledger node serves it (Varnir.CryptoTransfer's contract data). */
    private fun Env.tagFree(on: Boolean) {
        world.streams[switchData] = linkedMapOf("data" to linkedMapOf("tenantFeeFromIdentity" to linkedMapOf("enabled" to on)))
    }

    private fun Env.switchReads() = world.reads.count { it == switchData }

    @Test
    fun `M-B - a policy key pays tagged with the switch on, and is refused with it off`() {
        val e = staged(policy = mapOf("coSignOver" to "-1"))
        e.member()
        e.tagFree(false)
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.contains("spending policy"))
        assertTrue(e.world.sent.isEmpty())
        assertTrue(e.switchReads() > 0, "the switch is read before the refusal stands")

        e.tagFree(true)
        val paid = e.client.payInvoice(inv)
        assertEquals(tid, e.ownerOf().getAsJsonObject("tenant").get("id").asString)
        assertEquals(e.ownerOf().getAsJsonObject("tenant").get("maxFee").asString, paid.payerFee)
    }

    @Test
    fun `M-B - a tagged payment over a treasury or co-sign threshold is sent with the switch on`() {
        for (how in listOf("treasury", "cosign")) {
            val e = if (how == "cosign") staged(policy = mapOf("coSignOver" to "1000")) else staged()
            if (how == "treasury") {
                e.world.streams.getValue(id).putAll(mapOf("hasTreasury" to true, "requiresTreasury" to "1000"))
                e.world.streams["$id:stream"] = linkedMapOf(
                    "authorities" to listOf(linkedMapOf("public" to ownWire, "stake" to 0, "type" to "secp256k1")),
                )
            }
            e.member()
            refuses(VarnirErrorCode.VALIDATION, e, "$how, switch off")
            e.tagFree(true)
            e.client.payInvoice(inv)
            assertEquals(tid, e.ownerOf().getAsJsonObject("tenant").get("id").asString, how)
        }
    }

    @Test
    fun `M-B - a switch read that fails is off`() {
        val e = staged(policy = mapOf("coSignOver" to "-1"))
        e.member()
        e.tagFree(true)
        e.world.unreadable.add(switchData)
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertTrue(err.message!!.contains("spending policy"))
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `M-B - an untagged tenancy invoice payment that needs approval stays refused and reads no switch`() {
        val e = staged(policy = mapOf("coSignOver" to "0"))
        e.tagFree(true)
        val err = fails<VarnirException> { e.client.payInvoice(inv) }
        assertTrue(err.message!!.contains("a tenancy invoice"))
        assertTrue(e.world.sent.isEmpty())
        assertEquals(0, e.switchReads())
    }

    @Test
    fun `M-B - the owner key's member payment never reads the switch`() {
        val e = staged()
        e.member()
        e.tagFree(true)
        e.client.payInvoice(inv)
        assertEquals(1, e.world.sent.size)
        assertEquals(0, e.switchReads())
    }

}
