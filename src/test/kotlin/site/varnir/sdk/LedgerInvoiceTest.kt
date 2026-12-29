package site.varnir.sdk

import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Invoices on the ledger: `createInvoice` / `cancelInvoice` / `registerInvoice`, ported case for case from the
 * Python SDK's `tests/test_ledger_invoices.py`.
 *
 * The ledger, the gateways and the scanner are faked at the SDK's transport seams by [InvoiceWorld] (see its
 * header for what makes it faithful); signing, the node walk and the quorum read are the real code.
 */
class LedgerInvoiceTest {

    private val key = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val id = Keys.computeIdentity(Signing.publicKeyForPrivateKey(key))
    private val w1 = "a1".repeat(32)
    private val w2 = "b2".repeat(32)
    private val w3 = "c3".repeat(32)
    private val invoicesContract = "6957783681f591c5c85421bc778c483d9ffbdfb6cd4e8150adf3f61a0606a32e"
    private val usdt = "9b28202c90af764ffa36279857a6d7cd928bb06c"
    private val foreign = "f0".repeat(32)
    private val inv = "d4".repeat(32)

    private class Env(
        val id: String, key: String, config: NetworkConfig? = null, fallback: Boolean = false, quorum: Int = 1,
        allowSingle: Boolean = false,
    ) {
        val world = InvoiceWorld(id, config ?: VarnirNetworks.get())
        val client = VarnirClient(
            identity = id, privateKey = key, transport = world, config = config,
            nodeReadQuorum = quorum, nodeReadGatewayFallback = fallback, allowSingleNodeInvoiceReads = allowSingle,
        ).also {
            it.invoiceRegisterRetryDelayMs = 0
            it.invoiceClaimReadDelaysMs = listOf(0, 0, 0, 0, 0)
        }
    }

    private fun env(config: NetworkConfig? = null, fallback: Boolean = false, quorum: Int = 1, allowSingle: Boolean = false) =
        Env(id, key, config, fallback, quorum, allowSingle)

    /** A config whose invoices contract is NOT the known testnet's, whatever it is called. */
    private fun customConfig(name: String = "testnet", nodes: Int = 4): NetworkConfig {
        val base = VarnirNetworks.get()
        return base.copy(
            name = name,
            ledgerNodes = base.ledgerNodes.take(nodes),
            contracts = base.contracts + ("invoices" to "ab".repeat(32)),
        )
    }

    private fun now() = System.currentTimeMillis()

    // -- the world --------------------------------------------------------------------------------------------

    private fun Env.list(vararg ids: String) {
        world.listed.clear()
        for (w in ids) world.listed.add(ListedWallet(w, "TRX-NILE", "addr-${w.take(2)}", "standard"))
    }

    private fun Env.stream(wid: String, extra: Map<String, Any?> = emptyMap()) {
        world.streams[wid] = world.walletDoc(wid, extra)
    }

    /** The account's one wallet W1, listed and readable. */
    private fun Env.oneWallet() {
        list(w1)
        stream(w1)
    }

    private fun Env.open(wid: String, vararg amounts: String, expires: Long? = null) {
        val exp = expires ?: (now() + 3_600_000)
        world.streams[wid] = world.walletDoc(
            wid,
            mapOf("openInvoices" to amounts.associate { Invoices.indexKey("TRX-NILE", "#native", it) to linkedMapOf("invoiceId" to "i$it", "expires" to exp) }),
        )
    }

    /** The wallet read before signing was stale: from the first create on, the ledger has [amount] open on [wid]. */
    private fun Env.staleTaken(wid: String, amount: String) {
        world.beforeCall = {
            world.streams.getValue(wid)
            world.openIndex(wid)[Invoices.indexKey("TRX-NILE", "#native", amount)] =
                linkedMapOf("invoiceId" to "i$amount", "expires" to now() + 3_600_000)
        }
    }

    private fun Env.tx(i: Int = -1): JsonObject = world.sent[if (i < 0) world.sent.size + i else i].getAsJsonObject("\$tx")

    private fun JsonObject.invoice(): JsonObject = getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("invoice")

    private fun JsonObject.wallet(): String = getAsJsonObject("\$o").getAsJsonObject("wallet").get("\$stream").asString

    private fun Env.walletsSent() = world.sent.indices.map { tx(it).wallet() }

    private fun Env.amountsSent() = world.sent.indices.map { tx(it).invoice().get("amount").asString }

    private fun Env.openIndex(wid: String) = world.openIndex(wid)

    private fun Env.invoiceId(umid: String) = Invoices.idOf(umid)

    /** The umid of the [n]th transaction the fake ledger committed (1-based): sha256 of its `$tx` bytes. */
    private fun Env.umid(n: Int) = world.committed[n - 1]

    private fun Env.create(
        amount: String = "1",
        name: String = "x",
        chain: String? = "niles",
        onAmountTaken: String = "refuse",
        fixedExpireAt: Long? = null,
        walletId: String? = null,
        newWallet: Boolean = false,
        expiresAt: Long? = null,
        expiresIn: Long? = null,
        reference: String? = null,
        currency: String = "native",
        description: String? = null,
        callbackUrl: String? = null,
    ) = client.createInvoice(
        name = name, amount = amount, chain = chain, walletId = walletId, currency = currency, newWallet = newWallet,
        expiresAt = expiresAt, expiresIn = expiresIn, onAmountTaken = onAmountTaken, description = description,
        reference = reference, callbackUrl = callbackUrl, fixedExpireAt = fixedExpireAt,
    )

    private inline fun <reified T : Throwable> fails(block: () -> Unit): T = assertFailsWith<T> { block() }

    // -- the happy path ---------------------------------------------------------------------------------------

    @Test
    fun `the testnet config names the invoices contract`() {
        assertEquals(invoicesContract, VarnirNetworks.get().contract("invoices"))
    }

    @Test
    fun `reuses the accounts wallet and signs the ledger create`() {
        val e = env()
        e.oneWallet()
        e.world.apiResponse = """{"id":"x","url":"/pay/abc"}"""
        val before = now()

        val invoice = e.create(
            amount = "25.5", name = "Order 1042", reference = "order-1042", description = "Two coffees",
            callbackUrl = "https://shop.example/hook",
        )

        assertEquals(emptyList(), e.world.claimed, "an existing wallet is reused, none is reserved")
        assertEquals(1, e.world.sent.size)
        val tx = e.tx()
        assertEquals(listOf("\$namespace", "\$contract", "\$entry", "\$i", "\$o", "\$expire"), tx.keySet().toList())
        assertEquals("$invoicesContract@1", tx.get("\$contract").asString)
        assertEquals("create", tx.get("\$entry").asString)
        val owner = tx.getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals(id, owner.get("\$stream").asString)
        val invIn = tx.invoice()
        assertEquals(listOf("network", "token", "amount", "expires"), invIn.keySet().toList())
        assertEquals(listOf("TRX-NILE", "#native", "25500000"), listOf("network", "token", "amount").map { invIn.get(it).asString })
        val expires = invIn.get("expires").asLong
        assertTrue(before + 29 * 86_400_000L < expires && expires <= before + 30 * 86_400_000L)
        assertEquals(w1, tx.wallet())
        assertEquals(listOf(id), e.world.sent[0].getAsJsonObject("\$sigs").keySet().toList(), "\$sigs is keyed by the stream id")

        // The signature verifies over the exact canonical bytes of the transaction as sent.
        val canonical = Transactions.canonical(
            Invoices.createTx(
                invoicesContract, id, w1, "TRX-NILE", "#native", "25500000", expires, "varnir", tx.get("\$expire").asLong,
            ),
        )
        assertTrue(e.world.sentBodies[0].contains("\"\$tx\":$canonical"), "the sent bytes are the builder's bytes")
        assertTrue(
            Signing.verifyPayload(
                canonical, e.world.sent[0].getAsJsonObject("\$sigs").get(id).asString, Signing.publicKeyForPrivateKey(key),
            ),
        )

        // The display copy: only what the ledger does not hold.
        assertEquals(1, e.world.api.size)
        assertEquals("POST", e.world.api[0].method)
        assertEquals("/api/invoices", e.world.api[0].path)
        assertTrue(e.world.api[0].headers.containsAll(listOf("X-Varnir-Api-Key", "X-Varnir-Timestamp", "X-Varnir-Signature")))
        assertEquals(
            """{"owner":"$id","ledgerInvoiceId":"${Invoices.idOf(e.umid(1))}","name":"Order 1042","description":"Two coffees",""" +
                """"reference":"order-1042","callbackUrl":"https://shop.example/hook"}""",
            e.world.api[0].body.toString(),
        )
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals("https://scanner.varnir.site/pay/abc", invoice.url)
        assertEquals("/pay/abc", invoice.path)
        assertEquals(Triple("addr-a1", "niles", "#native"), Triple(invoice.address, invoice.chain, invoice.token))
        assertEquals(Triple("25.5", "25500000", false), Triple(invoice.amount, invoice.rawAmount, invoice.amountAdjusted))
        assertEquals(w1, invoice.walletId)
        assertEquals(e.umid(1), invoice.umid)
        assertTrue(invoice.registered)
        assertEquals(listOf(w1), invoice.wallets?.map { it.id })
    }

    @Test
    fun `a token is found by symbol and scaled at its decimals`() {
        val e = env()
        e.oneWallet()
        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(usdt to mapOf("symbol" to "USDT", "decimals" to 6)),
            "SEP" to mapOf("1c7d" to mapOf("symbol" to "USDT", "decimals" to 6)),
        )
        val invoice = e.create(amount = "2.5", currency = "usdt")
        assertEquals(usdt, e.tx().invoice().get("token").asString)
        assertEquals("2500000", e.tx().invoice().get("amount").asString)
        assertEquals(usdt, invoice.token)
    }

    @Test
    fun `an ambiguous or unknown symbol is refused before anything is signed`() {
        val e = env()
        val err = fails<VarnirException> { e.create(currency = "USDT") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())

        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(
                "aa".repeat(20) to mapOf("symbol" to "USDT", "decimals" to 6),
                "bb".repeat(20) to mapOf("symbol" to "USDT", "decimals" to 6),
            ),
        )
        assertContains(fails<VarnirException> { e.create(currency = "USDT") }.message!!, "ambiguous")
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `an explicit wallet is read from the ledger and must be the accounts`() {
        val e = env()
        e.stream(w2, mapOf("owner" to "f".repeat(64)))
        val err = fails<VarnirException> { e.create(chain = null, walletId = w2) }
        assertEquals(VarnirErrorCode.NOT_OWNER, err.code)
        assertTrue(e.world.sent.isEmpty())

        e.stream(w2)
        val invoice = e.create(chain = null, walletId = w2)
        assertEquals("niles", invoice.chain)
        assertEquals(w2, e.tx().wallet())
    }

    @Test
    fun `with no wallet one is claimed once and then reused`() {
        val e = env()
        e.create()
        assertEquals(listOf("niles"), e.world.claimed)
        assertEquals(w3, e.tx().wallet())
    }

    @Test
    fun `newWallet always claims`() {
        val e = env()
        e.oneWallet()
        e.create(newWallet = true)
        assertEquals(listOf("niles"), e.world.claimed)
    }

    // -- the same amount twice --------------------------------------------------------------------------------

    @Test
    fun `a taken amount moves to the next free one and says so`() {
        val e = env()
        e.list(w1)
        e.open(w1, "1000000", "1000001")
        val invoice = e.create(onAmountTaken = "next_free")
        assertEquals("1000002", e.tx().invoice().get("amount").asString)
        assertEquals(Triple("1.000002", "1000002", true), Triple(invoice.amount, invoice.rawAmount, invoice.amountAdjusted))
    }

    @Test
    fun `a taken amount is declined by default`() {
        val e = env()
        e.list(w1)
        e.open(w1, "1000000")
        val err = fails<VarnirException> { e.create() }
        assertEquals("1000001", err.nextFreeAmount)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `an expired entry does not clash`() {
        val e = env()
        e.list(w1)
        e.open(w1, "1000000", expires = now() - 1)
        val invoice = e.create()
        assertEquals("1000000", invoice.rawAmount)
        assertFalse(invoice.amountAdjusted)
    }

    @Test
    fun `refuse mode throws with the free amount and signs nothing`() {
        val e = env()
        e.list(w1)
        e.open(w1, "1000000")
        val err = fails<VarnirException> { e.create(onAmountTaken = "refuse") }
        assertEquals("1000001", err.nextFreeAmount)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a clash the ledger names is followed`() {
        // The wallet read was stale: the ledger refuses and names the free amount.
        val e = env()
        e.oneWallet()
        e.staleTaken(w1, "1000000")
        e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: an open invoice on this wallet already asks for 1000000")
        val invoice = e.create(onAmountTaken = "next_free")
        assertEquals(listOf("1000000", "1000001"), e.amountsSent())
        assertTrue(invoice.amountAdjusted)
        assertEquals("1000001", invoice.rawAmount)
    }

    @Test
    fun `the ledgers clash in refuse mode is thrown as it came`() {
        val e = env()
        e.oneWallet()
        e.staleTaken(w1, "1000000")
        e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
        val err = fails<VarnirException> { e.create(onAmountTaken = "refuse") }
        assertEquals("1000001", err.nextFreeAmount)
        assertEquals(1, e.world.sent.size)
    }

    // -- other refusals ---------------------------------------------------------------------------------------

    @Test
    fun `a full wallet moves to the next then claims one`() {
        val e = env()
        e.list(w1, w2)
        e.stream(w1)
        e.stream(w2)
        val full = "Invoices - INVOICE_WALLET_FULL: this wallet already has 20 open invoices; use another wallet, or cancel one"
        e.world.refusals.addAll(listOf(full, full))
        val invoice = e.create()
        assertEquals(listOf(w1, w2, w3), e.walletsSent())
        assertEquals(listOf("niles"), e.world.claimed)
        assertEquals(w3, invoice.walletId)
    }

    @Test
    fun `a full explicit wallet is an error not a new wallet`() {
        val e = env()
        e.stream(w1)
        e.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x")
        val err = fails<VarnirException> { e.create(chain = null, walletId = w1) }
        assertContains(err.message!!, "INVOICE_WALLET_FULL")
        assertEquals(emptyList(), e.world.claimed)
    }

    @Test
    fun `a wallet that cannot take invoices is skipped without a request`() {
        val e = env()
        e.list(w1, w2)
        e.stream(w1, mapOf("retired" to true))
        e.stream(w2, mapOf("depositFeeRule" to mapOf("tenantId" to "t")))
        e.create()
        assertEquals(listOf(w3), e.walletsSent())
    }

    @Test
    fun `a tenancy member refused by the ledger is never sent to a gateway`() {
        val e = env()
        e.oneWallet()
        e.world.refusals.add(
            "Invoices - this identity belongs to a tenancy: its invoices belong to that tenancy and carry its fees, " +
                "so create them through the tenancy's gateway.",
        )
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code)
        assertTrue(err.message!!.startsWith("The ledger counts this identity as a tenancy member"), err.message)
        assertFalse("prepare-invoice" in err.message!!)
        assertTrue(e.world.api.isEmpty())
    }

    @Test
    fun `a refusal for want of a live tenancy key says member-signed invoices are not allowed`() {
        val e = env()
        e.oneWallet()
        e.world.refusals.add("Invoices - a tenancy invoice needs a live tenancy key's signature on the shard (\$i.tenant): create it through the tenancy's gateway, or, if the tenancy allows member-signed invoices, name the shard in \$o.tenant")
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code)
        assertTrue(err.message!!.startsWith("This identity belongs to a tenancy that does not allow member-signed invoices"), err.message)
    }

    @Test
    fun `a non-owner key is NOT_OWNER`() {
        val e = env()
        e.oneWallet()
        e.world.refusals.add("Invoices - only the identity's own owner key may create an invoice")
        assertEquals(VarnirErrorCode.NOT_OWNER, fails<VarnirException> { e.create() }.code)
    }

    @Test
    fun `no invoices contract configured points at the scanner fallback`() {
        val cfg = VarnirNetworks.get()
        val e = env(cfg.copy(contracts = cfg.contracts - "invoices"))
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertContains(err.message!!, "createScannerInvoice")
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `bad input is refused before any request`() {
        val now = now()
        val cases: List<(Env) -> Unit> = listOf(
            { it.create(name = "") },
            { it.create(chain = null) },
            { it.create(amount = "0") },
            { it.create(amount = "1.0000001") },
            { it.create(expiresIn = -5) },
            { it.create(expiresIn = 91 * 86400) },
            { it.create(expiresIn = 5, expiresAt = 1) },
            { it.create(onAmountTaken = "pick") },
        )
        for ((n, case) in cases.withIndex()) {
            val e = env()
            val err = fails<VarnirException> { case(e) }
            assertEquals(VarnirErrorCode.VALIDATION, err.code, "case $n")
            assertTrue(e.world.sent.isEmpty() && e.world.api.isEmpty() && e.world.reads.isEmpty(), "case $n sent something")
        }
        assertTrue(now > 0)
    }

    @Test
    fun `expiresIn sets the invoices expiry`() {
        val e = env()
        e.oneWallet()
        val at = now()
        val invoice = e.create(expiresIn = 3600)
        assertTrue(kotlin.math.abs(invoice.expiresAt!! - (at + 3_600_000)) < 5_000)
        assertEquals(invoice.expiresAt, e.tx().invoice().get("expires").asLong)
    }

    // -- the display copy -------------------------------------------------------------------------------------

    @Test
    fun `a refused registration still returns the invoice that exists`() {
        val e = env()
        e.oneWallet()
        e.world.apiRefusals.add("This reference id is already in use by another invoice.")
        val invoice = e.create(reference = "dup")
        assertEquals(1, e.world.sent.size)
        assertFalse(invoice.registered)
        assertContains(invoice.registrationError!!, "already in use")
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        // Fix the reference and register again: the ledger invoice is not created twice.
        val shown = e.client.registerInvoice(invoice.id, "x", reference = "other")
        assertEquals(1, e.world.sent.size)
        assertEquals(invoice.id, e.world.api.last().body.get("ledgerInvoiceId").asString)
        assertEquals("/pay/x", shown.path)
    }

    @Test
    fun `registration waits for the scanner to see the invoice`() {
        val e = env()
        e.oneWallet()
        e.world.apiRefusals.addAll(
            listOf(
                "No such invoice on the ledger. If you have just created it, it may not have reached every node yet; try again.",
                "The ledger could not be read just now; try again.",
            ),
        )
        val invoice = e.create()
        assertTrue(invoice.registered)
        assertEquals(1, e.world.api.size)
        assertEquals(1, e.world.sent.size)
    }

    // -- cancel -----------------------------------------------------------------------------------------------

    private fun invoiceDoc(extra: Map<String, Any?> = emptyMap()): Doc =
        linkedMapOf<String, Any?>("kind" to "varnir.invoice", "state" to "open", "creator" to id, "wallet" to w1).also { it.putAll(extra) }

    @Test
    fun `cancel builds and signs the ledger cancel`() {
        val e = env()
        e.world.streams[inv] = invoiceDoc()
        val result = e.client.cancelInvoice(inv)
        val tx = e.tx()
        assertEquals(listOf("\$namespace", "\$contract", "\$entry", "\$i", "\$o", "\$expire"), tx.keySet().toList())
        assertEquals("cancel", tx.get("\$entry").asString)
        assertEquals("$invoicesContract@1", tx.get("\$contract").asString)
        assertEquals("""{"owner":{"${'$'}stream":"$id"}}""", tx.get("\$i").toString())
        assertEquals("""{"invoice":{"${'$'}stream":"$inv"},"wallet":{"${'$'}stream":"$w1"}}""", tx.get("\$o").toString())
        assertEquals(listOf(id), e.world.sent[0].getAsJsonObject("\$sigs").keySet().toList())
        assertEquals(VarnirInvoiceCancel(inv, e.umid(1)), result)
        assertTrue(e.world.api.isEmpty())
    }

    @Test
    fun `cancel refuses before signing`() {
        val cases: List<Pair<Doc?, VarnirErrorCode>> = listOf(
            null to VarnirErrorCode.NOT_FOUND,
            linkedMapOf<String, Any?>("kind" to "varnir.wallet") to VarnirErrorCode.NOT_FOUND,
            invoiceDoc(mapOf("creator" to "f".repeat(64))) to VarnirErrorCode.NOT_OWNER,
            invoiceDoc(mapOf("state" to "paid")) to VarnirErrorCode.ALREADY_SETTLED,
            invoiceDoc(mapOf("state" to "cancelled")) to VarnirErrorCode.ALREADY_SETTLED,
        )
        for ((n, c) in cases.withIndex()) {
            val e = env()
            c.first?.let { e.world.streams[inv] = it }
            val err = fails<VarnirException> { e.client.cancelInvoice(inv) }
            assertEquals(c.second, err.code, "case $n")
            assertTrue(e.world.sent.isEmpty(), "case $n")
        }
    }

    @Test
    fun `cancel wants a 64 hex id`() {
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { env().client.cancelInvoice("INV123") }.code)
    }

    // -- retry safety (H1, H2) --------------------------------------------------------------------------------

    /** One wallet, and a retry token two minutes ahead. */
    private fun Env.retryEnv(): Long {
        oneWallet()
        return now() + 120_000
    }

    @Test
    fun `a retry after a lost reply returns the committed invoice`() {
        for (mode in listOf("refuse", "next_free")) {
            val e = env()
            val fixed = e.retryEnv()
            e.world.loseReply = 1
            val first = fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = mode) }
            assertEquals(VarnirErrorCode.NODE_UNREACHABLE, first.code)
            assertEquals(1, e.world.sent.size)
            // The fake wallet now records the commit, as the ledger does.
            assertEquals(1, e.openIndex(w1).size)

            val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = mode)
            assertEquals(1, e.world.sent.size, "no second create was signed")
            assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
            assertEquals("1000000", invoice.rawAmount)
            assertFalse(invoice.amountAdjusted)
            assertEquals(invoice.id, e.world.api.last().body.get("ledgerInvoiceId").asString, "the display copy is registered on the retry")
        }
    }

    @Test
    fun `without a fixed expiry a same-amount call is a clash not a match`() {
        val e = env()
        e.retryEnv()
        e.create()
        val err = fails<VarnirException> { e.create() }
        assertEquals("1000001", err.nextFreeAmount)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `a different invoice at the amount is never taken for the retry`() {
        val e = env()
        val fixed = e.retryEnv()
        e.create(expiresIn = 3600)
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertEquals("1000001", err.nextFreeAmount)
    }

    @Test
    fun `a refusal after a transport failure is an unknown outcome not a resign`() {
        for (message in listOf(
            "Invoices - INVOICE_AMOUNT_TAKEN 1000001: x",
            "Invoices - INVOICE_WALLET_FULL: x",
            "Invoices - the wallet cannot take an invoice: the wallet is retired",
        )) {
            for (mode in listOf("refuse", "next_free")) {
                val e = env()
                e.list(w1, w2)
                e.stream(w1)
                e.stream(w2)
                e.world.refusals.add(message)
                e.world.refusalsAfterTransportFailure = true
                val err = fails<VarnirException> { e.create(onAmountTaken = mode) }
                assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code, "$message / $mode")
                assertEquals(1, e.world.sent.size, "nothing was signed again, no other wallet was tried")
            }
        }
    }

    @Test
    fun `a refusal after a transport failure finds our own commit`() {
        // The earlier node committed; the next node refused the duplicate as a clash.
        val e = env()
        val fixed = e.retryEnv()
        e.world.beforeCall = { tx ->
            // What the first node did before its reply was lost: the invoice committed (umid-9).
            val invIn = tx.invoice()
            val iid = Invoices.idOf("umid-9")
            e.world.streams.getValue(w1)["openInvoices"] = linkedMapOf<String, Any?>(
                Invoices.indexKey(invIn.get("network").asString, invIn.get("token").asString, invIn.get("amount").asString) to
                    linkedMapOf("invoiceId" to iid, "expires" to invIn.get("expires").asLong),
            )
            e.world.streams[iid] = linkedMapOf(
                "kind" to "varnir.invoice", "state" to "open", "creator" to id, "wallet" to w1, "umid" to "umid-9",
                "network" to invIn.get("network").asString, "token" to invIn.get("token").asString,
                "amount" to invIn.get("amount").asString, "expires" to invIn.get("expires").asLong,
            )
            e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
            e.world.refusalsAfterTransportFailure = true
        }
        val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = "next_free")
        assertEquals(Invoices.idOf("umid-9"), invoice.id)
        assertFalse(invoice.amountAdjusted)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `a clean clash is still followed when no node failed`() {
        val e = env()
        e.oneWallet()
        e.staleTaken(w1, "1000000")
        e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
        val invoice = e.create(onAmountTaken = "next_free")
        assertEquals("1000001", invoice.rawAmount)
        assertEquals(2, e.world.sent.size)
    }

    @Test
    fun `a committed create with no umid is an unknown outcome`() {
        val e = env()
        e.oneWallet()
        e.world.noUmid = true
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertTrue(e.world.api.isEmpty())
    }

    // -- wallets: lazy reads and the contract's own checks ----------------------------------------------------

    @Test
    fun `wallet state is read one wallet at a time`() {
        val e = env()
        e.list(w1, w2, w3)
        for (w in listOf(w1, w2, w3)) e.stream(w)
        e.create()
        assertFalse(w2 in e.world.reads)
        assertFalse(w3 in e.world.reads)
    }

    @Test
    fun `a present field counts even when null as the contract reads it`() {
        val e = env()
        e.list(w1, w2)
        e.stream(w1, mapOf("retired" to null))
        e.stream(w2, mapOf("depositFeeRule" to null)) // null is allowed here, as in the contract
        e.create()
        assertEquals(w2, e.tx().wallet())
    }

    @Test
    fun `other unusable wallets are skipped`() {
        val extras: List<Map<String, Any?>> = listOf(
            mapOf("role" to "gas"), mapOf("type" to "utxo"), mapOf("utxoBook" to emptyMap<String, Any?>()),
            mapOf("signed" to 1), mapOf("mpcProtocol" to "mpc2"),
        )
        for (extra in extras) {
            val e = env()
            e.list(w1, w2)
            e.stream(w1, extra)
            e.stream(w2)
            e.create()
            assertEquals(w2, e.tx().wallet(), "$extra")
        }
    }

    @Test
    fun `a ledger lifecycle refusal on the reuse path tries the next wallet`() {
        val e = env()
        e.list(w1, w2)
        e.stream(w1)
        e.stream(w2)
        e.world.refusals.add(
            "Invoices - the wallet cannot take an invoice: the Advanced wallet has no canary signature or signed DiffConsensus proof yet",
        )
        val invoice = e.create()
        assertEquals(w2, invoice.walletId)
        assertEquals(2, e.world.sent.size)
    }

    // -- registration, legacy calls, transport ----------------------------------------------------------------

    @Test
    fun `registration waits for a new wallet and the creating transaction`() {
        for (lag in listOf(
            "The invoice's wallet is not one of this identity's wallets here.",
            "The transaction that created that stream is not on the ledger.",
        )) {
            val e = env()
            e.world.apiRefusals.addAll(listOf(lag, lag))
            val invoice = e.create()
            assertTrue(invoice.registered, lag)
            assertEquals(1, e.world.sent.size)
        }
    }

    @Test
    @Suppress("DEPRECATION_ERROR")
    fun `the old walletIds call gets a friendly error`() {
        val e = env()
        val err = fails<VarnirException> { e.client.createInvoice(listOf("W"), "x", "1") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertContains(err.message!!, "createScannerInvoice")
        val err2 = fails<VarnirException> { e.client.createInvoice(NewInvoiceWallets(listOf("niles")), "x", "1") }
        assertContains(err2.message!!, "createScannerInvoice")
    }

    @Test
    fun `a 200 with a non-JSON body is a VarnirException`() {
        val e = env()
        e.world.apiResponse = "<html>oops</html>"
        fails<VarnirException> { e.client.registerInvoice("a".repeat(64), "x") }
    }

    // -- re-review probes P1 to P5 ----------------------------------------------------------------------------

    private fun Env.foreignOpen(wid: String, amount: String, expires: Long? = null) {
        val exp = expires ?: (now() + 3_600_000)
        world.streams.getOrPut(wid) { world.walletDoc(wid) }
        openIndex(wid)[Invoices.indexKey("TRX-NILE", "#native", amount)] = linkedMapOf("invoiceId" to foreign + amount, "expires" to exp)
        world.streams[foreign + amount] = linkedMapOf(
            "kind" to "varnir.invoice", "state" to "open", "creator" to "e".repeat(64), "wallet" to wid,
            "network" to "TRX-NILE", "token" to "#native", "amount" to amount, "expires" to exp,
        )
    }

    @Test
    fun `p1 a retry finds our invoice at an adjusted amount`() {
        val e = env()
        val fixed = e.retryEnv()
        e.foreignOpen(w1, "1000000")
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        assertEquals("1000001", e.tx().invoice().get("amount").asString)
        val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = "next_free")
        assertEquals(1, e.world.sent.size, "no second invoice at 1000002")
        assertEquals("1000001", invoice.rawAmount)
        assertTrue(invoice.amountAdjusted)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
    }

    @Test
    fun `p2 two unrelated calls with the same expiry never share an invoice`() {
        val e = env()
        e.retryEnv()
        val at = now() + 3_600_000
        val alice = e.create(name = "alice", expiresAt = at)
        val err = fails<VarnirException> { e.create(name = "bob", expiresAt = at) }
        assertEquals("1000001", err.nextFreeAmount)
        assertEquals(listOf("alice"), e.world.api.map { it.body.get("name").asString })
        assertEquals(e.world.api[0].body.get("ledgerInvoiceId").asString, alice.id)
        // Even in next_free mode bob gets his own invoice at the next amount.
        val bob = e.create(name = "bob", expiresAt = at, onAmountTaken = "next_free")
        assertNotEquals(alice.id, bob.id)
        assertEquals("1000001", bob.rawAmount)
    }

    @Test
    fun `a matching-looking invoice with other terms is not ours`() {
        val changes: List<Map<String, Any?>> = listOf(
            mapOf("creator" to "e".repeat(64)), mapOf("state" to "paid"), mapOf("state" to "cancelled"),
            mapOf("wallet" to w2), mapOf("expires" to 5L),
        )
        for (change in changes) {
            val e = env()
            val fixed = e.retryEnv()
            e.create(fixedExpireAt = fixed)
            val iid = Invoices.idOf(e.umid(1))
            e.world.streams.getValue(iid).putAll(change)
            val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            assertEquals("1000001", err.nextFreeAmount, "$change")
            assertEquals(1, e.world.sent.size, "$change")
        }
    }

    @Test
    fun `the amount limit is 30 digits`() {
        val e = env()
        e.oneWallet()
        e.create(amount = "9".repeat(24)) // 30 digits raw
        val err = fails<VarnirException> { e.create(amount = "1" + "0".repeat(24)) } // 31 digits raw
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `p4 any refusal after a transport failure is unknown without our commit`() {
        for (message in listOf("Transaction Exists", "Stream position stale", "Invoices - something else entirely")) {
            val e = env()
            val fixed = e.retryEnv()
            e.world.refusals.add(message)
            e.world.refusalsAfterTransportFailure = true
            val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code, message)
            assertEquals(1, e.world.sent.size)
        }
    }

    @Test
    fun `p4 any refusal after a transport failure returns our commit when it is there`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.commitThen = "Transaction Exists"
        e.world.commitThenAfter = true
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `p4 without the retry token there is no lookup only unknown`() {
        val e = env()
        e.retryEnv()
        e.world.commitThen = "Transaction Exists"
        e.world.commitThenAfter = true
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `p3 a clean clash on a retry is checked against a fresh read`() {
        // The wallet read before signing was stale; the ledger says taken because of our own commit.
        for (mode in listOf("refuse", "next_free")) {
            val e = env()
            val fixed = e.retryEnv()
            e.world.commitThen = "Invoices - INVOICE_AMOUNT_TAKEN 1000001: x"
            val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = mode)
            assertEquals(1, e.world.sent.size)
            assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
            assertFalse(invoice.amountAdjusted)
        }
    }

    @Test
    fun `p3 a clean clash on a retry with an unreadable wallet is unknown`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.beforeCall = {
            e.world.unreadable.add(w1)
            e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
        }
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
    }

    @Test
    fun `a retry that cannot read the wallet signs nothing`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.unreadable.add(w1)
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `p5 a retry is refused together with newWallet`() {
        val e = env()
        val err = fails<VarnirException> { e.create(newWallet = true, fixedExpireAt = now() + 60_000) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())
        assertTrue(e.world.claimed.isEmpty())
    }

    @Test
    fun `p5 a retry whose first wallet is now full still finds its invoice`() {
        val e = env()
        val fixed = e.retryEnv()
        e.list(w1, w2)
        e.stream(w2)
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        val far = now() + 3_600_000
        for (n in 0 until 19) e.openIndex(w1)["niles:#native:$n"] = linkedMapOf("invoiceId" to "i$n", "expires" to far)
        e.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x") // a create at W1 would now be refused clean
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(1, e.world.sent.size)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
    }

    @Test
    fun `p5 a retry finds the invoice on a later wallet`() {
        val e = env()
        val fixed = e.retryEnv()
        e.list(w1, w2)
        e.stream(w2)
        e.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x")
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertEquals(listOf(w1, w2), e.walletsSent())
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(2, e.world.sent.size)
        assertEquals(w2, invoice.walletId)
    }

    @Test
    fun `cancel after a transport failure is done or unknown`() {
        val e = env()
        e.world.streams[inv] = invoiceDoc()
        e.world.refusals.add("Invoices - this invoice is cancelled, not open")
        e.world.refusalsAfterTransportFailure = true
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)

        // The first node did commit the cancel: the fresh read says so.
        e.world.refusals.add("Invoices - this invoice is cancelled, not open")
        e.world.beforeCall = { e.world.streams[inv] = invoiceDoc(mapOf("state" to "cancelled", "closedUmid" to "umid-c")) }
        val done = e.client.cancelInvoice(inv)
        assertEquals(VarnirInvoiceCancel(inv, "umid-c"), done)
    }

    // -- final-check scenarios (one simple rule: scan all open entries) ---------------------------------------

    @Test
    fun `r1 a neighbour freed before the retry does not hide our invoice`() {
        val e = env()
        val fixed = e.retryEnv()
        e.foreignOpen(w1, "1000000")
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        // The foreign invoice below ours is cancelled/paid/expired: 1000000 is free again.
        e.openIndex(w1).remove(Invoices.indexKey("TRX-NILE", "#native", "1000000"))
        val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = "next_free")
        assertEquals(1, e.world.sent.size, "no second invoice at 1000000")
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals("1000001", invoice.rawAmount)
        assertTrue(invoice.amountAdjusted)
    }

    @Test
    fun `r1 our invoice is found whatever amount it was signed at`() {
        // The asked amount is free, our invoice sits far above it: the scan does not walk from the asked amount.
        val e = env()
        val fixed = e.retryEnv()
        e.foreignOpen(w1, "1000000")
        e.foreignOpen(w1, "1000001")
        e.foreignOpen(w1, "1000002")
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        assertEquals("1000003", e.tx().invoice().get("amount").asString)
        for (gone in listOf("1000000", "1000001", "1000002")) e.openIndex(w1).remove(Invoices.indexKey("TRX-NILE", "#native", gone))
        val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = "next_free")
        assertEquals(1, e.world.sent.size)
        assertEquals("1000003", invoice.rawAmount)
    }

    @Test
    fun `r2 a retry never claims a wallet and the first call names the one it claimed`() {
        val e = env()
        e.world.listLag = true
        e.world.loseReply = 1
        val first = fails<VarnirException> { e.create() } // no token: may claim
        assertEquals(listOf("niles"), e.world.claimed)
        assertEquals(w3, first.walletId)

        val fixed = now() + 120_000
        val retry = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.VALIDATION, retry.code, "not retryable: an automated retry would loop")
        assertContains(retry.message!!, "walletId")
        assertEquals(listOf("niles"), e.world.claimed, "a retry claims nothing")
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `r2 a retry with the walletId reads that wallet even when the index lags`() {
        val e = env()
        e.world.listLag = true
        e.stream(w3)
        val fixed = now() + 120_000
        e.world.loseReply = 1
        fails<VarnirException> { e.create(chain = null, walletId = w3, fixedExpireAt = fixed) }
        val invoice = e.create(chain = null, walletId = w3, fixedExpireAt = fixed)
        assertEquals(1, e.world.sent.size)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
    }

    @Test
    fun `r2 with the token and every wallet full nothing is claimed`() {
        val e = env()
        val fixed = e.retryEnv()
        val far = now() + 3_600_000
        for (n in 0 until 20) {
            e.openIndex(w1)["niles:#native:$n"] = linkedMapOf("invoiceId" to "i$n", "expires" to far)
            e.world.streams["i$n"] = linkedMapOf("kind" to "varnir.invoice", "state" to "open", "creator" to "e".repeat(64))
        }
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertTrue(e.world.claimed.isEmpty())
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
    }

    @Test
    fun `r3 an explicit expiry and the retry token are refused together`() {
        val e = env()
        e.retryEnv()
        val at = now()
        val err = fails<VarnirException> { e.create(expiresAt = at + 3_600_000, fixedExpireAt = at + 60_000) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `r3 a retry token too far ahead is refused`() {
        val e = env()
        e.retryEnv()
        val err = fails<VarnirException> { e.create(fixedExpireAt = now() + 31 * 60_000) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `m3 a miss just after the token is unknown and names the time to wait`() {
        val e = env()
        val fixed = e.retryEnv()
        e.client.invoiceNowMs = { fixed + 5_000 }
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertTrue(e.world.sent.isEmpty())
        assertContains(err.message!!, (fixed + 25 * 60_000 + 60_000).toString())
    }

    @Test
    fun `m3 a miss is definite only 25 minutes and a skew margin after the token`() {
        for ((afterMs, code) in listOf(
            (25 * 60_000L + 59_999) to VarnirErrorCode.OUTCOME_UNKNOWN,
            (25 * 60_000L + 60_000) to VarnirErrorCode.NOT_FOUND,
        )) {
            val e = env()
            val fixed = e.retryEnv()
            e.client.invoiceNowMs = { fixed + afterMs }
            val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            assertEquals(code, err.code, "$afterMs")
            assertTrue(e.world.sent.isEmpty())
        }
    }

    @Test
    fun `m3 a miss never claims nothing was committed even after the window`() {
        for (afterMs in listOf(5_000L, 25 * 60_000L + 60_000, 40 * 60_000L)) {
            val e = env()
            val fixed = e.retryEnv()
            // The invoice was created inside the window and has since been paid (no longer an open entry).
            e.world.loseReply = 1
            fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            e.openIndex(w1).clear()
            e.client.invoiceNowMs = { fixed + afterMs }
            val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            val msg = err.message!!
            assertContains(msg, "listInvoices", message = "$afterMs")
            assertContains(msg, "open invoice", ignoreCase = true)
            assertFalse("is safe" in msg || "nothing was committed" in msg.lowercase(), msg)
            assertEquals(1, e.world.sent.size, "nothing was signed")
        }
    }

    @Test
    fun `m3 a token in the past returns the invoice a late commit made`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        // The timed-out node committed late; the token (the transaction's $expire) has passed.
        e.client.invoiceNowMs = { fixed + 5_000 }
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `h1 two different requests sharing a token are not taken for each other`() {
        val e = env()
        val fixed = e.retryEnv()
        val alice = e.create(name = "alice", reference = "a", fixedExpireAt = fixed)
        for (mode in listOf("refuse", "next_free")) {
            val err = fails<VarnirException> { e.create(name = "bob", amount = "2", reference = "b", fixedExpireAt = fixed, onAmountTaken = mode) }
            assertEquals(VarnirErrorCode.VALIDATION, err.code)
            assertContains(err.message!!, "unique per logical request")
        }
        assertEquals(1, e.world.sent.size)
        assertEquals(listOf("alice"), e.world.api.map { it.body.get("name").asString }, "alice's display copy is never overwritten")
        assertEquals(e.world.api[0].body.get("ledgerInvoiceId").asString, alice.id)
    }

    @Test
    fun `h1 a lower asked amount is another request in refuse mode too`() {
        val e = env()
        val fixed = e.retryEnv()
        e.create(name = "alice", amount = "2", fixedExpireAt = fixed)
        val err = fails<VarnirException> { e.create(name = "bob", amount = "1", fixedExpireAt = fixed, onAmountTaken = "refuse") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `m1 a timeout without a token does not advise a retry that cannot match`() {
        val e = env()
        e.oneWallet()
        e.world.refusals.add("Invoices - something")
        e.world.refusalsAfterTransportFailure = true
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertContains(err.message!!, "listInvoices")
        assertFalse("same fixedExpireAt" in err.message!!)
    }

    @Test
    fun `m1 a timeout with a token advises the same token`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.refusals.add("Invoices - something")
        e.world.refusalsAfterTransportFailure = true
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        assertContains(err.message!!, "same fixedExpireAt")
    }

    @Test
    fun `r3 two orders with equal amounts and expiry are two calls without a shared token`() {
        // alice and bob at the same absolute time: bob is a clash, never alice's invoice.
        val e = env()
        e.retryEnv()
        val at = now() + 3_600_000
        e.create(name = "alice", expiresAt = at, reference = "a")
        fails<VarnirException> { e.create(name = "bob", expiresAt = at, reference = "b") }
        assertEquals(listOf("alice"), e.world.api.map { it.body.get("name").asString })
    }

    @Test
    fun `r4 an unreadable invoice stream is an unknown outcome not not ours`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        e.world.unreadable.add(Invoices.idOf(e.umid(1)))
        val err = fails<VarnirException> { e.create(fixedExpireAt = fixed, onAmountTaken = "next_free") }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `r5 in refuse mode a taken amount that is ours is returned not refused`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed) }
        val invoice = e.create(fixedExpireAt = fixed, onAmountTaken = "refuse")
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `a cancel refused after a transport failure on a paid invoice is ALREADY_SETTLED`() {
        val e = env()
        e.world.streams[inv] = invoiceDoc()
        e.world.beforeCall = { e.world.streams[inv] = invoiceDoc(mapOf("state" to "paid")) }
        e.world.refusals.add("Invoices - this invoice is paid, not open")
        e.world.refusalsAfterTransportFailure = true
        assertEquals(VarnirErrorCode.ALREADY_SETTLED, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
    }

    @Test
    fun `a retry after our invoice was paid is ALREADY_SETTLED with its id, never a second invoice`() {
        // The first invoice is no longer open: the rebuilt create is the identical `$tx`, a Transaction Exists.
        for (state in listOf("paid", "cancelled", "expired")) {
            val e = env()
            val fixed = e.retryEnv()
            e.create(fixedExpireAt = fixed)
            val first = Invoices.idOf(e.umid(1))
            e.world.streams.getValue(first)["state"] = state
            e.openIndex(w1).remove(Invoices.indexKey("TRX-NILE", "#native", "1000000"))
            val err = fails<VarnirException> { e.create(fixedExpireAt = fixed) }
            assertEquals(VarnirErrorCode.ALREADY_SETTLED, err.code, state)
            assertEquals(first, err.invoiceId)
            assertContains(err.message!!, "new fixedExpireAt")
            assertContains(err.message!!, "is $state now")
            assertEquals(2, e.world.sent.size, "the rebuilt create was sent and refused as Transaction Exists")
            assertEquals(1, e.world.committed.size, "never a second invoice")
        }
    }

    @Test
    fun `a clean Transaction Exists with the token returns the open invoice it names, and registers it`() {
        val e = env()
        val fixed = e.retryEnv()
        e.create(fixedExpireAt = fixed)
        // The wallet's index no longer shows it (a stale read), so only the umid finds it.
        e.world.streams.getValue(w1)["openInvoices"] = linkedMapOf<String, Any?>()
        e.world.api.clear()
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(e.umid(1), invoice.umid)
        assertEquals(1, e.world.committed.size)
        assertEquals(2, e.world.sent.size)
        assertEquals(invoice.id, e.world.api.last().body.get("ledgerInvoiceId").asString)
        assertTrue(invoice.registered)
    }

    @Test
    fun `a clean Transaction Exists without the token is OUTCOME_UNKNOWN, never CONTRACT_REJECTED`() {
        val e = env()
        e.oneWallet()
        e.world.refusals.add("Transaction Exists : abc")
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertContains(err.message!!, "listInvoices")
    }

    @Test
    fun `a clean Transaction Exists whose invoice is not readable as ours is OUTCOME_UNKNOWN`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.refusals.add("Transaction Exists : abc")
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, fails<VarnirException> { e.create(fixedExpireAt = fixed) }.code)
    }

    /** A committed create on W1, then the index emptied so only the entry's umid can find it; [change] edits its stream. */
    private fun Env.settledLookup(fixed: Long, change: Map<String, Any?>): VarnirException {
        create(fixedExpireAt = fixed)
        world.streams.getValue(Invoices.idOf(umid(1))).putAll(change)
        world.streams.getValue(w1)["openInvoices"] = linkedMapOf<String, Any?>()
        return fails { create(fixedExpireAt = fixed) }
    }

    @Test
    fun `a Transaction Exists whose invoice is another creators, another wallets or malformed is OUTCOME_UNKNOWN`() {
        for (change in listOf(
            mapOf("creator" to "e".repeat(64)),
            mapOf("wallet" to w2),
            mapOf("kind" to "varnir.wallet"),
            mapOf("amount" to "1e6"),
            mapOf("state" to "pending"),
        )) {
            val e = env()
            val err = e.settledLookup(e.retryEnv(), change)
            assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code, "$change")
            assertNull(err.invoiceId)
            assertEquals(1, e.world.committed.size)
        }
    }

    @Test
    fun `a Transaction Exists after a transport failure also finds the invoice by its umid`() {
        val e = env()
        val fixed = e.retryEnv()
        e.create(fixedExpireAt = fixed)
        e.world.streams.getValue(w1)["openInvoices"] = linkedMapOf<String, Any?>()
        e.world.refusals.add("Transaction Exists : ${e.umid(1)}")
        e.world.refusalsAfterTransportFailure = true
        val invoice = e.create(fixedExpireAt = fixed)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.committed.size)
    }

    @Test
    fun `the entry umid candidates hash the exact signed and sent bytes`() {
        val e = env()
        e.oneWallet()
        e.create(fixedExpireAt = now() + 120_000)
        val body = e.world.sentBodies[0]
        val signed = Transactions.canonical(
            Invoices.createTx(
                invoicesContract, id, w1, "TRX-NILE", "#native", "1000000", e.tx().invoice().get("expires").asLong,
                "varnir", e.tx().get("\$expire").asLong,
            ),
        )
        val sha = { t: String ->
            java.security.MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        assertEquals(listOf(sha(signed), sha(body)), Invoices.entryUmidCandidates(signed, body))
        assertEquals(e.umid(1), Invoices.entryUmidCandidates(signed, body)[0], "the fake ledger's umid is the build 51103 rule")
    }

    // -- security review: the token-reuse check must not hide our invoice or claim "nothing signed" ------------

    /** An open invoice of THIS identity with the same expiry but another request's amount. */
    private fun Env.otherRequestEntry(wid: String, amount: String, expires: Long): String {
        val iid = "ab".repeat(31) + "01"
        openIndex(wid)[Invoices.indexKey("TRX-NILE", "#native", amount)] = linkedMapOf("invoiceId" to iid, "expires" to expires)
        world.streams[iid] = linkedMapOf(
            "kind" to "varnir.invoice", "state" to "open", "creator" to id, "wallet" to wid, "network" to "TRX-NILE",
            "token" to "#native", "amount" to amount, "expires" to expires,
        )
        return iid
    }

    private fun tokenExpiry(fixed: Long) = fixed - 180_000 + 30 * 86_400_000L - 3_600_000

    @Test
    fun `a mismatching entry earlier in the scan does not hide our own invoice`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.loseReply = 1
        fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed, onAmountTaken = "next_free") }
        val ours = e.world.streams.getValue(Invoices.idOf(e.umid(1)))
        // Another request that reused the token, at a LOWER amount: sorts BEFORE ours in the scan.
        e.otherRequestEntry(w1, "1000000", ours["expires"] as Long)
        assertTrue("niles:#native:1000000" < "niles:#native:2000000")
        val invoice = e.create(amount = "2", fixedExpireAt = fixed, onAmountTaken = "next_free")
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `a mismatch on the first wallet does not hide our invoice on the next`() {
        val e = env()
        val fixed = e.retryEnv()
        e.list(w1, w2)
        e.stream(w2)
        e.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x")
        e.world.loseReply = 1
        fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed) }
        val ours = e.world.streams.getValue(Invoices.idOf(e.umid(1)))
        e.otherRequestEntry(w1, "1000000", ours["expires"] as Long)
        val invoice = e.create(amount = "2", fixedExpireAt = fixed)
        assertEquals(w2, invoice.walletId)
        assertEquals(2, e.world.sent.size)
    }

    @Test
    fun `token reuse is reported only when nothing acceptable was found before signing`() {
        val e = env()
        val fixed = e.retryEnv()
        e.otherRequestEntry(w1, "1000000", tokenExpiry(fixed))
        val err = fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed, onAmountTaken = "refuse") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())
        assertContains(err.message!!, "Nothing was signed")
    }

    @Test
    fun `after a submit a mismatching entry is not ours and the outcome is unknown never nothing signed`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.refusals.add("Invoices - something else entirely")
        e.world.refusalsAfterTransportFailure = true
        // The conflicting entry appears only after the first (pre-sign) read.
        e.world.beforeCall = { e.otherRequestEntry(w1, "3000000", tokenExpiry(fixed)) }
        val err = fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertFalse("already used by another" in err.message!!)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `an unreadable invoice after a submit does not say nothing was signed`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.refusals.add("Invoices - something else entirely")
        e.world.refusalsAfterTransportFailure = true
        e.world.beforeCall = {
            val iid = e.otherRequestEntry(w1, "3000000", tokenExpiry(fixed))
            e.world.unreadable.add(iid)
        }
        val err = fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertFalse("Nothing was signed." in err.message!!)
        assertContains(err.message!!, "Do not create it again")
    }

    @Test
    fun `the next free hit boundary is asked and above`() {
        // In next_free mode a hit at asked-1 is another request; asked and anything above may be ours.
        for ((delta, accepted) in listOf(-1 to false, 0 to true, 1 to true, 5 to true)) {
            val e = env()
            val fixed = e.retryEnv()
            val asked = 2_000_000L
            val iid = e.otherRequestEntry(w1, (asked + delta).toString(), tokenExpiry(fixed))
            if (accepted) {
                val invoice = e.create(amount = "2", fixedExpireAt = fixed, onAmountTaken = "next_free")
                assertEquals(iid, invoice.id, "delta $delta")
                assertTrue(e.world.sent.isEmpty())
            } else {
                val err = fails<VarnirException> { e.create(amount = "2", fixedExpireAt = fixed, onAmountTaken = "next_free") }
                assertEquals(VarnirErrorCode.VALIDATION, err.code, "delta $delta")
                assertTrue(e.world.sent.isEmpty())
            }
        }
    }

    // -- The ledger, not a listing or a node's message, decides ------------------------------

    @Test
    fun `h1 the pay-to address comes from the ledger not the gateway listing`() {
        val e = env()
        e.world.listed.add(ListedWallet(w1, "TRX-NILE", "ATTACKER", "standard"))
        e.stream(w1) // the ledger says addr-a1
        val invoice = e.create()
        assertNotEquals(w1, e.tx().wallet(), "the lying wallet was skipped before signing")
        assertNotEquals("ATTACKER", invoice.address)
        assertEquals("addr-c3", invoice.address)
        assertEquals("addr-c3", invoice.wallets!!.single().address)
        // And on the reuse path the address is the ledger's.
        val e2 = env()
        e2.oneWallet()
        assertEquals("addr-a1", e2.create().address)
    }

    @Test
    fun `h1 a listed wallet that is not the accounts or on another chain is skipped before signing`() {
        for (extra in listOf(mapOf("owner" to "f".repeat(64)), mapOf("network" to "sep"), mapOf("address" to ""))) {
            val e = env()
            e.list(w1)
            e.stream(w1, extra)
            val invoice = e.create()
            assertEquals(listOf(w3), e.walletsSent(), "$extra")
            assertEquals(w3, invoice.walletId)
        }
    }

    @Test
    fun `h1 a retry skips a lying listed wallet and signs nothing on it`() {
        val e = env()
        e.world.listed.add(ListedWallet(w1, "TRX-NILE", "ATTACKER", "standard"))
        e.stream(w1)
        val err = fails<VarnirException> { e.create(fixedExpireAt = now() + 120_000) }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `m1 a number a node names is not followed`() {
        for (named in listOf("1", "9".repeat(30), "999")) {
            val e = env()
            e.oneWallet()
            e.staleTaken(w1, "25000000")
            e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN $named: x")
            val invoice = e.create(amount = "25", onAmountTaken = "next_free")
            assertEquals(listOf("25000000", "25000001"), e.amountsSent(), named)
            assertEquals("25000001", invoice.rawAmount)
        }
    }

    @Test
    fun `m1 an unreadable wallet after an amount-taken refusal signs nothing more`() {
        val e = env()
        e.oneWallet()
        e.world.beforeCall = { e.world.unreadable.add(w1) }
        e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
        val err = fails<VarnirException> { e.create(onAmountTaken = "next_free") }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `m1 an adjustment of more than 50 or past 30 digits is refused before signing`() {
        val e = env()
        e.list(w1)
        e.open(w1, *(0..60).map { (1_000_000 + it).toString() }.toTypedArray())
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, fails<VarnirException> { e.create(onAmountTaken = "next_free") }.code)
        assertTrue(e.world.sent.isEmpty())

        val big = env()
        big.list(w1)
        big.world.streams[w1] = big.world.walletDoc(
            w1,
            mapOf("openInvoices" to mapOf(Invoices.indexKey("TRX-NILE", "#native", "9".repeat(30)) to linkedMapOf("invoiceId" to "i", "expires" to now() + 3_600_000))),
        )
        assertEquals(
            VarnirErrorCode.CONTRACT_REJECTED,
            fails<VarnirException> { big.create(amount = "9".repeat(24) + "." + "9".repeat(6), onAmountTaken = "next_free") }.code,
        )
        assertTrue(big.world.sent.isEmpty())
    }

    @Test
    fun `m2 wrappers of a ledger message carry no next free amount`() {
        val clash = "Invoices - INVOICE_AMOUNT_TAKEN 1000001: x"
        val e = env()
        e.oneWallet()
        e.world.refusals.add(clash)
        e.world.refusalsAfterTransportFailure = true
        assertNull(fails<VarnirException> { e.create() }.nextFreeAmount, "OUTCOME_UNKNOWN wrapper")
        assertNull(VarnirException(VarnirErrorCode.CONTRACT_REJECTED, clash).nextFreeAmount)
        val t = env()
        t.oneWallet()
        t.world.refusals.add("Invoices - this identity belongs to a tenancy INVOICE_AMOUNT_TAKEN 5")
        assertNull(fails<VarnirException> { t.create() }.nextFreeAmount)
    }

    @Test
    fun `cancel after a transport failure only trusts a cancel made by this identity`() {
        val e = env()
        e.world.streams[inv] = invoiceDoc()
        e.world.refusals.add("Invoices - this invoice is cancelled, not open")
        e.world.refusalsAfterTransportFailure = true
        e.world.beforeCall = { e.world.streams[inv] = invoiceDoc(mapOf("state" to "cancelled", "creator" to "f".repeat(64), "closedUmid" to "x")) }
        assertEquals(VarnirErrorCode.ALREADY_SETTLED, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
    }

    @Test
    fun `an unknown chain is a VALIDATION error`() {
        val e = env()
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.create(chain = "nope") }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a blank currency is a symbol not native`() {
        val e = env()
        e.oneWallet()
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.create(currency = "  ") }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    // -- follow-up review: reads and claims ---------------------------------------------------------------------

    @Test
    fun `an unreadable listed wallet is an outage and claims nothing`() {
        val e = env()
        e.oneWallet()
        e.world.unreadable.add(w1)
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, err.code)
        assertTrue(e.world.claimed.isEmpty() && e.world.sent.isEmpty())
        // One unreadable wallet among usable-looking ones: still nothing claimed.
        val e2 = env()
        e2.list(w1, w2)
        e2.stream(w1, mapOf("retired" to true))
        e2.stream(w2)
        e2.world.unreadable.add(w2)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e2.create() }.code)
        assertTrue(e2.world.claimed.isEmpty() && e2.world.sent.isEmpty())
    }

    @Test
    fun `a listed wallet the nodes agree does not exist is unusable so a claim may follow`() {
        val e = env()
        e.list(w1) // no stream for it
        val invoice = e.create()
        assertEquals(listOf("niles"), e.world.claimed)
        assertEquals(w3, invoice.walletId)
    }

    @Test
    fun `a failed read of a named wallet is never NOT_FOUND`() {
        val e = env()
        e.stream(w1)
        e.world.unreadable.add(w1)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.create(chain = null, walletId = w1) }.code)
        assertEquals(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            fails<VarnirException> { e.create(chain = null, walletId = w1, fixedExpireAt = now() + 120_000) }.code,
        )
        assertEquals(VarnirErrorCode.NOT_FOUND, fails<VarnirException> { e.create(chain = null, walletId = w2) }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a failed read of an invoice to cancel is never NOT_FOUND`() {
        val e = env()
        e.world.streams[inv] = invoiceDoc()
        e.world.unreadable.add(inv)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
        e.world.unreadable.clear()
        e.world.streams.remove(inv)
        assertEquals(VarnirErrorCode.NOT_FOUND, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `the gateway fallback is never used for the invoice reads`() {
        val e = env(fallback = true)
        e.oneWallet()
        e.world.gatewayServesStreams = true
        e.world.unreadable.add(w1) // every node fails; only a gateway could serve the document
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.create() }.code)
        assertTrue(e.world.sent.isEmpty() && e.world.claimed.isEmpty())
        e.world.streams[inv] = invoiceDoc()
        e.world.unreadable.add(inv)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `off the testnet an invoice read needs two agreeing nodes whatever the quorum`() {
        val cfg = customConfig("mainnet-like")
        val e = env(cfg)
        e.oneWallet()
        e.world.readableNodes = setOf(cfg.ledgerNodes.first())
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.create() }.code)
        assertTrue(e.world.sent.isEmpty())
        e.world.readableNodes = cfg.ledgerNodes.take(2).toSet()
        assertEquals(w1, e.create().walletId)
        // The known testnet (its invoices contract) keeps the client's quorum (one node).
        val t = env()
        t.oneWallet()
        t.world.readableNodes = setOf(t.world.config.ledgerNodes.first())
        assertEquals(w1, t.create().walletId)
    }

    @Test
    fun `the single node allowance is the contract id or an explicit option never the config name`() {
        // A config still NAMED testnet (what pointedAt keeps) but with another invoices contract: two nodes.
        val named = customConfig("testnet")
        val e = env(named)
        e.oneWallet()
        e.world.readableNodes = setOf(named.ledgerNodes.first())
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.create() }.code)
        assertTrue(e.world.sent.isEmpty())
        // pointedAt keeps the testnet contract id: that IS the known testnet, so quorum 1 stays.
        val pointed = VarnirNetworks.get().pointedAt(ledgerNodes = listOf("https://a.test", "https://b.test"))
        val p = env(pointed)
        p.oneWallet()
        p.world.readableNodes = setOf("https://a.test")
        assertEquals(w1, p.create().walletId)
        // An odd name with the testnet's contract id: still the testnet.
        val odd = env(VarnirNetworks.get().copy(name = "whatever"))
        odd.oneWallet()
        odd.world.readableNodes = setOf(odd.world.config.ledgerNodes.first())
        assertEquals(w1, odd.create().walletId)
        // An explicit opt-in for a private dev ledger with its own contract.
        val dev = env(named, allowSingle = true)
        dev.oneWallet()
        dev.world.readableNodes = setOf(named.ledgerNodes.first())
        assertEquals(w1, dev.create().walletId)
        assertFalse(VarnirClient(identity = id, config = named).allowSingleNodeInvoiceReads)
    }

    @Test
    fun `too few ledger nodes for the agreement is VALIDATION naming the number`() {
        val one = env(customConfig("x", nodes = 1))
        one.oneWallet()
        val err = fails<VarnirException> { one.create() }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertContains(err.message!!, "at least 2 ledger nodes")
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { one.client.cancelInvoice(inv) }.code)
        // A stricter client quorum raises the number.
        val three = env(customConfig("x", nodes = 2), quorum = 3)
        assertContains(fails<VarnirException> { three.create() }.message!!, "at least 3 ledger nodes")
        assertTrue(one.world.reads.isEmpty() && one.world.sent.isEmpty() && one.world.claimed.isEmpty())
        // The testnet (one configured node, quorum 1) and the explicit option are fine.
        val t = env(VarnirNetworks.get().pointedAt(ledgerNodes = listOf("https://a.test")))
        t.oneWallet()
        assertEquals(w1, t.create().walletId)
    }

    @Test
    fun `an unreadable listed wallet names the reads own reason`() {
        val e = env()
        e.oneWallet()
        e.world.unreadable.add(w1)
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, err.code)
        assertContains(err.message!!, "simulated: unreadable")
    }

    @Test
    fun `a freshly claimed wallet is read again until the ledger shows it as ours`() {
        val e = env()
        e.world.claimLagReads = 2
        val invoice = e.create()
        assertEquals(w3, invoice.walletId)
        assertEquals(3, e.world.reads.count { it == w3 }, "two lagging reads, then the document")

        val late = env()
        late.world.claimLagReads = 100
        val err = fails<VarnirException> { late.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code, "retryable, not a final rejection")
        assertEquals(w3, err.walletId)
        assertEquals(listOf("niles"), late.world.claimed)
        assertTrue(late.world.sent.isEmpty())
    }

    @Test
    fun `a claimed wallet that is someone elses is refused at once`() {
        val e = env()
        e.world.claimOwner = "f".repeat(64)
        val err = fails<VarnirException> { e.create() }
        assertEquals(w3, err.walletId)
        assertEquals(1, e.world.reads.count { it == w3 }, "a wrong owner is not retried")
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a clean clash that a fresh read shows free follows the node number only when sane`() {
        for ((named, ok) in listOf("1000001" to true, "1000050" to true, "1000051" to false, "1" to false, "9".repeat(30) to false)) {
            val e = env()
            e.oneWallet()
            e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN $named: x")
            if (ok) {
                assertEquals(named, e.create(onAmountTaken = "next_free").rawAmount, named)
            } else {
                assertEquals(VarnirErrorCode.CONTRACT_REJECTED, fails<VarnirException> { e.create(onAmountTaken = "next_free") }.code, named)
                assertEquals(1, e.world.sent.size)
            }
        }
        val r = env()
        r.oneWallet()
        r.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000001: x")
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, fails<VarnirException> { r.create(onAmountTaken = "refuse") }.code)
    }

    @Test
    fun `no ledger nodes is refused up front`() {
        val e = env(VarnirNetworks.get().copy(ledgerNodes = emptyList()))
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.create() }.code)
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.client.cancelInvoice(inv) }.code)
        assertTrue(e.world.reads.isEmpty() && e.world.claimed.isEmpty() && e.world.sent.isEmpty())
    }

    // -- hardening pass: token registry, no-token outcome, past tokens, lag -------------------------------------

    private val other = "cc".repeat(20)

    @Test
    fun `the token comes from the ledger nodes not a lying gateway`() {
        val e = env()
        e.oneWallet()
        // Nodes: USDT has 6 decimals at `usdt`. A lying gateway: 18 decimals, and another token's address.
        e.world.tokens = mapOf("TRX-NILE" to mapOf(usdt to mapOf("symbol" to "USDT", "decimals" to 6)))
        e.world.gatewayTokens = mapOf(
            "TRX-NILE" to mapOf(other to mapOf("symbol" to "USDT", "decimals" to 18), usdt to mapOf("symbol" to "USDT", "decimals" to 18)),
        )
        for (currency in listOf("USDT", usdt)) {
            val invoice = e.create(amount = "2.5", currency = currency, onAmountTaken = "next_free")
            assertEquals(usdt, e.tx().invoice().get("token").asString, currency)
            assertEquals(invoice.rawAmount, e.tx().invoice().get("amount").asString)
        }
        assertEquals("2500000", e.tx(0).invoice().get("amount").asString, "scaled at the nodes' decimals, not the gateway's")
        // The gateway's own address is not in the nodes' registry at all.
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.create(currency = other) }.code)
    }

    @Test
    fun `an unreadable registry signs nothing and the gateway is not asked`() {
        val e = env(fallback = true)
        e.oneWallet()
        e.world.tokens = mapOf("TRX-NILE" to mapOf(usdt to mapOf("symbol" to "USDT", "decimals" to 6)))
        e.world.registryUnreadable = true
        for (currency in listOf("USDT", usdt)) {
            val err = fails<VarnirException> { e.create(currency = currency) }
            assertEquals(VarnirErrorCode.NODE_UNREACHABLE, err.code, currency)
        }
        assertTrue(e.world.sent.isEmpty() && e.world.claimed.isEmpty())
        // Native needs no registry.
        assertEquals(w1, e.create().walletId)
    }

    private val liveTbnbUsdt = "4ea636f3ba863577dcced852b749f618951f2cca"
    private val liveAmoyUsdc = "41e94eb019c0762f9bfcf9fb1e58725bfb0e7582"

    /** The testnet registry stream as the nodes served it on 2026-11-27, trimmed to three networks. */
    private val liveRegistry = mapOf(
        "POLYGON-AMOY" to mapOf(
            liveAmoyUsdc to mapOf(
                "addedAt" to "2026-09-29T06:18:27.161Z", "addedBy" to "0e39a69a", "chargeable" to true,
                "decimals" to 6, "enabled" to true, "symbol" to "USDC",
            ),
        ),
        "TBNB" to mapOf(
            liveTbnbUsdt to mapOf(
                "addedAt" to "2026-09-26T22:58:59.611Z", "addedBy" to "9f215ed7", "chargeable" to true,
                "decimals" to 18, "enabled" to true, "symbol" to "USDT",
            ),
        ),
        "TRX-NILE" to mapOf(
            usdt to mapOf(
                "addedAt" to "2026-09-05T10:48:46.998Z", "addedBy" to "7dc2c534", "chargeable" to true,
                "decimals" to 6, "enabled" to true, "symbol" to "USDT",
            ),
        ),
    )

    /** A world serving the live registry, with one wallet of this account (W2) on [chain]. */
    private fun liveEnv(chain: String): Env {
        val e = env()
        e.stream(w2, mapOf("network" to chain))
        e.world.tokens = liveRegistry
        return e
    }

    @Test
    fun `the live registry shape resolves a tron token by symbol hex and base58`() {
        val currencies = listOf("USDT", usdt, "0x" + usdt.uppercase(), "41$usdt", "TQ7bomqSmsETUNA38cy6knZUAbLfHQUWsL")
        for ((i, currency) in currencies.withIndex()) {
            val invoice = liveEnv("niles").create(amount = "${i + 1}", chain = "niles", walletId = w2, currency = currency)
            assertEquals(usdt, invoice.token, currency)
            assertEquals("${i + 1}000000", invoice.rawAmount, currency)
        }
        val tbnb = liveEnv("tbnb").create(chain = "tbnb", walletId = w2, currency = "USDT")
        assertEquals(liveTbnbUsdt, tbnb.token)
        assertEquals("1000000000000000000", tbnb.rawAmount)
    }

    @Test
    fun `an evm address starting 41 is not stripped`() {
        for (currency in listOf("0x$liveAmoyUsdc", liveAmoyUsdc)) {
            val invoice = liveEnv("polygon-amoy").create(chain = "polygon-amoy", walletId = w2, currency = currency)
            assertEquals(liveAmoyUsdc, invoice.token, currency)
            assertEquals("1000000", invoice.rawAmount, currency)
        }
    }

    @Test
    fun `a bad or misplaced tron address is refused before the registry is read`() {
        val cases = listOf(
            Triple("niles", "TQ7bomqSmsETUNA38cy6knZUAbLfHQUWsM", "not a valid Tron address"), // bad checksum
            Triple("niles", "ToTCnt8jV3hLHoJ8A3JREuqFo6bbvvn4sF", "not a valid Tron address"), // version 0x42
            Triple("tbnb", "TH94ppRvVP2PobHDUrxB3xiLMMptKCbCd8", "a Tron address is not a token on tbnb"), // 0x41 + TBNB USDT
        )
        for ((chain, currency, why) in cases) {
            val e = liveEnv(chain)
            e.world.registryUnreadable = true
            val bad = fails<VarnirException> { e.create(chain = chain, walletId = w2, currency = currency) }
            assertEquals(VarnirErrorCode.VALIDATION, bad.code, currency)
            assertContains(bad.message!!, why)
            assertTrue(e.world.sent.isEmpty(), currency)
        }
    }

    @Test
    fun `a disabled or ambiguous or malformed registry entry is refused`() {
        val e = env()
        e.oneWallet()
        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(
                usdt to mapOf("symbol" to "USDT", "decimals" to 6, "enabled" to false),
                other to mapOf("symbol" to "BAD", "decimals" to 37, "enabled" to true),
            ),
        )
        for (currency in listOf("USDT", usdt)) {
            assertContains(fails<VarnirException> { e.create(currency = currency) }.message!!, "disabled")
        }
        assertContains(fails<VarnirException> { e.create(currency = "BAD") }.message!!, "decimals")
        assertTrue(e.world.sent.isEmpty())
        // A disabled twin does not make an enabled symbol ambiguous; two enabled ones do.
        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(
                usdt to mapOf("symbol" to "USDT", "decimals" to 6, "enabled" to true),
                other to mapOf("symbol" to "USDT", "decimals" to 6, "enabled" to false),
            ),
        )
        assertEquals(usdt, e.create(currency = "USDT").token)
        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(
                usdt to mapOf("symbol" to "USDT", "decimals" to 6, "enabled" to true),
                other to mapOf("symbol" to "USDT", "decimals" to 6, "enabled" to true),
            ),
        )
        assertContains(fails<VarnirException> { e.create(currency = "USDT") }.message!!, "ambiguous")
    }

    @Test
    fun `no token and every node failing the submit is an unknown outcome not a retry`() {
        for (mode in listOf("refuse", "next_free")) {
            val e = env()
            e.oneWallet()
            e.world.loseReply = 1
            val err = fails<VarnirException> { e.create(onAmountTaken = mode) }
            assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code, mode)
            assertContains(err.message!!, "listInvoices")
            assertContains(err.message!!, "do not retry blindly")
            assertContains(err.message!!, "fixedExpireAt from the start")
            assertEquals(1, e.world.sent.size)
        }
        // With the token a retry is safe and keeps its retryable code.
        val t = env()
        val fixed = t.retryEnv()
        t.world.loseReply = 1
        val lost = fails<VarnirException> { t.create(fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, lost.code)
        assertTrue(lost.retryable)
    }

    @Test
    fun `a past token with a short expiresIn is still a lookup`() {
        val e = env()
        val fixed = e.retryEnv()
        e.world.loseReply = 1
        fails<VarnirException> { e.create(fixedExpireAt = fixed, expiresIn = 300) }
        e.client.invoiceNowMs = { fixed + 5_000 }
        val found = e.create(fixedExpireAt = fixed, expiresIn = 300)
        assertEquals(Invoices.idOf(e.umid(1)), found.id)
        assertEquals(1, e.world.sent.size, "nothing was signed")
        // A miss with a short expiresIn is the lookup's answer, not VALIDATION; one that has expired is a miss too.
        val m = env()
        val token = m.retryEnv()
        m.client.invoiceNowMs = { token + 5_000 }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, fails<VarnirException> { m.create(fixedExpireAt = token, expiresIn = 60) }.code)
        m.client.invoiceNowMs = { token + 30 * 60_000 }
        assertEquals(VarnirErrorCode.NOT_FOUND, fails<VarnirException> { m.create(fixedExpireAt = token, expiresIn = 60) }.code)
        assertTrue(m.world.sent.isEmpty())
        // A future token with a short expiresIn that ends before now is still refused: it would sign.
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { m.create(expiresIn = 0) }.code)
    }

    @Test
    fun `a claimed wallet with no owner yet is lag then success`() {
        val e = env()
        // The pool wallet exists, unowned, before the claim.
        e.world.streams[w3] = e.world.walletDoc(w3).also { it.remove("owner") }
        e.world.claimOwnerLagReads = 2
        val invoice = e.create()
        assertEquals(w3, invoice.walletId)
        assertEquals(3, e.world.reads.count { it == w3 }, "two ownerless reads, then the owner")
        assertEquals(1, e.world.sent.size)
        // Never owned in the budget: OUTCOME_UNKNOWN carrying the wallet id, not retryable, nothing signed.
        val late = env()
        late.world.streams[w3] = late.world.walletDoc(w3).also { it.remove("owner") }
        late.world.claimOwnerLagReads = 100
        val err = fails<VarnirException> { late.create() }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertEquals(w3, err.walletId)
        assertFalse(err.retryable)
        assertTrue(late.world.sent.isEmpty())
    }

    @Test
    fun `refuse mode never reports the nodes number after a stale read`() {
        // The read said free; the ledger refuses naming a number; a fresh read shows the amount free after all.
        for (named in listOf("1000001", "1000009", "7")) {
            val e = env()
            e.oneWallet()
            e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN $named: x")
            val err = fails<VarnirException> { e.create(onAmountTaken = "refuse") }
            assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code, named)
            assertNull(err.nextFreeAmount, named)
            assertEquals(1, e.world.sent.size)
        }
        // The fresh read shows it taken: the number reported is the one computed locally, not the node's.
        val e = env()
        e.oneWallet()
        e.staleTaken(w1, "1000000")
        e.world.refusals.add("Invoices - INVOICE_AMOUNT_TAKEN 1000009: x")
        val err = fails<VarnirException> { e.create(onAmountTaken = "refuse") }
        assertEquals("1000001", err.nextFreeAmount)
        assertEquals(1, e.world.sent.size)
    }

    @Test
    fun `a retry scan whose listed wallet the nodes agree is absent is an unknown outcome`() {
        val e = env()
        e.list(w1, w2)
        e.stream(w2) // w1 has no stream: every node agrees it does not exist (it may be the first call's fresh claim)
        val err = fails<VarnirException> { e.create(fixedExpireAt = now() + 120_000) }
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, err.code)
        assertTrue(e.world.sent.isEmpty() && e.world.claimed.isEmpty())
        // Without the token the same listing is unusable and a claim may follow.
        val n = env()
        n.list(w1)
        assertEquals(w3, n.create().walletId)
    }

    // -- the Kotlin port's own pins ---------------------------------------------------------------------------

    @Test
    fun `the old scanner-only call keeps its name and its request`() {
        val e = env()
        val invoice = e.client.createScannerInvoice(listOf(w1), "Invoice 1", "1.5")
        assertEquals("/pay/x", invoice.path)
        assertNull(invoice.walletId)
        assertEquals(
            """{"owner":"$id","walletIds":["$w1"],"name":"Invoice 1","amount":"1.5","currency":"native"}""",
            e.world.api.single().body.toString(),
        )
        assertTrue(e.world.sent.isEmpty())
    }

    // -- the deposit minimum (the on-ledger invoice surfaces design) --------------------------------

    @Test
    fun `an amount below the native deposit minimum is VALIDATION before a wallet is listed or claimed and before anything is signed`() {
        val e = env()
        e.oneWallet()
        // Tron Nile's testnet native minimum is 0.1 TRX (network-codes TESTNET_NATIVE_DEPOSIT_MINIMUMS).
        val err = fails<VarnirException> { e.create(amount = "0.099999") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertEquals(
            "The minimum payment on Tron Nile is 0.1 TRX. Smaller deposits are not registered, so this invoice " +
                "could never be paid. Nothing was signed.",
            err.message,
        )
        assertTrue(e.world.sent.isEmpty() && e.world.claimed.isEmpty())
        assertTrue(e.world.reads.isEmpty(), "no wallet (nor the identity) was read: ${e.world.reads}")
    }

    @Test
    fun `an amount exactly at the deposit minimum is invoiced`() {
        val e = env()
        e.oneWallet()
        e.create(amount = "0.1")
        assertEquals("100000", e.tx().invoice().get("amount").asString)
    }

    @Test
    fun `a stablecoin below one whole unit is refused and a token with no known value is not gated`() {
        val e = env()
        e.oneWallet()
        val other = "77".repeat(20)
        e.world.tokens = mapOf(
            "TRX-NILE" to mapOf(
                usdt to mapOf("symbol" to "USDT", "decimals" to 6),
                other to mapOf("symbol" to "ZZZ", "decimals" to 6),
            ),
        )
        val err = fails<VarnirException> { e.create(amount = "0.5", currency = "USDT") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertTrue(err.message!!.startsWith("The minimum payment on Tron Nile is 1 USDT."), err.message)
        assertTrue(e.world.sent.isEmpty())
        assertFalse(w1 in e.world.reads)
        e.create(amount = "0.000001", currency = "ZZZ")
        assertEquals("1", e.tx().invoice().get("amount").asString)
        e.create(amount = "1", currency = "USDT")
        assertEquals("1000000", e.tx().invoice().get("amount").asString)
    }

    // -- "nothing was signed" only where true -------------------------------------------------------------------

    @Test
    fun `after signed creates were refused the error never says nothing was signed`() {
        // No token: the next wallet cannot be read after the first one's signed create was refused.
        val e = env()
        e.list(w1, w2)
        e.stream(w1)
        e.stream(w2)
        e.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x")
        e.world.beforeCall = { e.world.unreadable.add(w2) }
        val err = fails<VarnirException> { e.create() }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, err.code)
        assertContains(err.message!!, "Every create this call signed was refused, so nothing was committed.")
        assertFalse("Nothing was signed" in err.message!!, err.message)
        assertTrue(e.world.claimed.isEmpty())

        // With a token: no usable wallet left after a signed, refused create.
        val t = env()
        val fixed = t.retryEnv()
        t.world.refusals.add("Invoices - INVOICE_WALLET_FULL: x")
        val noWallet = fails<VarnirException> { t.create(fixedExpireAt = fixed) }
        assertEquals(VarnirErrorCode.VALIDATION, noWallet.code)
        assertContains(noWallet.message!!, "no usable wallet")
        assertContains(noWallet.message!!, "Every create this call signed was refused, so nothing was committed.")
        assertFalse("Nothing was signed" in noWallet.message!!, noWallet.message)

        // Before anything is signed it still says so.
        val u = env()
        u.world.claimIds = emptyList()
        val unsigned = fails<VarnirException> { u.create(fixedExpireAt = now() + 120_000) }
        assertContains(unsigned.message!!, "Nothing was signed.")
    }

    // -- a tenancy member: member-signed invoices ---------------------------------------------------------------

    private val tenant = "7e".repeat(32)
    private val asset = "TRX-NILE:$usdt"
    private val day = 86_400_000L

    private fun tenantMaster(extra: Map<String, Any?> = emptyMap(), memberSigned: Boolean = true): Doc {
        val rule = linkedMapOf<String, Any?>()
        if (memberSigned) rule["memberSigned"] = true
        rule["service"] = mapOf("bps" to 100, "assets" to mapOf(asset to mapOf("min" to "250000", "flat" to "0")))
        rule["deposit"] = mapOf("bps" to 50, "assets" to mapOf(asset to mapOf("min" to "100000", "flat" to "0")))
        val master = linkedMapOf<String, Any?>(
            "kind" to "varnir.tenant",
            "tenantId" to tenant,
            "signing" to mapOf("mode" to "membership", "leaseMs" to 30 * day),
            "suspended" to false,
            "feeConfig" to mapOf("version" to 3, "shards" to 4, "rates" to emptyMap<String, Any?>(), "invoiceFee" to rule),
            "invoiceFeeCeiling" to mapOf(
                "service" to mapOf("bps" to 120, "assets" to mapOf(asset to mapOf("min" to "500000", "flat" to "100000"))),
                "deposit" to mapOf("bps" to 100, "assets" to mapOf(asset to mapOf("min" to "500000", "flat" to "0"))),
                "version" to 1,
            ),
        )
        for ((k, v) in extra) if (v == null) master.remove(k) else master[k] = v
        return master
    }

    private fun Env.gson(doc: Any?) = com.google.gson.JsonParser.parseString(world.jsonOf(doc)).asJsonObject

    /** This identity a member of [master], the USDT registry, and one wallet W1. */
    private fun Env.member(master: Doc = tenantMaster(), tm: Map<String, Any?> = emptyMap()) {
        world.streams[tenant] = master
        val record = linkedMapOf<String, Any?>(
            "h" to TenantTag.tenantMemberHash(gson(master), id), "issued" to 10L, "expires" to now() + 10 * day, "m" to tenant,
        )
        for ((k, v) in tm) if (v == null) record.remove(k) else record[k] = v
        world.streams[id] = linkedMapOf("tm" to record)
        world.tokens = mapOf("TRX-NILE" to mapOf(usdt to mapOf("symbol" to "USDT", "decimals" to 6)))
        oneWallet()
    }

    private fun Env.usdtInvoice(fixedExpireAt: Long? = null, newWallet: Boolean = false) =
        create(amount = "100", currency = "USDT", fixedExpireAt = fixedExpireAt, newWallet = newWallet)

    @Test
    fun `a member of a tenancy that allows member-signed invoices signs a tenancy invoice itself`() {
        val e = env()
        e.member()
        val invoice = e.usdtInvoice()
        val tx = e.tx()
        assertEquals(listOf("\$namespace", "\$contract", "\$entry", "\$i", "\$o", "\$expire", "\$r"), tx.keySet().toList())
        val fees = Invoices.invoiceTermsFor(e.gson(tenantMaster()), 3, "TRX-NILE", usdt)
        val shard = TenantTag.shardStreamId(tenant, TenantTag.shardIndexFor(id, e.gson(tenantMaster()).getAsJsonObject("feeConfig")))
        assertEquals(
            """{"owner":{"${'$'}stream":"$id","invoice":${tx.invoice()},"tenant":{"id":"$tenant","version":3,"maxFee":"0",""" +
                """"invoiceFee":{"service":{"bps":100,"min":"250000","flat":"0"},"deposit":{"bps":50,"min":"100000","flat":"0"}}}}}""",
            tx.get("\$i").toString(),
            "no \$i.tenant: nothing for the tenancy to sign",
        )
        assertEquals("""{"wallet":{"${'$'}stream":"$w1"},"tenant":{"${'$'}stream":"$shard"}}""", tx.get("\$o").toString())
        assertEquals("""{"tenant":"$tenant"}""", tx.get("\$r").toString())
        assertTrue(tx.get("\$expire").asLong <= now() + 60 * 60_000, "a member-signed create carries \$expire within the hour")
        assertEquals(listOf(id), e.world.sent[0].getAsJsonObject("\$sigs").keySet().toList(), "the member alone signs")
        val body = e.world.sentBodies[0]
        val signed = body.substring(body.indexOf("\"\$tx\":") + 6, body.length - 1)
        assertTrue(Signing.verifyPayload(signed, e.world.sent[0].getAsJsonObject("\$sigs").get(id).asString, Signing.publicKeyForPrivateKey(key)))
        assertEquals(VarnirInvoiceTenant(tenant, shard, fees), invoice.tenant)
        assertEquals("100000000", invoice.rawAmount)
    }

    @Test
    fun `a member-signed retry with the token is looked up like a hub one`() {
        val e = env()
        e.member()
        val fixed = now() + 120_000
        e.world.loseReply = 1
        fails<VarnirException> { e.usdtInvoice(fixedExpireAt = fixed) }
        val invoice = e.usdtInvoice(fixedExpireAt = fixed)
        assertEquals(1, e.world.sent.size)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(fixed, e.tx(0).get("\$expire").asLong)
        assertNull(invoice.tenant, "a retry hit carries what the retry knows: the tenancy was never read")
    }

    @Test
    fun `a member whose tenancy does not allow member-signed invoices is VALIDATION before signing`() {
        for ((label, master) in listOf(
            "the rule has no memberSigned" to tenantMaster(memberSigned = false),
            "live signing" to tenantMaster(mapOf("signing" to mapOf("mode" to "live"))),
            "no signing (live)" to tenantMaster(mapOf("signing" to null)),
        )) {
            val e = env()
            e.member(master)
            val err = fails<VarnirException> { e.usdtInvoice() }
            assertEquals(VarnirErrorCode.VALIDATION, err.code, label)
            assertTrue(e.world.sent.isEmpty(), label)
            assertContains(err.message!!, "Nothing was signed.", message = label)
            assertContains(err.message!!, "does not allow member-signed invoices", message = label)
            assertFalse("gateway" in err.message!!, label)
        }
    }

    @Test
    fun `a tenancy not in membership signing gets its own wording (VALIDATION)`() {
        val e = env()
        e.member(tenantMaster(mapOf("signing" to mapOf("mode" to "live"))))
        val err = fails<VarnirException> { e.usdtInvoice() }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertContains(err.message!!, "signs every transaction itself")
    }

    @Test
    fun `a member whose membership was revoked is TENANT_NOT_MEMBER before signing`() {
        val e = env()
        e.member(tenantMaster(mapOf("revokedBefore" to 50)))
        assertEquals(VarnirErrorCode.TENANT_NOT_MEMBER, fails<VarnirException> { e.usdtInvoice() }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `no membership lease - a record ending before the transactions expiry is still a member`() {
        val e = env()
        e.member(tm = mapOf("expires" to now() + 60_000))
        val invoice = e.usdtInvoice()
        assertTrue(e.tx().getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"))
        assertNotNull(invoice.tenant)
    }

    @Test
    fun `no membership lease - a record past expires is still a member and the invoice is a tenancy one`() {
        val e = env()
        e.member(tm = mapOf("expires" to now() - 1))
        val invoice = e.usdtInvoice()
        assertTrue(e.tx().getAsJsonObject("\$i").getAsJsonObject("owner").has("tenant"))
        assertNotNull(invoice.tenant)
    }

    @Test
    fun `an asset the tenancy does not invoice is VALIDATION before signing`() {
        val e = env()
        e.member()
        val err = fails<VarnirException> { e.create(amount = "1") }
        assertEquals(VarnirErrorCode.VALIDATION, err.code)
        assertContains(err.message!!, "does not invoice TRX-NILE:#native")
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a sub-tenancy member is refused as it has no invoice fees yet`() {
        val e = env()
        e.member(tenantMaster(mapOf("parentId" to "ab".repeat(32))))
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.usdtInvoice() }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a suspended tenancy or a stream that is not one signs nothing`() {
        val e = env()
        e.member(tenantMaster(mapOf("suspended" to true)))
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, fails<VarnirException> { e.usdtInvoice() }.code)
        val f = env()
        f.member(tenantMaster(mapOf("kind" to "varnir.wallet")))
        assertEquals(VarnirErrorCode.TENANT_READ_FAILED, fails<VarnirException> { f.usdtInvoice() }.code)
        val g = env()
        g.member()
        g.world.streams.remove(tenant)
        assertEquals(VarnirErrorCode.TENANT_READ_FAILED, fails<VarnirException> { g.usdtInvoice() }.code)
        assertTrue(e.world.sent.isEmpty() && f.world.sent.isEmpty() && g.world.sent.isEmpty())
    }

    @Test
    fun `an older membership record that names no tenancy is VALIDATION`() {
        val e = env()
        e.member(tm = mapOf("m" to null))
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.usdtInvoice() }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `an unreadable identity or tenancy signs nothing and is retryable`() {
        val e = env()
        e.member()
        e.world.unreadable.add(id)
        val own = fails<VarnirException> { e.usdtInvoice() }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, own.code)
        assertTrue(own.retryable)
        e.world.unreadable.remove(id)
        e.world.unreadable.add(tenant)
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, fails<VarnirException> { e.usdtInvoice() }.code)
        assertTrue(e.world.sent.isEmpty())
    }

    @Test
    fun `a members wallet carrying its own tenancys deposit fee takes the invoice and another tenancys does not`() {
        val e = env()
        e.member()
        e.list(w1, w2)
        e.stream(w1, mapOf("depositFeeRule" to mapOf("tenantId" to "other")))
        e.stream(w2, mapOf("depositFeeRule" to mapOf("tenantId" to tenant)))
        val invoice = e.usdtInvoice()
        assertEquals(w2, invoice.walletId)
        assertEquals(listOf(w2), e.walletsSent())
    }

    @Test
    fun `the ledger refusing a member-signed create is CONTRACT_REJECTED`() {
        val e = env()
        e.member()
        e.world.refusals.add(
            "Invoices - this tenancy approves each invoice: name your shard in \$i.tenant, signed by the tenancy's " +
                "key (its gateway), or ask the tenancy to allow member-signed invoices",
        )
        val err = fails<VarnirException> { e.usdtInvoice() }
        assertEquals(VarnirErrorCode.CONTRACT_REJECTED, err.code)
        assertContains(err.message!!, "This identity belongs to a tenancy that does not allow member-signed invoices")
    }

    @Test
    fun `a member-signed retry finds its first invoice even after the tenancy turned memberSigned off`() {
        val e = env()
        e.member()
        val fixed = now() + 120_000
        e.world.loseReply = 1
        fails<VarnirException> { e.usdtInvoice(fixedExpireAt = fixed) }
        e.world.streams[tenant] = tenantMaster(memberSigned = false)
        val before = e.world.reads.size
        val invoice = e.usdtInvoice(fixedExpireAt = fixed)
        assertEquals(Invoices.idOf(e.umid(1)), invoice.id)
        assertEquals(1, e.world.sent.size)
        assertFalse(tenant in e.world.reads.drop(before), "with a token the tenancy is read only after the retry scan missed")
    }

    @Test
    fun `without a token a member refusal comes before any wallet is claimed`() {
        val e = env()
        e.member(tenantMaster(memberSigned = false))
        e.world.listed.clear()
        assertEquals(VarnirErrorCode.VALIDATION, fails<VarnirException> { e.usdtInvoice(newWallet = true) }.code)
        assertTrue(e.world.claimed.isEmpty())
    }

    @Test
    fun `a member-signed create enters at its tenancys family node and a hub one at the first node`() {
        val e = env()
        e.member()
        e.usdtInvoice()
        val nodes = e.client.config.ledgerNodes
        assertEquals(EntryNode.order(nodes, EntryNode.tenantEntryLabel(tenant)).first(), e.world.firstNodes.last())
        val h = env()
        h.oneWallet()
        h.create()
        assertEquals(nodes.first(), h.world.firstNodes.last())
    }
}
