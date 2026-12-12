package site.varnir.sdk

import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `payInvoice` end to end against [InvoiceWorld]: agreed-node reads, refusals before signing, the signed bytes and
 * a lost reply. Signing, the node walk and the quorum read are the real code.
 */
class PayInvoiceTest {

    private val key = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val id = Keys.computeIdentity(Signing.publicKeyForPrivateKey(key))
    private val w1 = "a1".repeat(32)
    private val inv = "d4".repeat(32)
    private val merchant = "e5".repeat(32)
    private val transferContract = "088067b4445fe980865ae3c7fcf20564580abe0ca3f08bf123719c4a75611d1f"
    private val usdt = "9b28202c90af764ffa36279857a6d7cd928bb06c"
    private val amount = "2500000"
    private val indexKey = Invoices.indexKey("TRX-NILE", usdt, amount)
    private val future = 4_102_444_800_000L

    private class Env(val id: String, key: String) {
        val world = InvoiceWorld(id)
        val client = VarnirClient(identity = id, privateKey = key, transport = world, nodeReadQuorum = 1).also {
            it.invoiceRegisterRetryDelayMs = 0
        }
    }

    /** An open hub invoice of another identity, listed unreserved on its wallet, and a payer balance. */
    private fun staged(balance: String = "9000000", invoice: Map<String, Any?> = emptyMap()): Env {
        val e = Env(id, key)
        e.world.streams[w1] = e.world.walletDoc(
            w1, mapOf("openInvoices" to linkedMapOf(indexKey to linkedMapOf("invoiceId" to inv, "expires" to future))),
        )
        e.world.streams[inv] = linkedMapOf<String, Any?>(
            "kind" to "varnir.invoice", "state" to "open", "creator" to merchant, "wallet" to w1, "key" to indexKey,
            "network" to "TRX-NILE", "token" to usdt, "amount" to amount, "expires" to future, "tenantId" to null,
        ).also { it.putAll(invoice) }
        e.world.streams[id] = linkedMapOf<String, Any?>(
            "layer2" to mapOf("TRX-NILE" to mapOf(usdt to mapOf("balance" to balance))),
        )
        return e
    }

    private inline fun <reified T : Throwable> fails(block: () -> Unit): T =
        try { block(); error("expected ${T::class.simpleName}") } catch (e: Throwable) {
            if (e is T) e else throw e
        }

    @Test
    fun `signs the payinvoice in the reference key order and returns the umid`() {
        val e = staged()
        val paid = e.client.payInvoice(inv, fixedExpireAt = 1_800_000_000_000L)
        val tx: JsonObject = e.world.sent.single().getAsJsonObject("\$tx")
        assertEquals(listOf("\$namespace", "\$contract", "\$entry", "\$i", "\$o", "\$expire"), tx.keySet().toList())
        assertEquals("payinvoice", tx.get("\$entry").asString)
        assertEquals("$transferContract@1", tx.get("\$contract").asString)
        assertEquals(
            """{"owner":{"${'$'}stream":"$id","network":"TRX-NILE","token":"$usdt","amount":"$amount","invoiceId":"$inv","ref":"$inv"}}""",
            tx.get("\$i").toString(),
        )
        assertEquals(
            """{"invoice":{"${'$'}stream":"$inv"},"wallet":{"${'$'}stream":"$w1"},"to":{"${'$'}stream":"$merchant"}}""",
            tx.get("\$o").toString(),
        )
        assertEquals(1_800_000_000_000L, tx.get("\$expire").asLong)
        assertEquals(listOf(id), e.world.sent[0].getAsJsonObject("\$sigs").keySet().toList())
        assertEquals(VarnirInvoicePayment(inv, e.world.committed.single(), held = false), paid)
    }

    @Test
    fun `refuses before signing`() {
        val cases: List<Triple<String, () -> Env, VarnirErrorCode>> = listOf(
            Triple("absent", { Env(id, key) }, VarnirErrorCode.NOT_FOUND),
            Triple("not an invoice", { staged(invoice = mapOf("kind" to "x")) }, VarnirErrorCode.NOT_FOUND),
            Triple("own invoice", { staged(invoice = mapOf("creator" to id)) }, VarnirErrorCode.VALIDATION),
            Triple("paid", { staged(invoice = mapOf("state" to "paid")) }, VarnirErrorCode.ALREADY_SETTLED),
            Triple("expired", { staged(invoice = mapOf("expires" to 1L)) }, VarnirErrorCode.ALREADY_SETTLED),
            Triple("balance short", { staged(balance = "2499999") }, VarnirErrorCode.INSUFFICIENT_BALANCE),
            Triple("not listed", { staged().also { it.world.streams[w1] = it.world.walletDoc(w1) } }, VarnirErrorCode.ALREADY_SETTLED),
            Triple(
                "reserved",
                { staged().also { it.world.openIndex(w1).let { idx -> @Suppress("UNCHECKED_CAST") (idx[indexKey] as MutableMap<String, Any?>)["reserved"] = mapOf("id" to "h") } } },
                VarnirErrorCode.VALIDATION,
            ),
        )
        for ((name, make, code) in cases) {
            val e = make()
            assertEquals(code, fails<VarnirException> { e.client.payInvoice(inv) }.code, name)
            assertTrue(e.world.sent.isEmpty(), name)
        }
    }

    @Test
    fun `a failed read is retryable and nothing is signed`() {
        val e = staged()
        e.world.unreadable.add(inv)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.client.payInvoice(inv) }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `wants a 64 hex id`() {
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { staged().client.payInvoice("INV123") }.code)
    }

    @Test
    fun `a refusal after a transport failure is already settled only when we paid it`() {
        val e = staged()
        e.world.refusals.add("CryptoTransfer - something refused")
        e.world.refusalsAfterTransportFailure = true
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, fails<VarnirException> { e.client.payInvoice(inv) }.code)

        // The first node did commit the payment: the fresh read says so.
        e.world.refusals.add("CryptoTransfer - something refused")
        e.world.beforeCall = { e.world.streams[inv]!!.also { it["state"] = "paid"; it["paidBy"] = id } }
        assertEquals(VarnirErrorCode.ALREADY_SETTLED, fails<VarnirException> { e.client.payInvoice(inv) }.code)
    }

    @Test
    fun `a commit with no umid is outcome unknown`() {
        val e = staged()
        e.world.noUmid = true
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, fails<VarnirException> { e.client.payInvoice(inv) }.code)
    }
}
