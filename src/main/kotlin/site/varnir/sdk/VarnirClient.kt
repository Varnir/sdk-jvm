package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject

/**
 * A client for one identity on one network.
 *
 * Reads need no key. Writes need the private half, and a client constructed
 * without one refuses them by saying so rather than failing somewhere less
 * informative.
 *
 * Calls are blocking. A ledger write is a network round trip to consensus, and
 * hiding that behind a future would only move the wait; a caller that wants it
 * off the current thread has better context for choosing where than this
 * library does.
 */

/** How long a switch-off refusal of a self-added tenancy tag is remembered (in memory, per client). */
const val TAG_FREE_OFF_MEMORY_MS: Long = 5 * 60_000L

class VarnirClient @JvmOverloads constructor(
    /** This client's identity stream id. */
    @JvmField val identity: String,
    network: String = VarnirNetworks.TESTNET,
    config: NetworkConfig? = null,
    /** Only needed for writes. A read client holds no key material. */
    internal val privateKey: String? = null,
    internal val transport: Transport = Transport(),
    /**
     * Ledger nodes that must return the same state before a read made straight
     * from the nodes is accepted (today: the tenant master, a sub-tenant's
     * parent and this identity's `tm` for a tenant-tagged
     * [transferOnLedger]). Default 1: the first node that gives a usable
     * answer. A whole number, at least 1; 2 or more is strict mode.
     */
    @JvmField val nodeReadQuorum: Int = NodeRead.DEFAULT_QUORUM,
    /**
     * When a node read cannot reach [nodeReadQuorum], read that stream through
     * the gateways' `/console/stream` instead. Off by default: with it off, no
     * gateway is contacted on the tenant-tagged path at all.
     */
    @JvmField val nodeReadGatewayFallback: Boolean = false,
    /**
     * The reserved/available guard (see [getBalances], [send], [createOrder]) is
     * ADVISORY and BEST-EFFORT by default: if the open-orders fetch fails, the
     * operation proceeds (fund safety is the contract's job regardless) and the
     * failure is logged. Set this to `true` to make a failed open-orders fetch a
     * hard error on the money path instead. Default `false`.
     */
    @JvmField val strictReservedGuard: Boolean = false,
    /**
     * Ledger invoices read wallets, invoices and the token registry from the ledger nodes, and the pay-to
     * address and the signed decimals depend on that read. Those reads use [nodeReadQuorum] (default 1) only on
     * the known testnet (the invoices contract id is the testnet's) or when this is `true` (a private dev/test
     * ledger); anywhere else they need at least 2 agreeing nodes, whatever [nodeReadQuorum] says. An explicit
     * signal, never a guess from the config's name.
     */
    @JvmField val allowSingleNodeInvoiceReads: Boolean = false,
    /**
     * Social recovery reads (a guardian config, a record's approvals and withdraw counts, the bond in force) need 2
     * agreeing ledger nodes whatever [nodeReadQuorum] says, testnet included, and never use the gateway fallback. Set
     * this to read them with [nodeReadQuorum] alone: ONLY for a private dev/test ledger with one node.
     */
    @JvmField val allowSingleNodeRecoveryReads: Boolean = false,
) {

    init {
        require(identity.isNotEmpty()) { "an identity is required" }
        require(nodeReadQuorum >= 1) {
            "nodeReadQuorum must be a whole number of at least 1 (1 = one node, 2 or more = that many nodes must agree); got $nodeReadQuorum."
        }
    }

    /** The deployment this client talks to. */
    @JvmField
    val config: NetworkConfig = config ?: VarnirNetworks.get(network)

    /** The key that signs REST calls, when one has been substituted. */
    internal var apiKey: KeyPairHex? = null

    /**
     * Holds this client's own sends reported, by umid, so a later
     * [waitForTransfer] given only the umid still refuses with
     * `WITHDRAWAL_HELD`. [speedUpTransfer] (on release) and
     * [cancelHeldTransfer] forget one. NOT PINNED: no vector sees the memory
     * (results.json passes the hold explicitly); see HoldBehaviourTest.
     *
     * Bounded, for a long-running client: an entry goes when [waitForTransfer]
     * sees its hold released, when the hold is cancelled through this client,
     * once it is older than a hold lasts ([WithdrawalHolds.HOLD_MS]: the hold has
     * ended by then), and oldest first past [KNOWN_HOLDS_CAP]. Insertion order is
     * age order. [knownHoldUmids] maps a hold id back to its umid, so forgetting
     * one is a direct lookup. Both maps are guarded by `synchronized(knownHolds)`
     * and change together; go through rememberHold / knownHold / forgetHold.
     */
    internal val knownHolds = LinkedHashMap<String, KnownHold>()
    internal val knownHoldUmids = HashMap<String, String>()

    companion object {
        /**
         * The route tag the scanner's `POST /api/withdrawals/speed` verifies.
         * A fixed literal, like every other signed route's, never derived from
         * a URL.
         */
        private const val WITHDRAWAL_SPEED_ROUTE_TAG = "POST /api/withdrawals/speed"
        private const val WITHDRAWAL_SPEED_PATH = "/api/withdrawals/speed"

        /** Per-attempt timeout on the speed record, so a hung API cannot hang [send]. */
        private val WITHDRAWAL_SPEED_TIMEOUT: java.time.Duration = java.time.Duration.ofSeconds(10)

        /**
         * A client for the identity a public key owns.
         *
         * The identity id is DERIVED, not looked up - see
         * [Keys.computeIdentity] - so this needs no network call and works
         * before the identity has ever been onboarded.
         */
        @JvmStatic
        @JvmOverloads
        fun forPublicKey(
            publicKey: String,
            network: String = VarnirNetworks.TESTNET,
            config: NetworkConfig? = null,
            transport: Transport = Transport(),
            nodeReadQuorum: Int = NodeRead.DEFAULT_QUORUM,
            nodeReadGatewayFallback: Boolean = false,
            allowSingleNodeInvoiceReads: Boolean = false,
        ): VarnirClient = VarnirClient(
            Keys.computeIdentity(publicKey), network, config, transport = transport,
            nodeReadQuorum = nodeReadQuorum, nodeReadGatewayFallback = nodeReadGatewayFallback,
            allowSingleNodeInvoiceReads = allowSingleNodeInvoiceReads,
        )

        /**
         * A client that can sign, for the identity a generated key pair owns.
         *
         * The pairing for [Signing.generateKey], and the one to reach for by
         * default. Unlike [forPrivateKey] it works for every key type, because
         * it is handed the public half rather than having to derive it - and
         * deriving it is impossible for the post-quantum schemes, which are
         * what the ledger onboards with.
         */
        @JvmStatic
        @JvmOverloads
        fun forKeyPair(
            keyPair: KeyPairHex,
            network: String = VarnirNetworks.TESTNET,
            config: NetworkConfig? = null,
            transport: Transport = Transport(),
            nodeReadQuorum: Int = NodeRead.DEFAULT_QUORUM,
            nodeReadGatewayFallback: Boolean = false,
            allowSingleNodeInvoiceReads: Boolean = false,
        ): VarnirClient = VarnirClient(
            Keys.computeIdentity(keyPair.publicKey), network, config,
            keyPair.privateKey, transport, nodeReadQuorum, nodeReadGatewayFallback,
            allowSingleNodeInvoiceReads = allowSingleNodeInvoiceReads,
        )

        /**
         * A client that can sign, for the identity a private key owns.
         *
         * Classical keys only: the public half is derived from the private one,
         * which secp256k1 allows and the post-quantum schemes do not. A
         * post-quantum caller knows both halves already and should use the
         * constructor with an explicit identity.
         */
        @JvmStatic
        @JvmOverloads
        fun forPrivateKey(
            privateKey: String,
            network: String = VarnirNetworks.TESTNET,
            config: NetworkConfig? = null,
            transport: Transport = Transport(),
            nodeReadQuorum: Int = NodeRead.DEFAULT_QUORUM,
            nodeReadGatewayFallback: Boolean = false,
            allowSingleNodeInvoiceReads: Boolean = false,
        ): VarnirClient {
            require(!Keys.isPostQuantum(privateKey)) {
                "a post-quantum private key cannot derive its own public half - " +
                    "construct the client with an explicit identity and pass privateKey"
            }
            val publicKey = Signing.publicKeyForPrivateKey(privateKey)
            return VarnirClient(
                Keys.computeIdentity(publicKey), network, config, privateKey, transport,
                nodeReadQuorum, nodeReadGatewayFallback,
                allowSingleNodeInvoiceReads = allowSingleNodeInvoiceReads,
            )
        }
    }

    // -- raw state ------------------------------------------------------------

    /** The identity's ledger stream document, exactly as stored. */
    fun getIdentityStream(): JsonElement =
        transport.gatewayGet(config.gateways, "/console/stream/$identity")

    /**
     * The identity's meta document - authorities live here - read straight off
     * the ledger via a gateway, not through any scanner-side index.
     *
     * This is a SEPARATE document from [getIdentityStream]: `/console/stream/{id}`
     * is the identity's consensus state (balances, restrictions, pending
     * treasury); `/console/stream/{id}:stream` is Activeledger's own meta
     * document, and `meta.authorities` only ever lives there.
     */
    private fun getIdentityMeta(): JsonElement =
        transport.gatewayGet(config.gateways, "/console/stream/${encodeSegment("$identity:stream")}")

    /**
     * gatewayGet answers with whatever the node sent: minigate's not-found and
     * error paths can reply with a `{notFound}`/`{error}` object even on a 200.
     * Reading a field off either silently yields nothing, which would make a
     * transient node failure indistinguishable from "this identity has no
     * keys" - same guard shape as [getTransferProposal]'s.
     */
    internal fun requireStreamDoc(document: JsonElement, what: String): JsonElement {
        if (!document.isJsonObject) {
            throw VarnirException(
                VarnirErrorCode.NOT_FOUND,
                "$what could not be read: the gateway answered $document.",
            )
        }
        if (Json.bool(document, "notFound") || Json.str(document, "error") != null) {
            val message = Json.str(document, "error") ?: "the gateway reported it as not found"
            throw VarnirException(VarnirErrorCode.NOT_FOUND, "$what could not be read: $message.")
        }
        return document
    }

    /**
     * A property, but only when it is a genuine JSON string - unlike [Json.str],
     * which deliberately stringifies numbers and other primitives too for the
     * rest of this permissive reader. [listLedgerKeys] needs the stricter check:
     * the TS reference's own filter is `typeof a.public === 'string'`, and an
     * authority failing it cannot be resolved to any restrictions key at all, so
     * it must be dropped rather than read as some other type coerced to text.
     */
    private fun strictString(parent: JsonElement, name: String): String? {
        if (!parent.isJsonObject) return null
        val value = parent.asJsonObject.get(name) ?: return null
        return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
    }

    /**
     * Whether this identity is on the ledger.
     *
     * Reads `/identity/{id}/exists`, the ledger's own existence check - NOT
     * `/console/stream/{id}`. A missing identity's stream read answers
     * `{"notFound":true,"code":"LEVEL_NOT_FOUND"}`, which carries no `error`
     * key at all, so checking for one there would read a missing identity as
     * existing.
     */
    fun identityExists(): Boolean = try {
        val document = transport.gatewayGet(
            config.gateways, "/identity/${encodeSegment(identity)}/exists"
        )
        Json.bool(document, "exists")
    } catch (_: VarnirException) {
        false
    }

    // -- tokens ---------------------------------------------------------------

    /** Every token this network credits, from the on-ledger registry. */
    fun listTokens(): List<VarnirToken> {
        val document = transport.gatewayGet(
            config.gateways, "/console/stream/${config.tokenRegistryStream}"
        )
        return parseTokenRegistry(document)
    }

    /** One token from the registry, or null when it is not listed. */
    fun getToken(network: String, address: String): VarnirToken? {
        val key = Networks.toRegistryNetworkKey(network)
        return listTokens().firstOrNull {
            Networks.toRegistryNetworkKey(it.network) == key &&
                it.address.equals(address, ignoreCase = true)
        }
    }

    // -- balances -------------------------------------------------------------

    /**
     * This identity's L2 balances, read straight off its own ledger stream -
     * the running totals Varnir.Deposit maintains as deposits are credited,
     * already summed across however many wallets fed them.
     *
     * [VarnirBalance.raw] is always exact. A failure to read the token registry
     * degrades symbol and decimals to unknown rather than failing the call.
     *
     * [VarnirBalance.reserved] is what this identity has committed to its OWN
     * open resting orders (an approved order's give is already out of the
     * balance, in its hold, so it is not counted twice); [VarnirBalance.held]
     * is what approved orders hold. Best-effort: when the order book cannot be
     * read, `reserved` is `"0"` and [VarnirBalance.reservedKnown] is false.
     */
    fun getBalances(): List<VarnirBalance> {
        val stream = getIdentityStream()
        val registry = try {
            listTokens()
        } catch (_: VarnirException) {
            emptyList()
        }

        val reservedMap: Map<String, java.math.BigInteger>? = try {
            reservedByPartition(heldOrderHashes(stream))
        } catch (error: Exception) {
            // Best-effort: a failed book fetch must not fail the balances (raw is still exact).
            warnAdvisoryReserved("getBalances", error)
            null
        }
        val heldMap = heldByPartition(stream)

        // Every partition with a balance, plus any that is only held.
        val partitions = LinkedHashMap<String, LinkedHashMap<String, String>>()
        for ((ledgerCode, tokens) in Json.obj(stream, "layer2").entrySet()) {
            val inner = LinkedHashMap<String, String>()
            if (tokens.isJsonObject) {
                for ((token, data) in tokens.asJsonObject.entrySet()) inner[token] = Json.str(data, "balance") ?: "0"
            }
            partitions[ledgerCode] = inner
        }
        for (key in heldMap.keys) {
            val sep = key.indexOf(':')
            partitions.getOrPut(key.substring(0, sep)) { LinkedHashMap() }.putIfAbsent(key.substring(sep + 1), "0")
        }

        val balances = mutableListOf<VarnirBalance>()
        for ((ledgerCode, tokens) in partitions) {
            val alias = Networks.chainFromLedgerCode(ledgerCode)
            for ((token, raw) in tokens) {
                val key = partitionKey(ledgerCode, token)
                val held = (heldMap[key] ?: java.math.BigInteger.ZERO).toString()
                val reservedRaw = reservedMap?.get(key) ?: java.math.BigInteger.ZERO
                val rawBig = safeBigInt(raw)
                val availableBig = if (rawBig != null && rawBig > reservedRaw) rawBig - reservedRaw else java.math.BigInteger.ZERO
                val reserved = (if (rawBig == null) java.math.BigInteger.ZERO else reservedRaw).toString()
                val available = if (rawBig == null) raw else availableBig.toString()
                val reservedKnown = reservedMap != null && rawBig != null

                val symbol: String
                val decimals: Int?
                if (token == NATIVE_TOKEN_KEY) {
                    val chain = alias?.let { Networks.chainConfig(it) }
                    symbol = chain?.nativeSymbol ?: ledgerCode
                    decimals = chain?.nativeDecimals
                } else {
                    val meta = registry.firstOrNull {
                        it.network.equals(ledgerCode, ignoreCase = true) &&
                            normaliseTokenAddress(it.address) == normaliseTokenAddress(token)
                    }
                    val legacy = if (meta == null) LEGACY_SYMBOL_DECIMALS[token.uppercase()] else null
                    symbol = meta?.symbol ?: legacy?.first ?: token
                    decimals = meta?.decimals ?: legacy?.second
                }
                balances.add(
                    VarnirBalance(
                        network = ledgerCode,
                        token = token,
                        raw = raw,
                        symbol = symbol,
                        decimals = decimals,
                        amount = decimals?.let { Amounts.fromRaw(raw, it) },
                        reserved = reserved,
                        available = available,
                        reservedKnown = reservedKnown,
                        held = held,
                    )
                )
            }
        }
        return balances
    }

    // -- keys -----------------------------------------------------------------

    /**
     * Every authority on this identity, with its scopes, policy and expiry.
     *
     * Two INDEPENDENT gateway reads, joined on the key hash: authorities come
     * from the identity's `:stream` meta document ([getIdentityMeta]),
     * scopes/policy restrictions come from its plain state stream
     * ([getIdentityStream]). Each may be served by a different node, and a
     * node's local view is not necessarily consensus-confirmed yet, so the two
     * can reflect different points in time - a caller that needs both
     * immediately after a key mutation should re-read rather than trust the
     * first result.
     *
     * Both reads must produce a real document: a node's not-found/error reply
     * would otherwise be read as an identity with no keys at all.
     */
    fun listLedgerKeys(): List<LedgerKey> {
        // Both reads are issued before either answer is checked (the reference
        // reads them together), so a failure of the first does not hide the second.
        val rawMeta = runCatching { getIdentityMeta() }
        val rawState = runCatching { getIdentityStream() }
        val meta = requireStreamDoc(
            rawMeta.getOrThrow(), "listLedgerKeys: the authorities for '$identity'"
        )
        val state = requireStreamDoc(
            rawState.getOrThrow(), "listLedgerKeys: the stream state for '$identity'"
        )
        val restrictions = Json.obj(state, "restrictions")

        // An authority with no string `public` cannot be resolved to a
        // restrictions key at all - dropped rather than reported with a
        // fabricated "" publicKey, matching the TS reference's own filter.
        return Json.array(meta, "authorities").mapNotNull { authority ->
            val publicKey = strictString(authority, "public") ?: return@mapNotNull null
            // Prefers the authority's own `hash` (present on real ledger
            // authorities); falls back to sha256(public) hex when absent, so
            // a hash-less authority still resolves to its restrictions
            // instead of reading as unrestricted. Matches the TS reference's
            // VarnirClient.keyHashHex.
            val hash = Json.str(authority, "hash") ?: keyHashHex(publicKey)
            val entry = restrictions.get(hash)

            LedgerKey(
                publicKey = publicKey,
                keyType = Json.str(authority, "type") ?: "",
                stake = Json.int(authority, "stake"),
                label = Json.str(authority, "label"),
                umid = Json.str(authority, "umid"),
                expire = Json.str(authority, "expire"),
                scopes = Json.strings(entry, "scopes"),
                policy = Json.obj(entry, "policy").let { if (it.size() > 0) it else null },
            )
        }
    }

    /**
     * The authority matching a public key, across representations.
     *
     * Uses [Keys.samePublicKey], which is the only correct way to compare: the
     * ledger stores the on-wire form, a caller usually holds the tagged one,
     * and base64 must never be case-folded.
     */
    fun findLedgerKey(publicKey: String): LedgerKey? =
        listLedgerKeys().firstOrNull { Keys.samePublicKey(it.publicKey, publicKey) }

    // -- writes ---------------------------------------------------------------

    internal fun requireKey(what: String): String =
        privateKey ?: throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "$what needs a private key: construct the client with privateKey. " +
                "A read client deliberately holds none.",
        )

    /**
     * Serialise once, sign those exact bytes, submit them unchanged.
     *
     * The serialised string is what gets signed AND what gets sent.
     * Re-serialising between the two is not guaranteed to reproduce the same
     * bytes, and the bytes are the signed message.
     */
    internal fun submit(tx: JsonObject, sigKey: String, selfSign: Boolean = false, entryLabel: String? = null): GsonObject =
        sendSigned(signEntry(tx, sigKey, selfSign).second, entryLabel)

    /**
     * The signed message and the entry body: `$tx` serialised once and signed, then the envelope serialised
     * around it. The two strings are the exact bytes that are signed and sent (a caller that needs the umid
     * hashes these, never a re-serialisation).
     */
    internal fun signEntry(tx: JsonObject, sigKey: String, selfSign: Boolean = false): Pair<String, String> {
        // Key check FIRST. A read client has no key and no business being here,
        // and "you need a private key" is a far better answer than anything
        // that surfaces further down.
        val key = requireKey("this call")

        val message = Transactions.canonical(tx)
        val signature = Signing.signPayload(message, key)
        return message to Transactions.canonical(Transactions.envelope(tx, sigKey, signature, selfSign))
    }

    /** Send an entry body from [signEntry], unchanged. */
    internal fun sendSigned(body: String, entryLabel: String? = null): GsonObject {
        // A write that touches a shared stream (a tenant's shard) enters at the node its label picks.
        return if (entryLabel != null) {
            transport.sendToStreamNode(config.ledgerNodes, body, entryLabel)
        } else {
            transport.sendToAnyNode(config.ledgerNodes, body)
        }
    }

    /**
     * Sends [amount] to [to], choosing where it settles per [settlement]
     * (default [Settlement.AUTO]) - see its own doc comment for the exact
     * rules. **Check [SendResult.settled] before reporting success**, on
     * EITHER path: over the signing key's co-sign threshold this returns a
     * HELD proposal rather than moving anything, and does so WITHOUT
     * throwing.
     *
     * In short:
     *  - [to] a Varnir identity ([isIdentityId]): always settles on the
     *    ledger via [transferOnLedger] - no lookup needed, no L1 gas.
     *  - [to] an L1 address: [Settlement.AUTO]/[Settlement.LEDGER] look it up
     *    first (`GET /wallets/by-address/<ledgerCode>/<to>`). A resolved
     *    Varnir wallet with a live owner settles on the ledger too, carrying
     *    the wallet id and the address so the contract can confirm the
     *    owner still matches before crediting it. A 404, an unowned pool
     *    wallet, a non-404 lookup failure (under [Settlement.AUTO] only), or
     *    [Settlement.L1] (which skips the lookup entirely) all fall back to
     *    [sendOnL1] instead.
     *  - A wallet owner recovered to a successor identity refuses the ledger
     *    credit outright; [Settlement.AUTO] falls back to L1 for this case
     *    too (the deposit lands there and is later swept to the new
     *    identity), while [Settlement.LEDGER] rethrows.
     *  - [Settlement.LEDGER] with no ledger route available throws
     *    [VarnirException] ([VarnirErrorCode.VALIDATION]) and sends nothing.
     *
     * Every result carries [SendResult.settledOn] so a caller can tell which
     * path was actually taken.
     *
     * [speed] is how quickly an L1 withdrawal should go out ([PayoutSpeed];
     * [PayoutSpeed.ECONOMY] when omitted). A send that settles on the ledger
     * ignores it. It is NOT signed into the `$tx`. An L1 result that went out
     * carries [SendResult.speed]; an EXPLICIT speed is also recorded,
     * best-effort, with Varnir's API after the withdrawal is accepted, and
     * [SendResult.speedRecorded] says whether that worked - a `false` never
     * means the send failed. Payout speeds are not built on the network yet:
     * every withdrawal still goes out immediately at the Standard rate.
     *
     * [fixedExpireAt] makes a retry safe: the same value rebuilds identical
     * bytes and so an identical umid, which the ledger dedupes. Retrying
     * without it produces a new umid - a second payment.
     *
     * [amount] is a HUMAN DECIMAL string, e.g. `"0.001"` - never raw smallest
     * units, and never a float. Scaled to raw exactly once, inside whichever
     * settlement path actually sends: see [sendOnL1] and [transferOnLedger].
     * This method itself forwards the caller's amount unchanged, so it is not
     * scaled twice when the ledger route delegates to [transferOnLedger].
     *
     * [maxTenantFee] (smallest unit; optional, HIGHLY RECOMMENDED) is the most
     * tenancy fee a member agreed to, signed as the fee bound. On the ledger
     * route see [transferOnLedger]. An L1 withdrawal by a member names its
     * shard too (W2, member-paid) and the cap bounds the tenancy's
     * `withdrawal` fee, which differs from its `transfer` fee: quote both with
     * [quoteTenantFee] and pass the one for the route the send takes (pin
     * [settlement]), or the larger when the route is not known. A cap below
     * the fee quoted at build time is refused before signing (VALIDATION) on
     * either route. A non-member's cap is ignored on L1.
     */
    @JvmOverloads
    fun send(
        chain: String,
        amount: String,
        to: String? = null,
        token: String = NATIVE_TOKEN_KEY,
        fixedExpireAt: Long? = null,
        settlement: Settlement = Settlement.AUTO,
        ref: String? = null,
        repeat: Boolean = false,
        speed: PayoutSpeed? = null,
        maxTenantFee: String? = null,
    ): SendResult {
        // [speed] is an enum, so an unknown value cannot reach here - a speed
        // that arrives as a string is checked by PayoutSpeed.fromWire, which
        // raises VALIDATION before this is ever called, i.e. before anything
        // (even the address lookup) goes out.
        validateRef(ref, "send")

        // The destination must be a well-formed address for THIS network before
        // the by-address lookup, the ledger or a signature sees it (core
        // contract 5.2). An identity id is a ledger target, not an L1 address,
        // unless the caller pinned L1.
        // A send with no destination is refused outright: there is nothing to
        // validate, and it must never reach a broadcast.
        if (to == null) throw VarnirException(VarnirErrorCode.VALIDATION, "send() needs a destination (to)")
        if (settlement == Settlement.L1 || !isIdentityId(to)) L1Address.assertValid(chain, to)

        if (settlement == Settlement.L1) return sendOnL1(chain, amount, to, token, fixedExpireAt, ref, repeat, speed, maxTenantFee)

        if (isIdentityId(to)) {
            val moved = transferOnLedger(
                chain, amount, to, token, fixedExpireAt = fixedExpireAt, ref = ref, repeat = repeat, maxTenantFee = maxTenantFee,
            )
            return moved.copy(settledOn = "ledger")
        }

        val ledgerCode = Networks.chainConfig(chain).ledgerCode
        var owner: String? = null
        var walletId: String? = null
        try {
            val found = transport.gatewayGetChecked(
                config.gateways, "/wallets/by-address/${encodeSegment(ledgerCode)}/${encodeSegment(to)}",
            )
            owner = Json.str(found, "owner")
            walletId = Json.str(found, "id")
        } catch (error: Exception) {
            // 404 = not a Varnir address. Any other failure: AUTO must
            // not block a payment on a lookup outage, but LEDGER must
            // never fall back to L1.
            if (settlement == Settlement.LEDGER && !isNotFound(error)) throw error
        }

        if (owner != null && walletId != null) {
            try {
                val moved = transferOnLedger(
                    chain, amount, owner, token,
                    fixedExpireAt = fixedExpireAt, wallet = walletId, toAddress = to,
                    ref = ref, repeat = repeat, maxTenantFee = maxTenantFee,
                )
                return moved.copy(settledOn = "ledger")
            } catch (error: Exception) {
                // The wallet's owner has been recovered to a new identity. On
                // L1 the deposit lands and is swept to the new identity, so
                // AUTO goes there.
                val recovered = (error.message ?: "").contains("Identity recovered")
                if (settlement == Settlement.LEDGER || !recovered) throw error
                return sendOnL1(chain, amount, to, token, fixedExpireAt, ref, repeat, speed, maxTenantFee)
            }
        }

        if (settlement == Settlement.LEDGER) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "$to is not a Varnir identity or wallet on $chain, and settlement 'ledger' does not allow L1",
            )
        }
        return sendOnL1(chain, amount, to, token, fixedExpireAt, ref, repeat, speed, maxTenantFee)
    }

    /**
     * The pre-existing L1 withdrawal path - `$entry: 'sign'` (the contract's
     * own `vote()` rewrites it to `'presign'` server-side for every network
     * it forces that on, which is both of Varnir's; this SDK sends `'sign'`,
     * matching what it is actually asked to sign).
     *
     * Called directly when [Settlement.L1] is requested, and as the fallback
     * from [send]'s ledger-routing logic in every other case - this is what
     * [send] alone used to do, before [Settlement] existed.
     *
     * [amount] is a HUMAN DECIMAL string, scaled to raw smallest units here,
     * once, via [scaleSendAmount].
     *
     * A MEMBER of a tenancy ([TenantTag.identityTenancy], the rule
     * [transferOnLedger] tags by) names its shard UNSIGNED in `$o.tenant` with
     * the fee bound `$i.owner.tenant = {version, [parentVersion,] [maxFee]}`
     * ([TenantTag.buildMemberWithdrawal], W2), [maxTenantFee] as `maxFee`.
     * With tag-free fees off the ledger refuses the shard (a switch-off
     * refusal) and the plain withdrawal is sent once more, remembered for
     * [TAG_FREE_OFF_MEMORY_MS] as for a transfer (with a cap too: the capped
     * withdrawal names no id either). [retryOf] is set on the one rebuild that
     * names the shard after a remembered switch-off went stale: the refusal
     * that started it, thrown as is (no second send) when the fresh reads find
     * no usable tenancy.
     */
    private fun sendOnL1(
        chain: String,
        amount: String,
        to: String?,
        token: String,
        fixedExpireAt: Long?,
        ref: String? = null,
        repeat: Boolean = false,
        speed: PayoutSpeed? = null,
        maxTenantFee: String? = null,
        retryOf: LedgerRejectionException? = null,
    ): SendResult {
        val chainConfig = Networks.chainConfig(chain)
        val (tokenKey, rawAmount) = scaleSendAmount(chainConfig, chain, token, amount)
        // [speed] is deliberately NOT passed here: it is never signed into the
        // `$tx`, so it cannot change the umid or the repeat fingerprint.
        // Rebuilt for each send; with fixedExpireAt it rebuilds the same bytes.
        fun plainTx() = Transactions.send(
            identity, chainConfig.ledgerCode, tokenKey, rawAmount, to,
            config.contractRef("cryptoTransfer"), config.namespace, fixedExpireAt,
            ref, repeat,
        )
        // A member of a tenancy names its shard (W2); everyone else sends the plain withdrawal.
        val own = buildOwnWithdrawal(::plainTx, rawAmount, maxTenantFee)
        val member = own.built
        if (retryOf != null && member == null) throw retryOf
        // Advisory phantom-order guard: don't let a withdrawal strand this
        // identity's own open resting orders. Best-effort - see assertWithinAvailable.
        // A member's withdrawal also debits the tenancy fee, in the same asset.
        assertWithinAvailable(
            chainConfig.ledgerCode, tokenKey,
            if (member != null) (java.math.BigInteger(rawAmount) + java.math.BigInteger(member.quote.fee)).toString() else rawAmount,
            "send",
        )
        var sentMember = member
        val response = try {
            // A member's withdrawal writes the tenancy's shard: it enters at the
            // tenant family's node, as a tagged transfer does.
            if (member != null) submit(member.tx, identity, entryLabel = member.entryLabel) else submit(plainTx(), identity)
        } catch (error: LedgerRejectionException) {
            // Plain only because a switch-off refusal was remembered, and refused
            // "name its shard": the switch has since been turned on. Forget it and
            // build the withdrawal again, naming the shard (fresh reads), once.
            if (member == null && own.remembered && (error.message ?: "").contains(TenantTag.NAME_ITS_SHARD)) {
                tagFreeOff = null
                if (retryOf != null || error.afterTransportFailure) throw error
                return sendOnL1(chain, amount, to, token, fixedExpireAt, ref, repeat, speed, maxTenantFee, error)
            }
            // Refused only because tag-free fees are off: the plain withdrawal,
            // once. Never after a transport failure (the first may have
            // committed). Refused again (the switch is on): the first refusal is thrown.
            if (member == null || error.afterTransportFailure || !TenantTag.isSwitchOffTagRefusal(error.message ?: "")) throw error
            val plain = try {
                submit(plainTx(), identity)
            } catch (second: LedgerRejectionException) {
                if ((second.message ?: "").contains(TenantTag.NAME_ITS_SHARD)) throw error
                throw second
            }
            sentMember = null
            // The switch is off: skip naming the shard for a while (in memory only).
            tagFreeOff = TagFreeOff(System.currentTimeMillis() + TAG_FREE_OFF_MEMORY_MS, own.tmKey!!)
            plain
        }
        val sent = readSendResponse(response, "l1").copy(
            settledOn = "l1",
            tenant = sentMember?.let { TenantTagInfo(it.shardId, it.quote) },
        )

        // Held for co-sign: nothing went out, so there is no payout to speed
        // up and nothing is recorded. The proposal does not carry the speed.
        if (sent.proposal != null) return sent

        // Held for 24 hours (first payment to this address). The debit happened
        // and the presign exists, so the speed is still recorded below - it
        // applies once the hold is released.
        sent.hold?.let { rememberHold(sent.umid, it) }

        // Only an EXPLICIT choice is recorded. An omitted speed is the default
        // and sends no extra request, so existing callers' traffic is unchanged.
        return sent.copy(
            speed = speed ?: PayoutSpeed.DEFAULT,
            speedRecorded = speed?.let { recordWithdrawalSpeed(sent.umid, it) },
        )
    }

    /**
     * How long [recordWithdrawalSpeed] waits before its one retry, in ms.
     * Mutable only so tests (and the request-vector test) can shorten it;
     * not part of the public API.
     */
    internal var withdrawalSpeedRetryDelayMs: Long = 2_000

    /**
     * How long [checkWallet] waits between "hold placed" and "the backend sees
     * it" retries, in ms. A test hook, like [withdrawalSpeedRetryDelayMs].
     */
    internal var walletCheckRetryDelayMs: Long = 1_500

    /** The clock and sleeper the wallet check's chain reader and retries use. A test hook. */
    internal var walletCheckClock: WalletCheckClock = WalletCheckClock()

    /**
     * How long an invoice on new wallets waits before re-sending a POST refused
     * because a just-created wallet is not in the API's wallet index yet. A
     * test hook, like [withdrawalSpeedRetryDelayMs].
     */
    internal var invoiceWalletRetryDelayMs: Long = 1_500

    /**
     * How long [registerInvoice] waits before asking the scanner again after a "not yet" answer (it has not seen
     * the new invoice, wallet or creating transaction). A test hook.
     */
    internal var invoiceRegisterRetryDelayMs: Long = 1_500

    /** Pauses between reads of a wallet this call has just claimed (AssignOwner returns before every node applied it). A test hook. */
    internal var invoiceClaimReadDelaysMs: List<Long> = listOf(250, 500, 1_000, 2_000, 4_000)

    /** The clock the ledger invoice calls read (ms since the epoch). A test hook. */
    internal var invoiceNowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Records the payout speed chosen for an L1 withdrawal that went out,
     * with Varnir's API: `POST {apiBaseUrl}/api/withdrawals/speed`, body
     * exactly `{"umid":"...","speed":"..."}` (built once; that string is what
     * is signed and what is sent), route tag `"POST /api/withdrawals/speed"`.
     * Ported from the reference's `recordWithdrawalSpeed`.
     *
     * **Best-effort, and never throws.** It runs after the ledger accepted
     * the withdrawal, so the money has already moved; failing [send] here
     * would invite the caller to send again. True on any 2xx (the API keeps
     * the first choice for a umid and answers 200 to a repeat too), false on
     * anything else:
     *  - 503 (the API could not read the identity yet) - retried ONCE after
     *    [withdrawalSpeedRetryDelayMs];
     *  - a network error or the 10 s per-attempt timeout - retried once the
     *    same way;
     *  - 429, 401, 400, anything else - given up at once.
     *
     * **Which key signs.** The route derives the identity from the signing
     * public key and accepts only the identity's OWN onboarding key. So this
     * signs with the ledger key that just signed the withdrawal ([ownKeyPair]),
     * never [signingKeyForApi]: an attached [useApiKey] key is a separate
     * off-ledger authority that hashes to no identity, and the route would
     * refuse it. A client whose private key is a secondary ledger authority
     * cannot satisfy the route either; the request is still attempted (the
     * route is the authority on who may record) and reports false.
     */
    private fun recordWithdrawalSpeed(umid: String, speed: PayoutSpeed): Boolean {
        val keyPair = try {
            ownKeyPair()
        } catch (_: Exception) {
            null
        } ?: return false // unreachable after a send, which needs the key - but never throw here

        val body = jsonBody("umid" to umid, "speed" to speed.wire)
        val url = config.apiBaseUrl.trimEnd('/') + WITHDRAWAL_SPEED_PATH
        for (attempt in 0 until 2) {
            if (attempt > 0) {
                try {
                    Thread.sleep(withdrawalSpeedRetryDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            try {
                // Signed per attempt: the timestamp is part of the signed message.
                val headers = LinkedHashMap<String, String>()
                headers["content-type"] = "application/json"
                headers.putAll(apiKeyAuthHeaders(WITHDRAWAL_SPEED_ROUTE_TAG, body, keyPair))
                val status = transport.apiPostStatus(url, headers, body, WITHDRAWAL_SPEED_TIMEOUT)
                if (status in 200..299) return true
                if (status != 503) return false
            } catch (_: Exception) {
                // Network error or timeout: fall through to the one retry.
            }
        }
        return false
    }

    /**
     * An L2 credit to another identity. Same hold semantics as [send].
     *
     * [wallet], when given, is the recipient's own WALLET stream id - set by
     * [send] when [toIdentity] was resolved from an L1 address rather than
     * named directly, so the contract can confirm the wallet's owner still
     * matches before crediting it. [toAddress], when given, is the L1
     * address this transfer stands in for - audit/display only. Both are
     * forwarded to [Transactions.transferOnLedger] verbatim; see its doc
     * comment for exactly where each is written.
     *
     * [amount] is a HUMAN DECIMAL string, e.g. `"0.001"` - never raw smallest
     * units, and never a float. Scaled to raw exactly once here, against the
     * chain's native decimals or (for a token) the on-ledger registry's
     * decimals for it - see [scaleSendAmount]. An unknown token is refused
     * rather than scaled against a guess.
     *
     * [tenant] tags this transfer for a tenant this identity is a MEMBER of,
     * in the tenant's `membership` signing mode: `tenant.id` is the tenant's
     * (or sub-tenant's) master stream id, the one the identity joined. The SDK
     * reads that master (and a sub-tenant's parent) and this identity's own
     * stream straight from the ledger nodes, each accepted only when
     * [nodeReadQuorum] nodes (default 1: one node, read in order) return the same state, and refuses
     * early with `TENANT_NOT_MEMBER` (no record or revoked; no membership lease),
     * `TENANT_NEEDS_GATEWAY` (a `live` tenant) or `TENANT_READ_FAILED`. It then
     * builds the tagged transfer exactly as the tenant gateway's `/v1/prepare`
     * would (the quoted fee as `maxFee`, the shard as an unsigned `$o.tenant`),
     * signs it and sends it to the ledger nodes itself, entering at the tenant
     * family's node: no tenant-gateway signature is needed. The tenant fee is
     * charged on top of the amount in the same asset; [SendResult.tenant] says
     * how much. No gateway is contacted for the reads unless
     * [nodeReadGatewayFallback] is set.
     */
    @JvmOverloads
    fun transferOnLedger(
        chain: String,
        amount: String,
        toIdentity: String,
        token: String = NATIVE_TOKEN_KEY,
        fixedExpireAt: Long? = null,
        wallet: String? = null,
        toAddress: String? = null,
        ref: String? = null,
        repeat: Boolean = false,
        tenant: TenantRef? = null,
        maxTenantFee: String? = null,
    ): SendResult = transferOnLedgerOnce(
        chain, amount, toIdentity, token, fixedExpireAt, wallet, toAddress, ref, repeat, tenant, maxTenantFee, null,
    )

    /**
     * [transferOnLedger]; [retryOf] is set on the one tagged rebuild after a remembered switch-off went stale: the
     * refusal that started it, thrown as is (no second send) when the fresh reads find no usable tenancy.
     */
    private fun transferOnLedgerOnce(
        chain: String,
        amount: String,
        toIdentity: String,
        token: String,
        fixedExpireAt: Long?,
        wallet: String?,
        toAddress: String?,
        ref: String?,
        repeat: Boolean,
        tenant: TenantRef?,
        maxTenantFee: String?,
        retryOf: VarnirException?,
    ): SendResult {
        validateRef(ref, "transferOnLedger")
        val chainConfig = Networks.chainConfig(chain)
        val (tokenKey, rawAmount) = scaleSendAmount(chainConfig, chain, token, amount)
        // Tag-free tenancy fees (plan B7): with no tenant, a member of a live
        // tenancy names its one valid shard on its own (ownTenancy).
        val (own, remembered) = if (tenant == null) ownTenancy(useMemory = maxTenantFee == null) else Pair(null, false)
        // A tenancy the ledger counts this identity a member of but whose config
        // the builder cannot use is sent untagged (the ledger decides).
        val built = if (tenant == null && own == null) null else try {
            buildTenantTagged(
                tenant ?: TenantRef(own!!.tenantId), chainConfig.ledgerCode, tokenKey, rawAmount, toIdentity,
                fixedExpireAt, wallet, toAddress, ref, repeat, own,
            )
        } catch (e: VarnirException) {
            if (own == null) throw e
            null
        }
        if (built == null && retryOf != null) throw retryOf
        if (built != null) {
            val tagged: MembershipTransfer = built
            // A tagged transfer also debits the tenant fee, in the same asset,
            // so it is checked against amount + fee.
            assertWithinAvailable(
                chainConfig.ledgerCode, tokenKey,
                (java.math.BigInteger(rawAmount) + java.math.BigInteger(tagged.quote.fee)).toString(),
                "transferOnLedger",
            )
            // A self-added tag carries the caller's cap as maxFee (refused here
            // below the quote), or with no cap the tag-free form (feeBoundShape).
            val tx = if (own != null || maxTenantFee != null) TenantTag.feeBoundShape(tagged.tx, tagged.quote.fee, maxTenantFee) else tagged.tx
            val response = try {
                submit(tx, identity, entryLabel = tagged.entryLabel)
            } catch (first: LedgerRejectionException) {
                // Refused only because tag-free fees are off: the same transfer
                // untagged, once (a tag this SDK added on its own only).
                if (own == null || first.afterTransportFailure || !TenantTag.isSwitchOffTagRefusal(first.message ?: "")) throw first
                val plain = Transactions.transferOnLedger(
                    identity, chainConfig.ledgerCode, tokenKey, rawAmount, toIdentity,
                    config.contractRef("cryptoTransfer"), config.namespace, fixedExpireAt,
                    wallet, toAddress, ref, repeat,
                )
                val second = try {
                    readSendResponse(submit(plain, identity), "l2")
                } catch (e: VarnirException) {
                    if ((e.message ?: "").contains(TenantTag.NAME_ITS_SHARD)) throw first
                    throw e
                }
                second.hold?.let { rememberHold(second.umid, it) }
                // The switch is off: skip self-tagging for a while (in memory only).
                tagFreeOff = TagFreeOff(System.currentTimeMillis() + TAG_FREE_OFF_MEMORY_MS, own.tmKey)
                return second
            }
            val sent = readSendResponse(response, "l2")
            sent.hold?.let { rememberHold(sent.umid, it) }
            return sent.copy(tenant = TenantTagInfo(tagged.shardId, tagged.quote))
        }
        // Advisory phantom-order guard (best-effort) - see assertWithinAvailable.
        assertWithinAvailable(chainConfig.ledgerCode, tokenKey, rawAmount, "transferOnLedger")
        val tx = Transactions.transferOnLedger(
            identity, chainConfig.ledgerCode, tokenKey, rawAmount, toIdentity,
            config.contractRef("cryptoTransfer"), config.namespace, fixedExpireAt,
            wallet, toAddress, ref, repeat,
        )
        val response = try {
            submit(tx, identity)
        } catch (e: VarnirException) {
            // Untagged only because a switch-off refusal was remembered, and
            // refused "name its shard": the switch has since been turned on.
            // Forget it and build the transfer again, tagged (fresh reads), once.
            if (!remembered || !(e.message ?: "").contains(TenantTag.NAME_ITS_SHARD)) throw e
            tagFreeOff = null
            if (retryOf != null || (e is LedgerRejectionException && e.afterTransportFailure)) throw e
            return transferOnLedgerOnce(
                chain, amount, toIdentity, token, fixedExpireAt, wallet, toAddress, ref, repeat, null, maxTenantFee, e,
            )
        }
        val sent = readSendResponse(response, "l2")
        sent.hold?.let { rememberHold(sent.umid, it) }
        return sent
    }

    /**
     * Resolve [token] to the key the ledger stores and scale [amount] - a
     * HUMAN DECIMAL string - to raw smallest units against its decimals: the
     * chain's own native decimals for [NATIVE_TOKEN_KEY], or the on-ledger
     * token registry's decimals for anything else (matching the TypeScript
     * reference's `toRawAmount` call in `send`/`transferOnLedger`). Shared by
     * [sendOnL1] and [transferOnLedger] so a decimal amount is scaled exactly
     * once per settlement path.
     *
     * @throws VarnirException [VarnirErrorCode.VALIDATION] when [token] is
     *   not described by the token registry - its decimals are then unknown,
     *   and scaling against a guess would misscale silently.
     */
    private fun scaleSendAmount(
        chainConfig: Networks.ChainConfig,
        chain: String,
        token: String,
        amount: String,
    ): Pair<String, String> {
        if (token == NATIVE_TOKEN_KEY) {
            return token to Amounts.toRaw(amount, chainConfig.nativeDecimals)
        }

        val normalised = normaliseTokenAddress(token)
        val described = getToken(chainConfig.ledgerCode, normalised)
        if (described?.decimals == null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "$token is not in the token registry for $chain, so its decimals are " +
                    "unknown and an amount cannot be scaled safely. Use listTokens() to " +
                    "see what this network credits.",
            )
        }
        return normalised to Amounts.toRaw(amount, described.decimals)
    }

    /**
     * Reads what a send created. The hold is read from `$responses` first (no
     * extra request); otherwise each created stream is read ONCE and checked
     * for both a proposal and a hold, so a send with no hold makes exactly the
     * reads it made before the hold existed - one per created stream, stopping
     * at a proposal.
     */
    internal fun readSendResponse(response: GsonObject, kind: String): SendResult {
        val umid = Json.str(response, "\$umid") ?: ""
        var hold = WithdrawalHolds.holdFromResponses(response.get("\$responses"), kind)

        // EVERY created stream is read until visible, not just the first:
        // reads go to whichever gateway answers, so a failover between two
        // reads can land on a node that has not written this commit yet.
        for (created in Json.array(Json.obj(response, "\$streams"), "new")) {
            val streamId = Json.str(created, "id") ?: continue
            val doc = readCreatedStream(streamId, umid)
            val proposal = proposalFromDoc(streamId, doc)
            if (proposal != null) return SendResult(umid, proposal)
            // The hold lives on the new `l1.presign` or `l2.hold` stream as a `hold` block.
            if (hold == null) hold = WithdrawalHolds.parseTransferHold(doc.get("hold"), streamId, kind)
        }
        return SendResult(umid, hold = hold)
    }

    /**
     * Backoff, in ms, between reads in [readCreatedStream]: six reads over
     * ~7.75 s. Internal and mutable only so tests can shorten it; not public API.
     */
    internal var createdStreamRetryDelaysMs: List<Long> = listOf(250, 500, 1_000, 2_000, 4_000)

    /**
     * A stream the transaction just created, read until it is visible.
     *
     * Read-after-write: the gateway may read a node that has not yet written
     * this commit (Activeledger v5's P2P commit replies before every peer has
     * written). A not-found read used to mean "not a proposal", which reported
     * a treasury-held send as settled. Every id in `$streams.new` exists once
     * the commit has landed, so not-found here is lag: retry with backoff, and
     * if it never appears, throw OUTCOME_UNKNOWN carrying the committed umid
     * rather than guess. It is not a resend signal.
     */
    private fun readCreatedStream(streamId: String, umid: String): GsonObject {
        // An interrupt (the JVM's cancellation) ends the read-back early but
        // still as OUTCOME_UNKNOWN: the transaction already committed, and a
        // bare InterruptedException reads as an abort a caller retries. The
        // interrupt flag is restored for the caller's own code.
        val delays = createdStreamRetryDelaysMs
        var interrupted: InterruptedException? = null
        try {
            for (attempt in 0..delays.size) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("interrupted during read-back")
                readStreamDoc(streamId)?.let { return it }
                if (attempt < delays.size) Thread.sleep(delays[attempt])
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            interrupted = e
        }
        throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "Transaction $umid COMMITTED, but the stream it created ($streamId) could not be read back, " +
                "so whether it was held for co-sign is unknown. Do NOT resend: check " +
                "getTransferProposal(\"$streamId\") once the gateways catch up.",
            cause = interrupted,
            committedUmid = umid,
        )
    }

    /**
     * Read a held proposal, or null if that stream is not one.
     *
     * The ordinary send path creates streams too, so "a stream was created" is
     * not evidence of a hold - `requiresTreasury` is.
     */
    fun getTransferProposal(streamId: String): TransferProposal? =
        readStreamDoc(streamId)?.let { proposalFromDoc(streamId, it) }

    /**
     * The tenant-tagged body for [transferOnLedger]'s `tenant` option: reads
     * the tenant master, a sub-tenant's parent and this identity's own stream
     * (for its `tm` record) from the ledger nodes, then builds it with
     * [TenantTag.buildMembershipTransfer], which refuses early with a
     * `TENANT_*` code.
     */
    /** What [ownTenancy] read: the tenancy this identity's own record makes it a member of, and the documents the tag is built from. */
    internal class OwnTenancy(val tenantId: String, val master: GsonObject?, val parent: GsonObject?, val state: GsonObject?, val tmKey: String)

    /** A switch-off refusal of a self-added tenancy tag, remembered until [until] for the record [tm]. */
    internal class TagFreeOff(val until: Long, val tm: String)

    /** The remembered switch-off refusal, in memory only (per client, never persisted). */
    @Volatile
    internal var tagFreeOff: TagFreeOff? = null

    /**
     * The tenancy this identity's own record makes it a member of
     * ([TenantTag.identityTenancy]), or null (untagged). Own stream unreadable
     * or absent, or no ledger nodes: null (the ledger decides). The tenancy
     * unreadable: TENANT_READ_FAILED. The flag is true when it is null only
     * because a switch-off refusal is remembered for this record; [useMemory]
     * false (a transfer with a maxTenantFee, a fee quote) skips that memory.
     * [kind] (`transfer`, `withdrawal`, `send`) names the operation in the
     * TENANT_READ_FAILED message.
     */
    internal fun ownTenancy(useMemory: Boolean = true, kind: String = "transfer"): Pair<OwnTenancy?, Boolean> {
        val none = Pair<OwnTenancy?, Boolean>(null, false)
        if (config.ledgerNodes.isEmpty()) return none
        val state = try {
            readAgreedStreams(listOf(identity)).getValue(identity).doc
        } catch (e: Exception) {
            return none
        }
        val tenantId = TenantTag.membershipTenancyId(state) ?: return none
        // A switch-off refusal remembered for this same membership record: send
        // untagged without reading the tenancy (in memory, per client).
        val tmKey = state?.get("tm")?.toString() ?: "null"
        // Not for a capped transfer: its capped form names the tenancy id, which
        // the ledger accepts with the switch off too.
        if (useMemory) tagFreeOff?.let { off ->
            if (System.currentTimeMillis() < off.until && off.tm == tmKey) return Pair(null, true)
            tagFreeOff = null
        }
        fun readOrNull(id: String, what: String): GsonObject? {
            val r = readAgreedStreams(listOf(id)).getValue(id)
            if (r.doc != null) return r.doc
            if (r.why.startsWith("not found")) return null
            throw VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "Could not read $what $id from the ledger nodes (${r.why}), so whether this $kind carries its " +
                    "tenancy fee is unknown. Nothing was signed. Retry shortly.",
            )
        }
        val master = readOrNull(tenantId, "this identity's tenancy")
        val parentEl = master?.get("parentId")
        val parentId = if (parentEl != null && parentEl.isJsonPrimitive && parentEl.asJsonPrimitive.isString) parentEl.asString else null
        val parent = if (!parentId.isNullOrEmpty()) readOrNull(parentId, "this identity's tenancy's parent") else null
        if (TenantTag.identityTenancy(identity, state, master, parent) == null) return none
        return Pair(OwnTenancy(tenantId, master, parent, state, tmKey), false)
    }

    /** What [buildOwnWithdrawal] decided: the member withdrawal or null (plain), whether only the memory made it plain, and the record read. */
    private class OwnWithdrawal(val built: MemberWithdrawal?, val remembered: Boolean, val tmKey: String?)

    /**
     * [sendOnL1]'s member-paid withdrawal (W2) for the tenancy this identity's
     * own record names, built from [plainTx] after the reads. `built` is null
     * to send the plain withdrawal: not a member the ledger counts, a
     * remembered switch-off refusal for the same record (`remembered`), or a
     * tenancy whose config the builder cannot use (the ledger decides). The
     * memory applies with a cap too. The caller's own cap, malformed or below
     * the quote, is refused: nothing signed.
     */
    private fun buildOwnWithdrawal(plainTx: () -> JsonObject, rawAmount: String, maxFee: String?): OwnWithdrawal {
        val (own, remembered) = ownTenancy(useMemory = true, kind = "withdrawal")
        if (own == null) return OwnWithdrawal(null, remembered, null)
        val built = try {
            TenantTag.buildMemberWithdrawal(
                MemberWithdrawalInput(
                    tx = plainTx(), from = identity, amount = rawAmount, tenantId = own.tenantId,
                    master = own.master, parent = own.parent, senderState = own.state, maxFee = maxFee,
                ),
            )
        } catch (e: VarnirException) {
            val m = e.message ?: ""
            if (m.startsWith("amount must") || m.startsWith("maxTenantFee must") || m.startsWith("This identity's tenancy now charges")) throw e
            null
        }
        return OwnWithdrawal(built, false, own.tmKey)
    }

    /**
     * The tenancy fee a send of [amountRaw] (smallest unit of the asset sent)
     * from this identity would carry, for the review a wallet shows before
     * signing, or null when this identity sends as the hub (no membership
     * record, a record without `m`, revoked, a stopped or `live` tenancy:
     * [TenantTag.identityTenancy], the rule [send] tags by). Priced with
     * [TenantTag.quoteMemberFee] from the master's current fee config:
     * `transfer` for a send that settles on the ledger, `withdrawal` for an L1
     * withdrawal (W2). The two differ: pass the one for the route to [send] as
     * `maxTenantFee` (or the larger when the route is not known), so a fee
     * that rose in between is refused before signing.
     *
     * Reads only (this identity's stream, its tenancy and a sub-tenancy's
     * parent, from the ledger nodes); signs nothing, so a read client may call it.
     *
     * @throws VarnirException VALIDATION for an amount that is not a
     *   whole-number string (before any read) or a fee config the quote cannot
     *   use; TENANT_READ_FAILED when the tenancy cannot be read.
     */
    fun quoteTenantFee(amountRaw: String): TenantFeeQuote? {
        if (!Regex("^[0-9]{1,40}$").matches(amountRaw)) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "amountRaw must be a whole-number string in the smallest unit of the asset sent.",
            )
        }
        val own = ownTenancy(useMemory = false, kind = "send").first ?: return null
        val cfg = own.master?.get("feeConfig")?.takeIf { it.isJsonObject }?.asJsonObject
        return try {
            TenantFeeQuote(
                tenantId = own.tenantId,
                shardId = TenantTag.shardStreamId(own.tenantId, TenantTag.shardIndexFor(identity, cfg)),
                transfer = TenantTag.quoteMemberFee(own.master, own.parent, "transfer", amountRaw),
                withdrawal = TenantTag.quoteMemberFee(own.master, own.parent, "withdrawal", amountRaw),
            )
        } catch (e: IllegalArgumentException) {
            throw VarnirException(VarnirErrorCode.VALIDATION, "This identity's tenancy fee cannot be quoted: ${e.message}")
        }
    }

    private fun buildTenantTagged(
        tenant: TenantRef,
        ledgerCode: String,
        tokenKey: String,
        amountRaw: String,
        toIdentity: String,
        fixedExpireAt: Long?,
        wallet: String?,
        toAddress: String?,
        ref: String?,
        repeat: Boolean,
        own: OwnTenancy? = null,
    ): MembershipTransfer {
        val tenantId = tenant.id
        if (!Regex("^[0-9a-f]{64}$").matches(tenantId)) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "tenant.id must be the 64-character hex id of the tenant master this identity joined.",
            )
        }
        val first = if (own != null) {
            mapOf(tenantId to AgreedStream(own.master, ""), identity to AgreedStream(own.state, ""))
        } else {
            readAgreedStreams(listOf(tenantId, identity))
        }
        val master = first.getValue(tenantId)
        val sender = first.getValue(identity)
        // An empty read is not found OR nodes that did not agree: neither proves "not a member".
        if (master.doc == null) {
            throw VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "Could not read the tenant master $tenantId from the ledger nodes (${master.why}). Check the id, or retry.",
            )
        }
        if (sender.doc == null) {
            throw VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "Could not read this identity's own stream ($identity) from the ledger nodes (${sender.why}), " +
                    "so its membership is unknown. Retry shortly.",
            )
        }
        val parentEl = master.doc.get("parentId")
        val parentId = if (parentEl != null && parentEl.isJsonPrimitive && parentEl.asJsonPrimitive.isString) parentEl.asString else null
        val parentRead = parentId?.let { if (own != null) AgreedStream(own.parent, "") else readAgreedStreams(listOf(it)).getValue(it) }
        if (parentId != null && parentRead?.doc == null) {
            throw VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "Could not read the sub-tenant's parent master $parentId from the ledger nodes (${parentRead?.why}). Retry shortly.",
            )
        }
        // Stamped after the node reads, so a slow read does not eat into the transfer's lease (as the TS client does).
        val expire = fixedExpireAt ?: (System.currentTimeMillis() + Transactions.LEDGER_TX_TTL_MS)
        // Written after the tag, in the order the untagged transfer writes them.
        val ownerExtra = LinkedHashMap<String, Any>()
        if (toAddress != null) ownerExtra["toAddress"] = toAddress
        if (ref != null) ownerExtra["ref"] = ref
        if (repeat) ownerExtra["repeat"] = true
        val toExtra = LinkedHashMap<String, Any>()
        if (wallet != null) toExtra["wallet"] = wallet
        return TenantTag.buildMembershipTransfer(
            MembershipTransferInput(
                cryptoTransferId = config.contract("cryptoTransfer"),
                namespace = config.namespace,
                from = identity,
                to = toIdentity,
                network = ledgerCode,
                token = tokenKey,
                amount = amountRaw,
                tenantId = tenantId,
                master = master.doc,
                parent = parentRead?.doc,
                senderState = sender.doc,
                expire = expire,
                ownerExtra = ownerExtra,
                toExtra = toExtra,
            )
        )
    }

    internal class AgreedStream(val doc: GsonObject?, val why: String)

    /**
     * Stream documents read straight from the ledger nodes with
     * [nodeReadQuorum] agreeing: per id, the agreed document, or null with
     * `why` (not found on a quorum, or no quorum). Only when
     * [nodeReadGatewayFallback] is set is a stream that reached no quorum read
     * through the gateways instead.
     */
    internal fun readAgreedStreams(
        ids: List<String>,
        quorum: Int = nodeReadQuorum,
        gatewayFallback: Boolean = nodeReadGatewayFallback,
    ): Map<String, AgreedStream> {
        val reads = NodeRead.readStreams(transport, config.ledgerNodes, ids, quorum)
        val out = LinkedHashMap<String, AgreedStream>()
        for (id in ids) {
            out[id] = when (val r = reads.getValue(id)) {
                is NodeReadResult.Ok ->
                    AgreedStream(r.doc, if (r.doc != null) "" else if (quorum == 1) "not found on the ledger node asked" else "not found on $quorum agreeing nodes")
                is NodeReadResult.Failed ->
                    if (gatewayFallback) {
                        AgreedStream(readStreamDoc(id), "${r.reason}; the gateway fallback found nothing either")
                    } else {
                        AgreedStream(null, r.reason)
                    }
            }
        }
        return out
    }

    /** One stream's document off the gateways, or null for a not-found/error body or a gateway failure. */
    internal fun readStreamDoc(streamId: String): GsonObject? {
        require(!streamId.contains(":volatile")) {
            // Refuse to even ASK for a volatile document: a bug that fed one of
            // these into a read would put a key share on the wire.
            "refusing to read a :volatile stream - those carry key material"
        }

        val document = try {
            transport.gatewayGet(config.gateways, "/console/stream/${encodeSegment(streamId)}")
        } catch (_: VarnirException) {
            return null
        }

        if (!document.isJsonObject) return null
        val obj = document.asJsonObject
        if (obj.get("notFound")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true) return null
        if (obj.get("error")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString } == true) return null
        return obj
    }

    /**
     * Whether tag-free tenancy fees (`tenantFeeFromIdentity`) are on, as more than half of this network's ledger nodes
     * serve Varnir.CryptoTransfer's contract data ([TagFreeSwitch.readFromNodes]). Cached a few minutes; never throws;
     * anything it cannot read is false (OFF). [fresh] asks the nodes now (the last check before signing); it still
     * fails closed. Reads only; signs nothing.
     */
    @JvmOverloads
    fun readTagFreeFeesOn(fresh: Boolean = false): Boolean =
        TagFreeSwitch.readFromNodes(transport, config.ledgerNodes, config.contracts["cryptoTransfer"], fresh)

    /** A treasury proposal read off its stream document, or null when it is not one. */
    internal fun proposalFromDoc(streamId: String, obj: GsonObject): TransferProposal? {
        if (!obj.has("requiresTreasury")) return null

        return TransferProposal(
            id = streamId,
            umid = Json.str(obj, "umid"),
            request = Json.obj(obj, "request"),
            // `approved` and `voided`, NOT `approvedBy`/`voidedBy`. The
            // contract's terminal marker is the umid of the confirming or
            // voiding transaction, stored under the short name - and
            // `approvedBy` simply does not exist on the document. Reading it
            // returns null forever, so isSettled never sees a confirmed
            // proposal and listPendingApprovals reports it as outstanding work
            // indefinitely. The Python port had this right; the third port is
            // what caught the other two.
            approvedBy = Json.str(obj, "approved"),
            approvedAt = Json.str(obj, "approvedAt"),
            proposedBy = Json.str(obj, "proposedBy"),
            voidedBy = Json.str(obj, "voided"),
            voidedAt = Json.str(obj, "voidedAt"),
            expiresAt = Json.str(obj, "expiresAt"),
            entry = Json.str(obj, "entry"),
            recipient = Json.obj(obj, "recipient").let { stored ->
                Json.str(stored, "stream")?.let { stream ->
                    ProposalRecipient(stream, Json.str(stored, "wallet"), Json.str(stored, "toAddress"))
                }
            },
            tenantFeeShard = TenantTag.proposalEscrowShard(obj),
            tenantFee = obj.get("tenantFee")?.takeIf { it.isJsonObject }?.asJsonObject?.let { fee ->
                val state = stringField(fee, "state")
                val shard = stringField(fee, "shard")
                if (state == null || shard == null) null
                else ProposalTenantFee(state, shard, stringField(fee, "tenantId"), stringField(fee, "fee"), stringField(fee, "asset"))
            },
            // Both fields strings, else no invoice (an id of 7 is not one); any other field is dropped.
            invoice = obj.get("invoice")?.takeIf { it.isJsonObject }?.asJsonObject?.let { stored ->
                val invoiceId = stringField(stored, "id")
                val wallet = stringField(stored, "wallet")
                if (invoiceId == null || wallet == null) null else ProposalInvoice(invoiceId, wallet)
            },
        )
    }

    /** A field only when its JSON value really is a string (a number or boolean is not one). */
    private fun stringField(doc: GsonObject, name: String): String? =
        doc.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    /**
     * Onboard this identity. Idempotent.
     *
     * An identity that already exists is a success, not an error: the ledger
     * answers "Stream Name Exists", which classifies as
     * [VarnirErrorCode.ALREADY_SETTLED] and is swallowed here. That is what
     * makes the derived identity id usable before onboarding has happened.
     */
    @JvmOverloads
    fun onboard(keyType: String = Keys.SECP256K1): String {
        val key = requireKey("onboard")

        // The key's own tag decides, not the argument: a caller holding a
        // Falcon key should not also have to say so, and a disagreement
        // between the two is a bug rather than a choice.
        val actualType = Keys.keyTypeOf(key)
        require(keyType == Keys.SECP256K1 || keyType == actualType) {
            "onboard: keyType '$keyType' does not match the private key's actual " +
                "type '$actualType'."
        }

        // The ledger stores the UNTAGGED public key and its type in separate
        // fields, so what goes on the wire is the bare value whichever
        // primitive this is.
        val publicKey = Keys.onWirePublicKey(
            if (actualType == Keys.SECP256K1) Signing.publicKeyForPrivateKey(key)
            else Keys.publicKeyOfPostQuantumPrivateKey(key)
        )

        val tx = Transactions.onboard(
            publicKey, actualType, config.contractRef("onboard"), config.namespace,
        )

        try {
            submit(tx, "otk", selfSign = true)
        } catch (exception: VarnirException) {
            // Already onboarded. The id was derivable all along.
            // Onboarding the same key again returns the identity it already made.
            if (exception.code != VarnirErrorCode.ALREADY_SETTLED) throw exception.repeatSafe(true)
        }
        return identity
    }

    override fun toString(): String = "VarnirClient(identity=$identity, network=${config.name})"
}

/** Tickers an older stream may key a balance by, with their symbol and decimals; a registry hit always wins. */
private val LEGACY_SYMBOL_DECIMALS: Map<String, Pair<String, Int>> = mapOf(
    "USDT" to ("USDT" to 6),
    "TETHER" to ("USDT" to 6),
)

private val IDENTITY_ID_REGEX = Regex("^[0-9a-f]{64}\$")

/**
 * Whether [value] is a Varnir identity id - exactly 64 lowercase hex
 * characters, no `0x` - as opposed to an L1 address. [VarnirClient.send]
 * uses this to decide whether `to` names an identity directly (settle on the
 * ledger, no lookup needed) or might instead be an address of a Varnir
 * wallet (needs a `GET /wallets/by-address/...` lookup to find out).
 */
fun isIdentityId(value: String): Boolean = IDENTITY_ID_REGEX.matches(value)

/**
 * Whether [error] is [Transport.gatewayGetChecked] reporting an HTTP 404 -
 * "not a Varnir address" for [VarnirClient.send]'s routing lookup, as
 * opposed to any other failure (a genuine outage, a timeout, a 5xx). See
 * [GatewayHttpException].
 */
private fun isNotFound(error: Throwable): Boolean =
    error is GatewayHttpException && error.status == 404

/**
 * Fail fast, before any request, on a `ref` outside 1-256 characters.
 * Matches the TypeScript reference's `repeatFields` validation exactly -
 * same bound, same message shape.
 */
private fun validateRef(ref: String?, method: String) {
    if (ref != null && (ref.isEmpty() || ref.length > 256)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "$method: ref must be a string of 1-256 characters")
    }
}

/**
 * The token registry document (`{tokens: {network: {address: {symbol, decimals, enabled, ...}}}}`) as a list.
 * The one parser for the gateway read ([VarnirClient.listTokens]) and the agreed node read the invoices use.
 */
internal fun parseTokenRegistry(document: com.google.gson.JsonElement?): List<VarnirToken> {
    val registry = Json.obj(document, "tokens")

    return registry.entrySet().flatMap { (network, tokens) ->
        if (!tokens.isJsonObject) emptyList()
        else tokens.asJsonObject.entrySet().map { (address, meta) ->
            val flag = if (meta.isJsonObject) meta.asJsonObject.get("enabled") else null
            VarnirToken(
                network = network,
                address = address,
                symbol = Json.str(meta, "symbol"),
                decimals = Json.nullableInt(meta, "decimals"),
                enabled = if (flag != null && flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean) flag.asBoolean else null,
            )
        }
    }
}
