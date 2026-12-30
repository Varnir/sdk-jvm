package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The guards that protect against an apparent SUCCESS.
 *
 * Every one of these is a convenience rather than the enforcement - the
 * contracts re-check all of it. What they protect is the quality of the
 * failure, and two of them guard against a transaction that resolves happily
 * while changing nothing.
 */
class ClientGuardsTest {

    private val ownerKey = "0x02a1633cafcc01ebfb6d78e39f687a1f0995c62fc95f51ead10a02ee0be551b5dc"
    private val ownerIdentity = Keys.computeIdentity(ownerKey)
    private val testKey = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d"
    private val otherKey = "0x03deadbeef"

    // The identity's SEPARATE `:stream` meta document - authorities live here,
    // never on the plain state stream below. Routed on its own fragment (see
    // `clientFor`) so a test cannot pass by reading authorities off the wrong
    // document, as the Python SDK's tests/test_client_tiers.py's `_meta`/
    // `_stream` split guards against too.
    private fun metaWith(authorities: String) = """{"authorities":[$authorities]}"""

    // The identity's plain state stream - restrictions (scopes/policy) live
    // here, joined onto the meta doc's authorities by key hash.
    private fun streamDoc(restrictions: String = "{}") = """{"restrictions":$restrictions}"""

    private val ownerAndPermanentAgent = metaWith(
        """{"public":"$ownerKey","type":"secp256k1","stake":100,"hash":"h1"},
           {"public":"$otherKey","type":"secp256k1","stake":1,"hash":"h2"}"""
    )

    private fun clientFor(meta: String, identity: String = "id0", stream: String = streamDoc()) =
        FakeTransport.byPath(
            // Checked before the plain-stream fragment below: the meta path is
            // `.../id0%3Astream`, which also contains "/console/stream/", so the
            // more specific match must come first.
            "%3Astream" to meta,
            "/console/stream/" to stream,
        ).client(identity = identity, privateKey = testKey)

    // -- key expiry -----------------------------------------------------------

    @Test
    fun `an expiry without a timezone is refused`() {
        // A zone-less instant is read as each node's LOCAL time, so two nodes in
        // different zones lapse the key at different moments and vote
        // differently on one signature. A consensus split on a timer.
        val exception = assertFailsWith<VarnirException> {
            clientFor(ownerAndPermanentAgent).addKey(
                AddKeyOptions(publicKey = otherKey, expire = "2030-01-01T00:00:00")
            )
        }
        assertEquals(VarnirErrorCode.VALIDATION, exception.code)
        assertContains(exception.message!!, "zone")
    }

    @Test
    fun `an expiry in the past is refused`() {
        val exception = assertFailsWith<VarnirException> {
            clientFor(ownerAndPermanentAgent).addKey(
                AddKeyOptions(publicKey = otherKey, expire = "2020-01-01T00:00:00Z")
            )
        }
        assertContains(exception.message!!, "past")
    }

    @Test
    fun `the owner key cannot be given an expiry`() {
        // Re-keying is owner-signed, so once the owner key lapsed nothing could
        // ever re-key the identity.
        val exception = assertFailsWith<VarnirException> {
            clientFor(ownerAndPermanentAgent, ownerIdentity).addKey(
                AddKeyOptions(publicKey = ownerKey, expire = "2030-01-01T00:00:00Z")
            )
        }
        assertContains(exception.message!!, "owner key")
    }

    @Test
    fun `the owner key cannot be added again, in any role`() {
        // Adding an attached key REPLACES it, so this would leave the identity
        // with no owner. The key it was computed from is the owner's, and so is
        // the key that signs the change.
        val signer = Signing.publicKeyForPrivateKey(testKey)
        for (role in KeyRole.values().filter { it != KeyRole.OWNER }) {
            for ((identity, publicKey) in listOf(
                ownerIdentity to ownerKey,
                "id0" to signer,
                "id0" to signer.substring(2).uppercase(),
            )) {
                val transport = FakeTransport.byPath(
                    "/" to """{"${'$'}umid":"u1","${'$'}summary":{"commit":1}}""",
                )
                val exception = assertFailsWith<VarnirException> {
                    transport.client(identity = identity, privateKey = testKey)
                        .addKey(AddKeyOptions(publicKey = publicKey, role = role))
                }
                assertEquals(VarnirErrorCode.VALIDATION, exception.code)
                assertContains(exception.message!!, "own stake-100 owner key")
                assertEquals(0, transport.requests.size)
            }
        }
    }

    @Test
    fun `expiring the last permanent key is refused`() {
        // THE lockout invariant. At least one authority must carry no `expire`
        // field at all - a far-future date does not count, because it still
        // lapses. Re-adding a key REPLACES it (Activeledger dedupes by key
        // hash), so it cannot be its own permanent survivor.
        val everyoneElseExpires = metaWith(
            """{"public":"$otherKey","type":"secp256k1","stake":1,"hash":"h1",
                "expire":"2030-01-01T00:00:00Z"},
               {"public":"0x04cafe","type":"secp256k1","stake":1,"hash":"h2"}"""
        )

        val exception = assertFailsWith<VarnirException> {
            clientFor(everyoneElseExpires).addKey(
                AddKeyOptions(publicKey = "0x04cafe", expire = "2031-01-01T00:00:00Z")
            )
        }
        assertContains(exception.message!!, "lock the identity out")
    }

    @Test
    fun `a gateway that cannot answer defers rather than refusing`() {
        // A failed read is not evidence of a lockout. The contract makes this
        // same check authoritatively, so deferring is safe - and refusing here
        // would break legitimate calls whenever a node is having a bad day.
        val transport = FakeTransport.byPath(
            "/console/stream/" to "<html>gateway down</html>",
            "/" to """{"${'$'}umid":"u1","${'$'}summary":{"commit":1}}""",
        )

        val umid = transport.client(privateKey = testKey).addKey(
            AddKeyOptions(publicKey = otherKey, expire = "2030-01-01T00:00:00Z")
        )
        assertEquals("u1", umid)
    }

    // -- policy and roles -----------------------------------------------------

    @Test
    fun `a periodCap without a window is refused`() {
        // The contract stores restrictions verbatim, so this rule would be
        // written on-ledger and then never rate-limit anything - a spend policy
        // that reads as enforcing and is not.
        val policy = SpendPolicy(mapOf("TRX-NILE:#native" to AssetRule(periodCap = "1000000")))

        val exception = assertFailsWith<VarnirException> {
            clientFor(ownerAndPermanentAgent).addKey(
                AddKeyOptions(publicKey = otherKey, policy = policy)
            )
        }
        assertContains(exception.message!!, "windowMs")
    }

    @Test
    fun `a threshold on a key that cannot confirm is refused`() {
        // The threshold is a property of the identity, set when a CONFIRMING key
        // is added. Accepting it here would look like arming a control that was
        // never armed.
        for (role in listOf(KeyRole.PROPOSER, KeyRole.READONLY, KeyRole.OFFLEDGER)) {
            assertFailsWith<VarnirException>("role $role") {
                clientFor(ownerAndPermanentAgent).addKey(
                    AddKeyOptions(publicKey = otherKey, role = role, approvalThreshold = "0")
                )
            }
        }
    }

    @Test
    fun `the owner key cannot be removed`() {
        // Varnir.Keys' remove branch only matches stake != 100, so passing the
        // owner key deletes no authority and the transaction STILL RESOLVES.
        // Without this guard removeKey hands back a real umid for a transaction
        // that changed no state, and the caller believes the owner key is gone.
        val exception = assertFailsWith<VarnirException> {
            clientFor(ownerAndPermanentAgent, ownerIdentity).removeKey(ownerKey)
        }
        assertContains(exception.message!!, "owns it")
    }

    @Test
    fun `a role comes from its label with stake as the fail-safe`() {
        fun roleFor(stake: Int, label: String?) =
            LedgerKey("0x02", "secp256k1", stake, label, null, null, emptyList(), null).role()

        assertEquals(KeyRole.OWNER, roleFor(100, null))
        // Exactly 100, never >=: the read role is written at stake 9000.
        assertEquals(KeyRole.READONLY, roleFor(9000, null))
        assertEquals(KeyRole.DUAL, roleFor(80, null))
        assertEquals(KeyRole.PROPOSER, roleFor(1, null))

        assertEquals(KeyRole.OFFLEDGER, roleFor(1, "offledger"))
        assertEquals(KeyRole.VERIFIER, roleFor(80, "verifier"))
        assertEquals(KeyRole.READONLY, roleFor(9000, "read"))
    }

    @Test
    fun `a read-only key cannot confirm despite clearing the stake gate`() {
        // Stake 9000 is >= 80, so a stake-only check would admit exactly this
        // key - which the contract then refuses BY ROLE. Reproduced live once as
        // a scanner Confirm button that failed at the contract.
        val publicKey = Signing.publicKeyForPrivateKey(testKey)
        val transport = FakeTransport.byPath(
            "/console/stream/prop1" to """{"requiresTreasury":"1","proposedBy":"someoneelse",
                "expiresAt":"2999-01-01T00:00:00Z","request":{}}""",
            "%3Astream" to metaWith(
                """{"public":"$publicKey","type":"secp256k1","stake":9000,
                    "label":"read","hash":"h1"}"""
            ),
            "/console/stream/" to streamDoc(),
        )

        val exception = assertFailsWith<VarnirException> {
            transport.client(privateKey = testKey).confirmTransfer("prop1")
        }
        assertEquals(VarnirErrorCode.NOT_OWNER, exception.code)
        assertContains(exception.message!!, "READONLY")
    }

    @Test
    fun `an already-confirmed proposal cannot be voided`() {
        val transport = FakeTransport.byPath(
            "/console/stream/" to """{"requiresTreasury":"1","approved":"umid-confirmed",
                "expiresAt":"2999-01-01T00:00:00Z","request":{}}""",
        )

        val exception = assertFailsWith<VarnirException> {
            transport.client(privateKey = testKey).voidTransfer("prop1")
        }
        assertEquals(VarnirErrorCode.ALREADY_SETTLED, exception.code)
    }

    @Test
    fun `a confirmed proposal is read from the field the contract writes`() {
        // REGRESSION. The contract's terminal marker is `approved` - the umid
        // of the confirming transaction - and `approvedBy` does not exist on
        // the document at all. Reading the wrong name returns null forever, so
        // isSettled never sees a confirmed proposal and listPendingApprovals
        // reports it as outstanding work indefinitely.
        //
        // Both this port and the .NET one had it wrong; only the Python port
        // was right, and porting to a third language is what surfaced it.
        val transport = FakeTransport.byPath(
            "/console/stream/" to """{"requiresTreasury":"1","approved":"umid-confirmed",
                "expiresAt":"2999-01-01T00:00:00Z","request":{}}""",
        )

        val proposal = transport.client().getTransferProposal("prop1")
        assertEquals("umid-confirmed", proposal?.approvedBy)
        assertTrue(proposal!!.isSettled)
    }

    @Test
    fun `an undated pending proposal reports itself expired`() {
        // Fails CLOSED. Confirming skips the spending-policy check, so a stale
        // proposal is a pre-approved payment ignoring whatever limits the key
        // has now.
        val transport = FakeTransport.byPath(
            "/console/stream/p1" to """{"requiresTreasury":"1","request":{}}""",
            "/console/stream/" to """{"pendingTreasury":{"p1":{"umid":"u1"}}}""",
        )

        val pending = transport.client().listPendingApprovals()
        assertEquals(1, pending.size)
        assertTrue(pending[0].isExpired)
    }

    // -- orders ---------------------------------------------------------------

    private fun orderClient() = FakeTransport.byPath(
        "cfc6d4133fbe5ea99762c7b8dd9925074b158bf3ad24dc88cd2c5113f2dc02c0" to """{"tokens":{}}""",
        "/console/stream/" to "{}",
    ).client(privateKey = testKey)

    @Test
    fun `an order signs its own canonical bytes in a fixed field order`() {
        val order = orderClient().createOrder(
            OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1800000000000L, "0xabcd"
        )

        // The contract re-serialises this exact object to verify the signature
        // and recompute the hash. Reordering is a rejected trade.
        assertEquals(
            listOf("maker", "give", "want", "expire", "salt", "domain"),
            order.order.keys.toList(),
        )
        assertTrue(
            Signing.verifyPayload(
                order.canonical(), order.sig, Signing.publicKeyForPrivateKey(testKey)
            )
        )
    }

    @Test
    fun `the same salt reproduces the same order and hash`() {
        // The idempotency handle: a retry rebuilds identical bytes, so it is the
        // same order rather than a second one resting alongside the first.
        val client = orderClient()
        val a = client.createOrder(OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1L, "0xfeed")
        val b = client.createOrder(OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1L, "0xfeed")

        assertEquals(a.canonical(), b.canonical())
        assertEquals(a.orderHash, b.orderHash)
        assertEquals(a.sig, b.sig)

        val c = client.createOrder(OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1L, "0xbeef")
        assertNotEquals(a.orderHash, c.orderHash)
    }

    @Test
    fun `an order read back from a book reproduces the signed bytes`() {
        // THE round trip that has to hold. A taker fills an order it read from a
        // gateway, and the contract verifies the MAKER's signature over bytes
        // this client rebuilt from JSON. A key reordered or a number retyped on
        // the way through is a fill that cannot settle.
        val original = orderClient().createOrder(
            OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1800000000000L, "0xabcd"
        )

        val book = """[{"order":${original.canonical()},"sig":"${original.sig}",
            "orderHash":"${original.orderHash}","receivedAt":1}]"""

        val entries = FakeTransport.byPath("/orders" to book).client().getOrderBook()

        assertEquals(1, entries.size)
        assertEquals(original.canonical(), Transactions.canonical(entries[0].order))
        assertTrue(
            Signing.verifyPayload(
                Transactions.canonical(entries[0].order),
                entries[0].sig!!,
                Signing.publicKeyForPrivateKey(testKey),
            )
        )
    }

    @Test
    fun `a partial fill that would leave dust is refused`() {
        // give 10 / want 3: a fill of 1 would pay out 10/3 of a smallest unit.
        val order = orderClient().createOrder(
            OrderLeg("niles", "0.00001"), OrderLeg("sep", "0.000000000000000003"),
            1800000000000L, "0xabcd",
        )
        // Filled from a DIFFERENT identity, so the self-trade guard does not
        // fire first - this test is about the arithmetic.
        val taker = FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "someoneelse", privateKey = testKey)

        val exception = assertFailsWith<IllegalArgumentException> {
            taker.fillOrder(order, fillAmount = "1")
        }
        assertContains(exception.message!!, "dust")
    }

    @Test
    fun `a maker cannot fill its own order`() {
        val client = orderClient()
        val order = client.createOrder(
            OrderLeg("niles", "10"), OrderLeg("sep", "5"), 1800000000000L, "0xabcd"
        )
        val exception = assertFailsWith<IllegalArgumentException> { client.fillOrder(order) }
        assertContains(exception.message!!, "your own order")
    }

    @Test
    fun `a token address normalises the way the registry keys it`() {
        // If this disagreed with minigate, every deposit of that token would
        // miss its registry entry in silence.
        assertEquals("abcdef", normaliseTokenAddress("0xABCDEF"))
        assertEquals("abcdef", normaliseTokenAddress("  0xabcdef  "))
        assertEquals("a".repeat(40), normaliseTokenAddress("41" + "A".repeat(40)))
        // The 41 prefix goes only at the full Tron length.
        assertEquals("41abc", normaliseTokenAddress("41abc"))
    }

    // -- swaps ----------------------------------------------------------------

    @Test
    fun `both parties sign the SAME swap bytes`() {
        // The whole basis of a co-signed swap. If the two signed different bytes
        // the ledger would reject one of them, and the failure would name a key
        // rather than the divergence that caused it.
        val takerKey = "0x0000000000000000000000000000000000000000000000000000000000000002"

        val makerClient = FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "maker1", privateKey = testKey)
        val swap = makerClient.buildSwap(
            SwapLeg("maker1", "niles", "1.5"), SwapLeg("taker1", "sep", "0.001")
        )

        val before = swap.canonical()
        makerClient.signSwap(swap)

        FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "taker1", privateKey = takerKey)
            .signSwap(swap)

        assertEquals(before, swap.canonical())
        assertEquals(2, swap.sigs.size)
        assertTrue(
            Signing.verifyPayload(before, swap.sigs["maker1"]!!, Signing.publicKeyForPrivateKey(testKey))
        )
        assertTrue(
            Signing.verifyPayload(before, swap.sigs["taker1"]!!, Signing.publicKeyForPrivateKey(takerKey))
        )
    }

    @Test
    fun `an unsigned swap is refused before it reaches the ledger`() {
        // The ledger would refuse it too, but "this needs the parties'
        // signatures" beats a rejection that names neither party. A swap with
        // ONE signature is sent: the reference does not count them either, and
        // the recorded submitSwap request carries a single `$sigs` entry.
        val client = FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "maker1", privateKey = testKey)
        val swap = client.buildSwap(
            SwapLeg("maker1", "niles", "1.5"), SwapLeg("taker1", "sep", "0.001")
        )

        val exception = assertFailsWith<VarnirException> { client.submitSwap(swap) }
        assertContains(exception.message!!, "both parties")
    }

    @Test
    fun `a swap envelope orders sigs before tx, matching TypeScript`() {
        // Same rule as Transactions.envelope - see TransactionsTest's
        // "envelope orders sigs before tx, matching TypeScript" for why order
        // is pinned here despite not affecting verification. $selfsign never
        // appears on a swap envelope, so there is nothing to (deliberately)
        // leave unasserted here.
        val client = FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "maker1", privateKey = testKey)
        val swap = client.buildSwap(
            SwapLeg("maker1", "niles", "1.5"), SwapLeg("taker1", "sep", "0.001")
        )
        client.signSwap(swap)

        val keys = swap.envelope().keys.toList()
        assertTrue(
            keys.indexOf("\$sigs") < keys.indexOf("\$tx"),
            "expected \$sigs before \$tx, got $keys",
        )
    }

    @Test
    fun `a swap between one identity and itself is refused`() {
        val client = FakeTransport.byPath("/console/stream/" to "{}")
            .client(identity = "same", privateKey = testKey)

        val exception = assertFailsWith<VarnirException> {
            client.buildSwap(SwapLeg("same", "niles", "1"), SwapLeg("same", "sep", "1"))
        }
        assertContains(exception.message!!, "two different identities")
    }

    // -- transport ------------------------------------------------------------

    @Test
    fun `a commit carrying an error is STILL a success`() {
        // THE double-send case. One node lagging a revision votes no while the
        // other three carry the transaction to consensus, so the response holds
        // both an error and a commit. Treating this as a failure is how the same
        // payment goes out twice.
        val transport = FakeTransport.always(
            """{"${'$'}umid":"u3","${'$'}summary":{"total":4,"vote":3,"commit":1,
                "errors":["Input Stream Position Incorrect"]},"${'$'}streams":{"new":[]}}"""
        )

        val result = transport.sendToAnyNode(listOf("https://node1"), "{}")
        assertEquals("u3", Json.str(result, "\$umid"))
    }

    @Test
    fun `a genuine rejection throws with a classified code`() {
        val transport = FakeTransport.always(
            """{"${'$'}summary":{"total":4,"vote":0,"commit":0,
                "errors":["Vote Failure - Part-Balance to low : 0"]}}"""
        )

        val exception = assertFailsWith<LedgerRejectionException> {
            transport.sendToAnyNode(listOf("https://node1"), "{}")
        }
        assertEquals(VarnirErrorCode.INSUFFICIENT_BALANCE, exception.code)
        // A rejection is an ANSWER. Re-sending identical bytes earns the
        // identical refusal, so it is not retryable.
        assertFalse(exception.retryable)
    }

    @Test
    fun `failover walks the list and offers the identical bytes to each host`() {
        // This is what makes failover safe at all. The same signed bytes mean
        // the same umid, so the ledger's own deduplication sees ONE transaction
        // however many nodes heard it.
        val transport = FakeTransport.always(
            """{"${'$'}umid":"u1","${'$'}summary":{"commit":1}}"""
        )
        transport.downHosts = listOf("node1", "node2")

        val nodes = listOf("https://node1", "https://node2", "https://node3", "https://node4")
        val signed = """{"${'$'}tx":{"a":1},"${'$'}sigs":{"id0":"sig"}}"""
        transport.sendToAnyNode(nodes, signed)

        assertEquals(3, transport.requests.size)
        assertEquals(transport.requests.size, transport.requests.distinct().size)
        assertTrue(transport.bodies.all { it == signed })
    }

    @Test
    fun `a host answering with HTML is unreachable, not a rejection`() {
        // A proxy error page must not be classified as a ledger answer - that
        // would report a payment refused when nothing reached a node.
        val transport = FakeTransport.always("<html>502 Bad Gateway</html>")
        val exception = assertFailsWith<VarnirException> {
            transport.sendToAnyNode(listOf("https://node1"), "{}")
        }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, exception.code)
        // The node behind the page may have committed it.
        assertFalse(exception.retryable)
    }
}
