package site.varnir.sdk

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `checkWallet`: the flow past its quote, which the shared vectors do not see
 * (NOT PINNED; transcribed from `wallet-check.ts` and `wallet-check-fetch.ts`).
 * The quote, the lists, the share link and every refusal mapping ARE pinned, by
 * `results.json`.
 */
class WalletCheckFlowTest {

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val address = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
    private val config = VarnirNetworks.get()
    private val quotePath = "/api/check/quote?depth=basic&identity=$identity"
    private val basicRef = "c1.bs00.1fy5dzpc0.AAAAAAAAAAAAAAAAAAAAAA.BBBBBBBBBBBBBBBBBBBBBB"
    private val committed = """{"${'$'}umid":"hold-umid","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[]}}"""

    /** A clock that never really waits: sleeping advances it. */
    private class FakeClock {
        var now = 1_700_000_000_000L
        val slept = mutableListOf<Long>()
        fun asClock() = WalletCheckClock(now = { now }, sleep = { slept.add(it); now += it })
    }

    private fun quoteBody(free: Boolean, ref: String = basicRef, depth: String = "basic", size: String = "small", multisig: Boolean = false) = """
        {"depth":"$depth","size":"$size","multisig":$multisig,"premium":false,"service":"check",
         "priceKeys":["${if (depth == "basic") "check.basic" else "check.deep.${size[0]}"}"],
         "breakdown":[{"key":"${if (depth == "basic") "check.basic" else "check.deep.${size[0]}"}","credits":20}],
         "price":20,"cap":1000,"ref":"$ref","notAfter":4070908800000,"holdMs":900000,
         "freeEligible":$free,"freeReason":${if (free) "null" else "\"used\""},"freeNextAt":null,"disclaimer":"An internal indicator, not advice."}
    """.trimIndent()

    private fun resultBody(free: Boolean, pending: Boolean = false, depth: String = "basic") = """
        {"id":"0123456789abcdef0123456789abcdef","report":{"v":1,"chain":"tron","address":"$address","depth":"$depth","generatedAt":1700000000000,
          "engineVersion":1,"score":{"value":72,"band":{"id":"normal","min":50,"label":"Normal"},"signals":[],"top3":[],"confidence":"high",
          "notEnoughHistory":false,"scoringVersion":1},"adjustment":null,
          "writer":{"walletType":{"kind":"personal","confidence":"high","why":"x"},"headline":"A wallet","facts":[],"patterns":[],"changes":[],"caveats":[]},
          "verification":{"spotChecks":3,"passed":3,"verified":true},"disclaimer":"d"},
         "score":72,"band":"normal","cached":false,"older":false,"checkedAt":1700000000000,"depth":"$depth","requestedDepth":"$depth",
         "price":${if (free) 0 else 20},"charged":${!free && !pending},"free":$free,"chargePending":$pending,"verified":true,"share":null,"disclaimer":"d"}
    """.trimIndent()

    /** TronGrid as a quiet account with no history. */
    private val quietChain = WalletCheckFetch { url, _ ->
        val body = when {
            url.contains("/transactions") -> """{"data":[],"meta":{}}"""
            else -> """{"data":[{"balance":100,"create_time":1600000000000}],"meta":{}}"""
        }
        WalletCheckHttpResponse(true, 200, JsonParser.parseString(body))
    }

    private fun client(
        t: Transport,
        clock: FakeClock = FakeClock(),
        cfg: NetworkConfig = config,
    ): VarnirClient {
        val c = VarnirClient(identity = identity, config = cfg, privateKey = privateKey, transport = t)
        c.walletCheckRetryDelayMs = 100
        c.walletCheckClock = clock.asClock()
        return c
    }

    private fun apiTransport(
        reads: Map<String, List<Reply>>,
        posts: Map<String, List<Reply>> = emptyMap(),
        ledger: List<String> = listOf(committed),
    ) = ScriptedTransport(config.apiBaseUrl, reads = reads, posts = posts, ledger = ledger)

    private fun ok(body: String, status: Int = 200) = Reply(status, body)

    @Test
    fun `a paid check quotes, reads the chain, holds credits with the owner key, then posts the check`() {
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = false)))),
        )
        val stages = mutableListOf<String>()
        val result = client(t).checkWallet(
            CheckWalletOptions(address, fetch = quietChain, onProgress = { stages.add(it.stage) }),
        )

        assertEquals(listOf("quote", "read", "hold", "check"), stages.distinct())
        assertEquals(72, result.score)
        assertEquals(basicRef, result.ref)
        assertEquals(false, result.free)

        // The hold: Varnir.Plans holdService, signed by the identity, `$r.config` the plans config stream.
        val hold = JsonParser.parseString(t.seen.single { it.base == "ledger" }.body!!).asJsonObject.getAsJsonObject("\$tx")
        assertEquals("holdService", hold.get("\$entry").asString)
        assertEquals(config.contractRef("plans"), hold.get("\$contract").asString)
        val owner = hold.getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals(identity, owner.get("\$stream").asString)
        assertEquals("check", owner.get("service").asString)
        assertEquals(listOf("check.basic"), owner.getAsJsonArray("priceKeys").map { it.asString })
        assertEquals(20, owner.get("credits").asInt)
        assertEquals(basicRef, owner.get("ref").asString)
        assertEquals(4070908800000L, owner.get("notAfter").asLong)
        assertEquals(JsonObject(), hold.getAsJsonObject("\$o"))
        assertEquals(config.contract("plansConfig"), hold.getAsJsonObject("\$r").get("config").asString)

        // The run: POST /api/check with {owner, depth, ref, upload}, signed over "POST /api/check".
        val post = t.seen.single { it.verb == "POST" && it.path == "/api/check" }
        val body = JsonParser.parseString(post.body!!).asJsonObject
        assertEquals(listOf("owner", "depth", "ref", "upload"), body.keySet().toList())
        assertEquals(identity, body.get("owner").asString)
        assertEquals("tron", body.getAsJsonObject("upload").get("chain").asString)
        assertEquals(address, body.getAsJsonObject("upload").get("address").asString)
        assertEquals(listOf("X-Varnir-Api-Key", "X-Varnir-Signature", "X-Varnir-Timestamp", "content-type"), post.headerNames)
    }

    @Test
    fun `a free check places no hold`() {
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = true)))),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = true)))),
        )
        val result = client(t).checkWallet(CheckWalletOptions(address, fetch = quietChain))
        assertEquals(true, result.free)
        assertTrue(t.seen.none { it.base == "ledger" }, "no hold while free")
    }

    @Test
    fun `maxPrice refuses before the chain is read, unless the check is free`() {
        var reads = 0
        val counting = WalletCheckFetch { url, h -> reads++; quietChain.get(url, h) }
        val t = apiTransport(reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))))
        val error = assertFailsWith<PriceTooHighException> {
            client(t).checkWallet(CheckWalletOptions(address, maxPrice = 10, fetch = counting))
        }
        assertEquals(VarnirErrorCode.PRICE_TOO_HIGH, error.code)
        assertEquals(20, error.price)
        assertEquals(10, error.maxPrice)
        assertEquals(0, reads, "the chain was not read")
        assertTrue(t.seen.none { it.base == "ledger" })

        val free = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = true)))),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = true)))),
        )
        assertEquals(72, client(free).checkWallet(CheckWalletOptions(address, maxPrice = 1, fetch = quietChain)).score)
    }

    @Test
    fun `a retry with a ref posts first and places the hold only when the backend says it is missing`() {
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))),
            posts = mapOf(
                "/api/check" to listOf(
                    ok("""{"error":"hold_missing","message":"no hold"}""", 409),
                    ok(resultBody(free = false)),
                ),
            ),
        )
        val result = client(t).checkWallet(CheckWalletOptions(address, ref = basicRef, fetch = quietChain))
        assertEquals(72, result.score)
        val order = t.seen.map { if (it.base == "ledger") "hold" else it.verb + " " + it.path.substringBefore('?') }
        assertEquals(listOf("GET /api/check/quote", "POST /api/check", "hold", "POST /api/check"), order.filter { !it.startsWith("GET /api/check/chain") })
        assertEquals(1, t.seen.count { it.base == "ledger" })
    }

    @Test
    fun `a hold that is still not visible is retried with growing waits, then surfaces`() {
        val clock = FakeClock()
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))),
            posts = mapOf("/api/check" to listOf(ok("""{"error":"hold_missing","message":"no hold"}""", 409))),
        )
        val error = assertFailsWith<WalletCheckException> {
            client(t, clock).checkWallet(CheckWalletOptions(address, fetch = quietChain))
        }
        assertEquals(VarnirErrorCode.HOLD_REJECTED, error.code)
        assertEquals(basicRef, error.ref)
        // The hold was placed once; then three waits of 100 ms * (attempt + 1) before giving up.
        assertEquals(1, t.seen.count { it.base == "ledger" })
        assertEquals(listOf(100L, 200L, 300L), clock.slept.filter { it % 100L == 0L && it <= 300L })
    }

    @Test
    fun `a resumed check counts the lazy hold pass as an attempt, as the reference's loop does`() {
        val clock = FakeClock()
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))),
            posts = mapOf("/api/check" to listOf(ok("""{"error":"hold_missing","message":"no hold"}""", 409))),
        )
        assertFailsWith<WalletCheckException> {
            client(t, clock).checkWallet(CheckWalletOptions(address, ref = basicRef, fetch = quietChain))
        }
        // attempt 0 places the hold, so only attempts 1 and 2 sleep (2x, 3x); 4 POSTs in all.
        assertEquals(listOf(200L, 300L), clock.slept.filter { it % 100L == 0L && it <= 300L })
        assertEquals(4, t.seen.count { it.verb == "POST" && it.path == "/api/check" })
    }

    @Test
    fun `getBalances logs a book it cannot read`() {
        val log = java.util.logging.Logger.getLogger("site.varnir.sdk.ReservedGuard")
        val records = mutableListOf<String>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) { records.add(r.message) }
            override fun flush() {}
            override fun close() {}
        }
        log.addHandler(handler)
        try {
            val t = apiTransport(reads = mapOf("/console/stream/$identity" to listOf(ok("""{"layer2":{}}"""))))
            assertEquals(false, client(t).getBalances().any { it.reservedKnown })
        } finally {
            log.removeHandler(handler)
        }
        assertTrue(records.any { it.contains("getBalances") }, records.toString())
    }

    @Test
    fun `a 202 or a pending charge is ChargePending, carrying the result and the ref`() {
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = true)))),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = true, pending = false), 202))),
        )
        val error = assertFailsWith<ChargePendingException> { client(t).checkWallet(CheckWalletOptions(address, fetch = quietChain)) }
        assertEquals(VarnirErrorCode.CHARGE_PENDING, error.code)
        assertEquals(WalletCheckRetry.SAME_REF, error.retry)
        assertEquals("0123456789abcdef0123456789abcdef", error.id)
        assertEquals(basicRef, error.ref)
        assertTrue(error.retryable)
    }

    @Test
    fun `a report about another address is a malformed answer, not a result`() {
        val other = resultBody(free = true).replace(address, "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf")
        val t = apiTransport(
            reads = mapOf(quotePath to listOf(ok(quoteBody(free = true)))),
            posts = mapOf("/api/check" to listOf(ok(other))),
        )
        val error = assertFailsWith<WalletCheckException> { client(t).checkWallet(CheckWalletOptions(address, fetch = quietChain)) }
        assertEquals(VarnirErrorCode.CHECK_UNAVAILABLE, error.code)
        assertEquals("malformed_response", error.serverCode)
        assertEquals(basicRef, error.ref)
    }

    @Test
    fun `a ledger refusal of the hold is typed, and an unreachable ledger keeps the ref for a retry`() {
        fun failing(message: String): WalletCheckException {
            val t = apiTransport(
                reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))),
                ledger = listOf("""{"${'$'}summary":{"commit":0,"errors":["$message"]}}"""),
            )
            return assertFailsWith { client(t).checkWallet(CheckWalletOptions(address, fetch = quietChain)) }
        }
        assertEquals(VarnirErrorCode.INSUFFICIENT_CREDITS, failing("Varnir.Plans: not enough credits").code)
        assertEquals(VarnirErrorCode.QUOTE_EXPIRED, failing("Varnir.Plans: hold request expired").code)
        assertEquals(VarnirErrorCode.RATE_LIMITED, failing("Varnir.Plans: too many holds may be open at once").code)
        assertEquals(VarnirErrorCode.CHECK_NOT_ENABLED, failing("Varnir.Plans: check is switched off").code)
        assertEquals(VarnirErrorCode.HOLD_REJECTED, failing("Varnir.Plans: something else").code)

        val dead = apiTransport(reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))), ledger = emptyList())
        val e = assertFailsWith<WalletCheckException> { client(dead).checkWallet(CheckWalletOptions(address, fetch = quietChain)) }
        assertEquals(VarnirErrorCode.CHECK_UNAVAILABLE, e.code)
        assertEquals("ledger", e.serverCode)
        assertEquals(WalletCheckRetry.SAME_REF, e.retry)
        assertEquals(basicRef, e.ref)
    }

    @Test
    fun `TronGrid rate limiting sends this and every later read through the signed proxy`() {
        val chainCalls = mutableListOf<String>()
        val limited = WalletCheckFetch { url, h ->
            chainCalls.add(url)
            WalletCheckHttpResponse(false, 429, null)
        }
        val proxyAccount = """{"data":[{"balance":100}],"meta":{"links":{"next":"https://api.test/api/check/chain/v1/accounts/$address/transactions/trc20?limit=1&identity=$identity"}}}"""
        val proxied = "/api/check/chain/v1/accounts/$address?identity=$identity"
        val t = apiTransport(
            reads = mapOf(
                quotePath to listOf(ok(quoteBody(free = true))),
                proxied to listOf(ok(proxyAccount)),
            ),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = true)))),
        )
        // Every proxied read other than the account answers an empty page.
        val transport = object : Transport() {
            override fun apiExchange(method: String, url: String, headers: Map<String, String>, body: String?, timeout: java.time.Duration): ApiAnswer {
                val path = url.removePrefix(config.apiBaseUrl)
                if (path.startsWith("/api/check/chain/") && path != proxied) {
                    t.seen.add(Seen(method, "api", path, null, headers.keys.sorted()))
                    return ApiAnswer(200, """{"data":[],"meta":{}}""")
                }
                return t.apiExchange(method, url, headers, body, timeout)
            }

            override fun sendOnce(baseUrl: String, path: String, body: String) = t.sendOnce(baseUrl, path, body)
        }
        val result = client(transport).checkWallet(CheckWalletOptions(address, fetch = limited))
        assertEquals(72, result.score)

        // TronGrid was asked once (the account, refused with 429); everything else went via the proxy.
        assertEquals(1, chainCalls.size)
        val proxyPaths = t.seen.filter { it.path.startsWith("/api/check/chain/") }.map { it.path }
        assertTrue(proxyPaths.size >= 3, proxyPaths.toString())
        assertTrue(proxyPaths.all { it.contains("identity=$identity") })
        val signed = t.seen.first { it.path == proxied }
        assertEquals(listOf("X-Varnir-Api-Key", "X-Varnir-Signature", "X-Varnir-Timestamp"), signed.headerNames)
    }

    @Test
    fun `a deep dive is re-quoted at the size and signer count the read found`() {
        val deepSmall = "c1.ds00.1fy5dzpc0.AAAAAAAAAAAAAAAAAAAAAA.BBBBBBBBBBBBBBBBBBBBBB"
        val deepMediumMulti = "c1.dm10.1fy5dzpc0.AAAAAAAAAAAAAAAAAAAAAA.BBBBBBBBBBBBBBBBBBBBBB"
        val first = "/api/check/quote?depth=deep&size=small&multisig=0&premium=0&identity=$identity"
        val second = "/api/check/quote?depth=deep&size=medium&multisig=1&premium=0&identity=$identity"
        val t = apiTransport(
            reads = mapOf(
                first to listOf(ok(quoteBody(false, deepSmall, "deep", "small"))),
                second to listOf(ok(quoteBody(false, deepMediumMulti, "deep", "medium", multisig = true))),
            ),
            posts = mapOf("/api/check" to listOf(ok(resultBody(free = false, depth = "deep")))),
        )
        val chain = WalletCheckFetch { url, _ ->
            val body = when {
                url.contains("/trc20") -> {
                    val rows = (1..1001).joinToString(",") { i ->
                        val txid = i.toString(16).padStart(64, '0')
                        """{"type":"Transfer","transaction_id":"$txid","block_timestamp":1699999999000,""" +
                            """"token_info":{"address":"TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf"},"from":"$address","to":"TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf","value":"1"}"""
                    }
                    """{"data":[$rows],"meta":{}}"""
                }
                url.contains("/transactions") -> """{"data":[],"meta":{}}"""
                url.endsWith("/v1/accounts/$address") ->
                    """{"data":[{"balance":1,"owner_permission":{"threshold":2,"keys":[{"address":"$address","weight":1},{"address":"TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf","weight":1}]}}],"meta":{}}"""
                else -> """{"data":[],"meta":{}}"""
            }
            WalletCheckHttpResponse(true, 200, JsonParser.parseString(body))
        }
        val result = client(t).checkWallet(CheckWalletOptions(address, depth = WalletCheckDepth.DEEP, fetch = chain))
        assertEquals(WalletCheckDepth.DEEP, result.depth)
        assertEquals(listOf(first, second), t.seen.filter { it.path.startsWith("/api/check/quote") }.map { it.path })
        val owner = JsonParser.parseString(t.seen.single { it.base == "ledger" }.body!!).asJsonObject
            .getAsJsonObject("\$tx").getAsJsonObject("\$i").getAsJsonObject("owner")
        assertEquals(deepMediumMulti, owner.get("ref").asString, "the hold is signed against the re-quoted ref")
    }

    @Test
    fun `options are validated before anything is sent`() {
        val t = apiTransport(reads = emptyMap())
        val c = client(t)
        val bad = listOf(
            CheckWalletOptions("not-an-address"),
            CheckWalletOptions(address, maxPrice = 0),
            CheckWalletOptions(address, premium = true),
            CheckWalletOptions(address, ref = "nonsense"),
            CheckWalletOptions(address, ref = basicRef, depth = WalletCheckDepth.DEEP),
        )
        for (options in bad) {
            assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { c.checkWallet(options) }.code, options.toString())
        }
        assertTrue(t.seen.isEmpty())
    }

    @Test
    fun `a network without Plans ids is CHECK_NOT_ENABLED, and a read client cannot check`() {
        val bare = config.copy(contracts = config.contracts - "plans" - "plansConfig")
        val e = assertFailsWith<WalletCheckException> { client(apiTransport(emptyMap()), cfg = bare).checkWallet(CheckWalletOptions(address)) }
        assertEquals(VarnirErrorCode.CHECK_NOT_ENABLED, e.code)
        assertEquals(WalletCheckRetry.NEVER, e.retry)

        val readOnly = VarnirClient(identity = identity, config = config, transport = apiTransport(emptyMap()))
        assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { readOnly.quoteWalletCheck() }.code)
    }

    @Test
    fun `a cancelled check stops before anything is sent`() {
        val t = apiTransport(reads = emptyMap())
        assertFailsWith<WalletCheckCancelledException> {
            client(t).checkWallet(CheckWalletOptions(address, isCancelled = { true }))
        }
        assertTrue(t.seen.isEmpty())

        // Cancelled after the quote: nothing is held, and the cancellation carries no ref yet.
        var calls = 0
        val later = apiTransport(reads = mapOf(quotePath to listOf(ok(quoteBody(free = false)))))
        assertFailsWith<WalletCheckCancelledException> {
            client(later).checkWallet(CheckWalletOptions(address, fetch = quietChain, isCancelled = { calls++ >= 2 }))
        }
        assertTrue(later.seen.none { it.base == "ledger" })
        assertNotNull(calls)
    }

    @Test
    fun `the chain reader keeps the address's own permissions, and a time budget returns what was read as partial`() {
        val clock = FakeClock()
        // Every request takes the whole 20 s budget after the account.
        var served = 0
        val slow = WalletCheckFetch { url, _ ->
            served++
            clock.now += if (served == 1) 0 else 30_000
            val body = if (url.endsWith("/v1/accounts/$address")) """{"data":[{"balance":5}],"meta":{}}""" else """{"data":[],"meta":{}}"""
            WalletCheckHttpResponse(true, 200, JsonParser.parseString(body))
        }
        val upload = fetchTronUpload(
            address, WalletCheckDepth.BASIC, WalletCheckChain.TRON, slow, clock.asClock(), WalletCheckFetchOptions(), { false }, null,
        )
        assertEquals(true, upload.get("partial").asBoolean)
        assertEquals("5", upload.getAsJsonObject("account").get("balance_sun").asString)
        // No permissions came back, so the address is its own owner key.
        val owner = upload.getAsJsonObject("account").getAsJsonObject("owner")
        assertEquals(address, owner.getAsJsonArray("keys")[0].asJsonObject.get("address").asString)
    }
}
