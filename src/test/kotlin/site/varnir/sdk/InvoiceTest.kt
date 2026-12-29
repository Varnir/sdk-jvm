package site.varnir.sdk

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `createScannerInvoice(newWallets, ...)`: a scanner-only invoice on brand-new wallets of its
 * own, mirroring the TypeScript reference's scanner-only `createInvoice({newWallets})`.
 *
 * Gateway claims and the AssignOwner submits go through [FakeTransport]; the
 * signed scanner POST goes over real HTTP to a loopback server, since
 * `apiSigned` has no transport seam - so what is asserted is the exact body
 * that went on the wire.
 */
class InvoiceTest {

    private val ownKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val identity = Keys.computeIdentity(Signing.publicKeyForPrivateKey(ownKey))
    private val committed = """{"${'$'}umid":"u1","${'$'}summary":{"total":3,"vote":3,"commit":1},"${'$'}streams":{"new":[]}}"""

    private lateinit var server: HttpServer
    private val invoiceBodies = mutableListOf<String>()

    /** How many leading invoice POSTs are refused as "not indexed yet". */
    @Volatile private var refuseFirst = 0

    /** What an accepted invoice POST answers. */
    @Volatile private var accepted = """{"id":"INV1","url":"/pay/INV1"}"""

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/invoices") { exchange ->
            val count = synchronized(invoiceBodies) {
                invoiceBodies.add(exchange.requestBody.readBytes().decodeToString())
                invoiceBodies.size
            }
            val refused = count <= refuseFirst
            val reply = (
                if (refused) """{"error":"Every wallet must belong to this identity."}"""
                else accepted
                ).toByteArray()
            exchange.sendResponseHeaders(if (refused) 400 else 200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private fun transport() = FakeTransport { path, _ ->
        when {
            path.startsWith("/pregen-pool/claim/sep/") ->
                """{"id":"WSEP","address":"0x52908400098527886E0F7030069857D2E4169EE7","key_method":"standard"}"""
            path.startsWith("/pregen-pool/claim/niles/") ->
                """{"id":"WNILE","address":"TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH","key_method":"standard"}"""
            else -> committed
        }
    }

    private fun client(transport: FakeTransport) = VarnirClient(
        identity = identity,
        config = VarnirNetworks.get(VarnirNetworks.TESTNET)
            .pointedAt(apiBaseUrl = "http://127.0.0.1:${server.address.port}"),
        privateKey = ownKey,
        transport = transport,
    )

    @Test
    fun `an invoice request lost after the wallets were assigned names the wallet`() {
        server.stop(0)
        val e = assertFailsWith<VarnirException> {
            client(transport()).createScannerInvoice(NewInvoiceWallets(listOf("niles")), "x", "1")
        }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, e.code)
        assertEquals(false, e.retryable)
        assertEquals("WNILE", e.walletId)
    }

    @Test
    fun `an answer with no invoice in it names the wallet`() {
        accepted = "{}"
        val e = assertFailsWith<VarnirException> {
            client(transport()).createScannerInvoice(NewInvoiceWallets(listOf("niles")), "x", "1")
        }
        assertEquals(false, e.retryable)
        assertEquals("WNILE", e.walletId)
    }

    @Test
    fun `an interrupt while the wallet index lags names the wallet and keeps the interrupt flag`() {
        refuseFirst = Int.MAX_VALUE
        val client = client(transport()).also { it.invoiceWalletRetryDelayMs = 30_000 }
        var error: Throwable? = null
        var flag = false
        val caller = Thread {
            error = runCatching {
                client.createScannerInvoice(NewInvoiceWallets(listOf("niles")), "x", "1")
            }.exceptionOrNull()
            flag = Thread.currentThread().isInterrupted
        }
        caller.start()
        while (caller.isAlive && caller.state != Thread.State.TIMED_WAITING) Thread.sleep(5)
        while (synchronized(invoiceBodies) { invoiceBodies.isEmpty() }) Thread.sleep(5)
        Thread.sleep(100)
        caller.interrupt()
        caller.join(10_000)
        val e = error as VarnirException
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, e.code)
        assertEquals(false, e.retryable)
        assertEquals("WNILE", e.walletId)
        assertTrue(e.cause is InterruptedException && flag)
    }

    @Test
    fun `new wallets get one wallet per distinct chain and mark the body last`() {
        val transport = transport()
        // "SEP" is sep's ledger code: the same chain, so one wallet.
        val invoice = client(transport).createScannerInvoice(
            NewInvoiceWallets(listOf("sep", "niles", "SEP")), "Invoice 1", "1.5", currency = "USDT",
        )

        val claims = transport.requests.filter { it.contains("/pregen-pool/claim/") }
        assertEquals(2, claims.size, "$claims")
        assertTrue(claims[0].contains("/pregen-pool/claim/sep/") && claims[0].endsWith("/standard?identity=$identity"), claims[0])
        assertTrue(claims[1].contains("/pregen-pool/claim/niles/"), claims[1])
        val assigns = transport.bodies.filter { it.contains("\$tx") }
        assertEquals(1, assigns.size, "one AssignOwner for both wallets")
        assertTrue(
            assigns[0].contains(""""${'$'}o":{"wallet":{"${'$'}stream":"WSEP"},"wallet2":{"${'$'}stream":"WNILE"}}"""),
            assigns[0],
        )

        assertEquals(
            listOf(
                """{"owner":"$identity","walletIds":["WSEP","WNILE"],"name":"Invoice 1","amount":"1.5",""" +
                    """"currency":"USDT","newWallets":true}""",
            ),
            invoiceBodies,
        )
        assertEquals(listOf("WSEP", "WNILE"), invoice.wallets?.map { it.id })
    }

    private fun rejected(error: String) =
        """{"${'$'}summary":{"total":4,"vote":0,"commit":0,"errors":["$error"]}}"""

    /**
     * Each claim hands out a fresh id (`WSEP1`, `WNILE2`...), as the gateway's
     * lease does; the first [refusals] AssignOwner submits are refused with
     * [error].
     */
    private fun leasingTransport(refusals: Int, error: String = "Key already assigned"): FakeTransport {
        var claims = 0
        var sends = 0
        return FakeTransport { path, _ ->
            when {
                path.startsWith("/pregen-pool/claim/sep/") ->
                    """{"id":"WSEP${++claims}","address":"0x52908400098527886E0F7030069857D2E4169EE7"}"""
                path.startsWith("/pregen-pool/claim/niles/") ->
                    """{"id":"WNILE${++claims}","address":"TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"}"""
                else -> if (++sends <= refusals) rejected(error) else committed
            }
        }
    }

    @Test
    fun `a key already assigned refusal is retried with fresh claims`() {
        val transport = leasingTransport(refusals = 1)
        val invoice = client(transport).createScannerInvoice(
            NewInvoiceWallets(listOf("sep", "niles")), "Invoice 1", "1.5", currency = "USDT",
        )

        assertEquals(4, transport.requests.count { it.contains("/pregen-pool/claim/") }, "every wallet re-claimed")
        val assigns = transport.bodies.filter { it.contains("\$tx") }
        assertEquals(2, assigns.size)
        assertTrue(assigns[1].contains(""""wallet":{"${'$'}stream":"WSEP3"},"wallet2":{"${'$'}stream":"WNILE4"}"""), assigns[1])
        assertEquals(listOf("WSEP3", "WNILE4"), invoice.wallets?.map { it.id })
        assertTrue(invoiceBodies.single().contains(""""walletIds":["WSEP3","WNILE4"]"""), invoiceBodies.single())
    }

    @Test
    fun `three key already assigned refusals give up with the error`() {
        val transport = leasingTransport(refusals = 3)
        val error = assertFailsWith<LedgerRejectionException> {
            client(transport).createScannerInvoice(NewInvoiceWallets(listOf("sep", "niles")), "Invoice 1", "1.5", currency = "USDT")
        }
        assertEquals("Key already assigned", error.message)
        assertEquals(3, transport.bodies.count { it.contains("\$tx") })
        assertTrue(invoiceBodies.isEmpty())
    }

    @Test
    fun `any other refusal is not retried`() {
        val transport = leasingTransport(refusals = 3, error = "Input Signature Incorrect")
        val error = assertFailsWith<LedgerRejectionException> {
            client(transport).createScannerInvoice(NewInvoiceWallets(listOf("sep", "niles")), "Invoice 1", "1.5", currency = "USDT")
        }
        assertEquals("Input Signature Incorrect", error.message)
        assertEquals(1, transport.bodies.count { it.contains("\$tx") })
        assertTrue(invoiceBodies.isEmpty())
    }

    @Test
    fun `an invoice refused for an unindexed new wallet is re-signed and retried`() {
        refuseFirst = 1
        val client = client(transport()).also { it.invoiceWalletRetryDelayMs = 0 }
        val invoice = client.createScannerInvoice(NewInvoiceWallets(listOf("niles")), "Invoice 1", "1.5")
        assertEquals(2, invoiceBodies.size)
        assertEquals(invoiceBodies[0], invoiceBodies[1])
        assertEquals("INV1", invoice.id)
        assertEquals(listOf("WNILE"), invoice.wallets?.map { it.id })
    }

    @Test
    fun `existing wallets are never retried`() {
        refuseFirst = 100
        assertFailsWith<VarnirException> { client(transport()).createScannerInvoice(listOf("W1"), "Invoice 1", "1.5") }
        assertEquals(1, invoiceBodies.size)
    }

    @Test
    fun `the key method reaches the claim`() {
        val transport = transport()
        client(transport).createScannerInvoice(NewInvoiceWallets(listOf("niles"), "mpc-tss"), "Invoice 1", "1.5")
        assertTrue(transport.requests.first().endsWith("/mpc-tss?identity=$identity"), transport.requests.first())
    }

    @Test
    fun `a plan refusal stops the claim at the first gateway`() {
        val refusal = "The Free plan allows 1 Standard wallet on SEP."
        val transport = FakeTransport { _, _ -> """{"code":"plan_limit","over":true,"error":"$refusal"}""" }
        val error = assertFailsWith<VarnirException> { client(transport).createWallet("niles") }
        assertEquals(VarnirErrorCode.PLAN_LIMIT, error.code)
        assertEquals(refusal, error.message)
        assertEquals(1, transport.requests.size, "${transport.requests}")
    }

    @Test
    fun `existing wallets send no newWallets key`() {
        val transport = transport()
        val invoice = client(transport).createScannerInvoice(listOf("W1"), "Invoice 1", "1.5")
        assertTrue(transport.requests.isEmpty())
        assertEquals(
            listOf("""{"owner":"$identity","walletIds":["W1"],"name":"Invoice 1","amount":"1.5","currency":"native"}"""),
            invoiceBodies,
        )
        assertNull(invoice.wallets)
    }

    @Test
    fun `native with two chains is refused before any wallet is created`() {
        val transport = transport()
        val client = client(transport)
        val error = assertFailsWith<IllegalArgumentException> {
            client.createScannerInvoice(NewInvoiceWallets(listOf("sep", "niles")), "Invoice 1", "1.5")
        }
        assertTrue(error.message!!.contains("A native-coin invoice belongs to one network"), error.message)
        assertFailsWith<IllegalArgumentException> {
            client.createScannerInvoice(NewInvoiceWallets(emptyList()), "Invoice 1", "1.5")
        }
        assertTrue(transport.requests.isEmpty() && transport.bodies.isEmpty())
        assertTrue(invoiceBodies.isEmpty())
    }
}
