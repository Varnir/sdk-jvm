package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The client's reads, and the two write outcomes that cost real money.
 *
 * The byte-level core is the part where being wrong means a REJECTED payment.
 * This is the part where being wrong means a DUPLICATED one.
 */
class ClientTest {

    // The plain state stream - `/console/stream/{identity}`. Balances,
    // pendingTreasury and key restrictions live here.
    private val identityStream = """{
        "layer2": {
            "TRX-NILE": { "#native": { "balance": "1500000" },
                          "TR7NHq":  { "balance": "2500000" },
                          "UNKNOWN": { "balance": "42" } },
            "tBNB":     { "#native": { "balance": "500000000000000000" } }
        },
        "restrictions": {
            "h2": { "scopes": ["send", "read"], "policy": { "perTx": "10" } }
        }
    }"""

    // The identity's SEPARATE `:stream` meta document - `meta.authorities`
    // only ever lives here, never on the plain state stream above.
    private val identityMeta = """{ "authorities": [
        { "public": "0xAABB", "type": "secp256k1", "stake": 100, "hash": "h1" },
        { "public": "0xCCDD", "type": "secp256k1", "stake": 0, "hash": "h2",
          "label": "agent", "expire": "2020-01-01T00:00:00Z" }
    ] }"""

    private val tokenRegistry = """{
        "tokens": { "TRX-NILE": { "TR7NHq": { "symbol": "USDT", "decimals": 6 } } }
    }"""

    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"

    private fun reads() = FakeTransport.byPath(
        "cfc6d4133fbe5ea99762c7b8dd9925074b158bf3ad24dc88cd2c5113f2dc02c0" to tokenRegistry,
        // Checked before the plain-stream route below: the meta path is
        // `.../id0%3Astream`, which also contains the plain route's fragment
        // ("/console/stream/id0"), so the more specific match must come first.
        "%3Astream" to identityMeta,
        "/console/stream/" to identityStream,
    )

    @Test
    fun `balances are decorated from the registry and the chain table`() {
        val balances = reads().client().getBalances()

        val native = balances.single { it.network == "TRX-NILE" && it.isNative }
        assertEquals("1500000", native.raw)
        assertEquals("TRX", native.symbol)
        assertEquals(6, native.decimals)
        assertEquals("1.5", native.amount)

        val token = balances.single { it.token == "TR7NHq" }
        assertEquals("USDT", token.symbol)
        assertEquals("2.5", token.amount)
    }

    @Test
    fun `an unknown token keeps an exact raw and refuses to guess a scale`() {
        // Rendering at a guessed scale is wrong by orders of magnitude, and a
        // balance is exactly the place that must not happen.
        val unknown = reads().client().getBalances().single { it.token == "UNKNOWN" }

        assertEquals("42", unknown.raw)
        assertNull(unknown.decimals)
        assertNull(unknown.amount)
    }

    @Test
    fun `a failed registry read degrades metadata rather than the balances`() {
        val transport = FakeTransport.byPath(
            "cfc6d4133fbe5ea99762c7b8dd9925074b158bf3ad24dc88cd2c5113f2dc02c0" to "<html>down</html>",
            "/console/stream/" to identityStream,
        )
        val balances = transport.client().getBalances()

        assertTrue(balances.isNotEmpty())
        assertEquals("2500000", balances.single { it.token == "TR7NHq" }.raw)
        // An unknown token's symbol falls back to the token key itself, as the reference's does.
        assertEquals("TR7NHq", balances.single { it.token == "TR7NHq" }.symbol)
        assertNull(balances.single { it.token == "TR7NHq" }.amount)
        // The native side still resolves: its decimals come from the chain
        // table, not the registry.
        assertEquals("1.5", balances.single { it.network == "TRX-NILE" && it.isNative }.amount)
    }

    @Test
    fun `ledger keys carry scopes, policy and expiry`() {
        val keys = reads().client().listLedgerKeys()

        val owner = keys.single { it.publicKey == "0xAABB" }
        assertTrue(owner.isOwner)
        assertNull(owner.expire)
        // Fails OPEN: no expire means never expires.
        assertFalse(owner.isExpired)

        val agent = keys.single { it.publicKey == "0xCCDD" }
        assertFalse(agent.isOwner)
        assertEquals(listOf("send", "read"), agent.scopes)
        assertNotNull(agent.policy)
        assertTrue(agent.isExpired)
    }

    @Test
    fun `a hash-less authority resolves its restrictions by sha256(public)`() {
        // Not every authority carries its own `hash` field. Varnir.Keys' commit()
        // keys `state.restrictions` on sha256(public) hex either way - the same
        // default ActiveCrypto.Hash.getHash(public) algorithm/encoding as the
        // ledger's own `authority.hash` - so an authority missing `hash` must
        // fall back to computing it, rather than reading as unrestricted.
        val transport = FakeTransport.byPath(
            "%3Astream" to """{ "authorities": [
                { "public": "0xEEFF", "type": "secp256k1", "stake": 1 }
            ] }""",
            "/console/stream/" to """{
                "restrictions": {
                    "dad9e70976c23d70f471fe6480bddd999aee1f4d1b991c257df7ec5b973df4a2":
                        { "scopes": ["send"], "policy": { "perTx": "10" } }
                }
            }""",
        )

        val key = transport.client().listLedgerKeys().single { it.publicKey == "0xEEFF" }
        assertEquals(listOf("send"), key.scopes)
        assertNotNull(key.policy)
    }

    @Test
    fun `an authority whose public key is not a string is dropped, not read as an empty key`() {
        // A malformed authority cannot be resolved to any restrictions key at
        // all, so it must be dropped entirely rather than reported with a
        // fabricated "" publicKey - which would read as some real, unrestricted
        // key rather than the garbage it actually is.
        val transport = FakeTransport.byPath(
            "%3Astream" to """{ "authorities": [
                { "public": 12345, "type": "secp256k1", "stake": 1 },
                { "public": "0xAABB", "type": "secp256k1", "stake": 100, "hash": "h1" }
            ] }""",
            "/console/stream/" to """{ "restrictions": {} }""",
        )

        val keys = transport.client().listLedgerKeys()
        assertFalse(keys.any { it.publicKey == "" })
        assertEquals(listOf("0xAABB"), keys.map { it.publicKey })
    }

    @Test
    fun `authorities come from the identity's own separate colon-stream document`() {
        // REGRESSION. Authorities live on `/console/stream/{id}:stream`, not on
        // the plain `/console/stream/{id}` state stream - a decoy top-level
        // `authorities` array on the PLAIN stream must be ignored, and the real
        // one, only reachable via the `:stream` read, must be what comes back.
        val transport = FakeTransport.byPath(
            "%3Astream" to identityMeta,
            "/console/stream/" to """{"authorities": [{"public": "0xDECOY", "stake": 100}]}""",
        )

        val keys = transport.client().listLedgerKeys()

        assertTrue(keys.any { it.publicKey == "0xAABB" })
        assertTrue(keys.any { it.publicKey == "0xCCDD" })
        assertFalse(keys.any { it.publicKey == "0xDECOY" })
    }

    @Test
    fun `a not-found colon-stream read fails closed rather than reporting no keys`() {
        // A node's not-found/error reply must not be read as "this identity has
        // no authorities" - that would silently hide every key on a bad read.
        val transport = FakeTransport.byPath(
            "%3Astream" to """{"notFound": true}""",
            "/console/stream/" to identityStream,
        )

        val exception = assertFailsWith<VarnirException> { transport.client().listLedgerKeys() }
        assertEquals(VarnirErrorCode.NOT_FOUND, exception.code)
    }

    @Test
    fun `a not-found plain-stream read also fails closed`() {
        // The other half of the join: a failed restrictions read must not
        // silently report every key as scope-less and policy-less either.
        val transport = FakeTransport.byPath(
            "%3Astream" to identityMeta,
            "/console/stream/" to """{"error": "stream not found"}""",
        )

        val exception = assertFailsWith<VarnirException> { transport.client().listLedgerKeys() }
        assertEquals(VarnirErrorCode.NOT_FOUND, exception.code)
    }

    @Test
    fun `identityExists is true only on an explicit exists field set to true`() {
        val transport = FakeTransport.byPath("/identity/" to """{"exists": true}""")
        assertTrue(transport.client().identityExists())
    }

    @Test
    fun `identityExists reads the exists endpoint, not the stream's own notFound shape`() {
        // REGRESSION. A missing identity's stream read answers
        // {"notFound":true,"code":"LEVEL_NOT_FOUND"} - no `error` key at all -
        // so checking `/console/stream/{id}` for the absence of `error` would
        // read a missing identity as existing.
        val transport = FakeTransport.byPath(
            "/identity/" to """{"notFound": true, "code": "LEVEL_NOT_FOUND"}""",
        )
        assertFalse(transport.client().identityExists())
    }

    @Test
    fun `identityExists is false when no gateway answers`() {
        val transport = FakeTransport.byPath()
        transport.downHosts = listOf("http")
        assertFalse(transport.client().identityExists())
    }

    @Test
    fun `a key is found across representations`() {
        val client = reads().client()
        assertNotNull(client.findLedgerKey("0xaabb"))
        assertNotNull(client.findLedgerKey("AABB"))
        assertNull(client.findLedgerKey("0xBEEF"))
    }

    @Test
    fun `a read client refuses to send and says why`() {
        val exception = assertFailsWith<VarnirException> {
            reads().client().send("niles", "1.5", "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH")
        }
        assertEquals(VarnirErrorCode.VALIDATION, exception.code)
        assertContains(exception.message!!, "private key")
    }

    @Test
    fun `a held send does NOT throw and reports itself unsettled`() {
        // The whole reason SendResult exists. Over the key's co-sign threshold
        // the ledger records a proposal instead of executing: a umid comes back
        // and nothing is raised, so code treating "did not throw" as "money
        // moved" reports a payment that has not happened.
        val transport = FakeTransport.byPath(
            "/console/stream/proposal1" to """{"requiresTreasury":"1","umid":"u9",
                "proposedBy":"h2","expiresAt":"2999-01-01T00:00:00Z","request":{}}""",
            "/" to """{"${'$'}umid":"u9","${'$'}summary":{"commit":1},
                "${'$'}streams":{"new":[{"id":"proposal1"}]}}""",
        )

        val result = transport.client(privateKey = testKey).send("niles", "1.5", "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH")

        assertEquals("u9", result.umid)
        assertTrue(result.held)
        assertFalse(result.settled)
        assertNotNull(result.proposal)
        assertFalse(result.proposal!!.isExpired)
    }

    @Test
    fun `an ordinary send creates streams too, so a new stream is not a hold`() {
        // requiresTreasury is the evidence of a hold, not the existence of a
        // created stream.
        val transport = FakeTransport.byPath(
            "/console/stream/ordinary1" to """{"someOtherDoc":true}""",
            "/" to """{"${'$'}umid":"u10","${'$'}summary":{"commit":1},
                "${'$'}streams":{"new":[{"id":"ordinary1"}]}}""",
        )

        val result = transport.client(privateKey = testKey).send("niles", "1.5", "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH")
        assertTrue(result.settled)
        assertNull(result.proposal)
    }

    @Test
    fun `a proposal read refuses volatile streams outright`() {
        // A bug that fed one of these into a read would put a key share on the
        // wire, so it is refused before any request is made.
        assertFailsWith<IllegalArgumentException> {
            reads().client().getTransferProposal("abc:volatile")
        }
    }

    @Test
    fun `an identity is derived without a network call`() {
        // The id is computable before the identity exists on the ledger, which
        // is what makes onboarding idempotent.
        val client = VarnirClient.forPublicKey(
            "0x02a1633cafcc01ebfb6d78e39f687a1f0995c62fc95f51ead10a02ee0be551b5dc"
        )
        assertEquals(
            "61b468b1e8dc361423d5a06f861c1c1ee1f5da2ab188d1104f4796859271f691",
            client.identity,
        )
    }

    @Test
    fun `a post-quantum private key cannot derive its own identity`() {
        // secp256k1 allows it; Falcon and ML-DSA do not. Saying so beats
        // failing later with a key-shaped error.
        assertFailsWith<IllegalArgumentException> {
            VarnirClient.forPrivateKey("falcon-512:AAAA:BBBB")
        }
    }

    @Test
    fun `an unknown contract role names what is available`() {
        val exception = assertFailsWith<IllegalArgumentException> {
            VarnirNetworks.get().contract("nope")
        }
        assertContains(exception.message!!, "cryptoTransfer")
    }
}
