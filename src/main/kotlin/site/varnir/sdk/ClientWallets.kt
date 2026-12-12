package site.varnir.sdk

import io.activeledger.sdk.json.JsonObject

/** Every L1 wallet assigned to this identity. */
fun VarnirClient.listWallets(): List<VarnirWallet> {
        val rows = transport.gatewayGet(config.gateways, "/users/${encodeSegment(identity)}/wallets")
    if (!rows.isJsonArray) return emptyList()

    return rows.asJsonArray.mapNotNull { row ->
        val network = Json.str(row, "network") ?: return@mapNotNull null
        val id = Json.str(row, "id") ?: return@mapNotNull null
        val address = Json.str(row, "address") ?: return@mapNotNull null

        // An unknown chain is skipped rather than guessed: a wallet this build
        // does not understand cannot be addressed safely.
        val alias = Networks.chainFromLedgerCode(network)
            ?: runCatching { Networks.chainConfig(network).alias }.getOrNull()
            ?: return@mapNotNull null

        VarnirWallet(
            id = id,
            address = address,
            chain = alias,
            symbol = Networks.chainConfig(alias).nativeSymbol,
            keyMethod = Json.str(row, "key_method") ?: "standard",
        )
    }
}

/**
 * This identity's wallet on a chain - the existing one if it has one, a freshly
 * claimed and assigned one if not.
 *
 * The usual entry point: calling it repeatedly is safe and cheap.
 */
@JvmOverloads
fun VarnirClient.getWallet(chain: String, keyMethod: String = "standard"): VarnirWallet {
    val alias = Networks.chainConfig(chain).alias
    return listWallets().firstOrNull { it.chain == alias } ?: createWallet(chain, keyMethod)
}

/**
 * Claim a pregenerated L1 wallet from the pool and assign it to this identity
 * on-chain.
 *
 * The gateway only hands out which wallet is currently free; it never signs the
 * assignment. Ownership is established by a `Varnir.AssignOwner` transaction
 * signed with this identity's own key, so nothing server-side decides who owns
 * what. AssignOwner's own vote rejects an already-owned wallet, which makes a
 * race against another caller claiming the same id surface as an error to retry
 * rather than needing any reservation layer.
 */
@JvmOverloads
fun VarnirClient.createWallet(chain: String, keyMethod: String = "standard"): VarnirWallet =
    claimAndAssign(listOf(chain to keyMethod)).single()

private const val ASSIGN_ATTEMPTS = 3
private val KEY_ALREADY_ASSIGNED = Regex("key already assigned", RegexOption.IGNORE_CASE)

/**
 * Claims one pool wallet per (chain, keyMethod) spec and assigns them all to
 * this identity in ONE AssignOwner transaction (the contract assigns every
 * `$o` stream), so several wallets cost one ledger round and lock this
 * identity once rather than once per wallet. Returns the wallets in spec order.
 *
 * Read-after-write (v5 audit §4.2 #3), tolerates lag: a gateway marks a pool
 * wallet assigned only when the AssignOwner event reaches it, so a claim can
 * pick one another caller just took. The contract refuses the whole
 * transaction ("Key already assigned"); nothing is assigned twice. The
 * gateway leases a wallet it hands out, so claiming again gets a different
 * one: that refusal is retried with fresh claims, up to [ASSIGN_ATTEMPTS]
 * attempts in all. Any other error is thrown at once.
 */
internal fun VarnirClient.claimAndAssign(specs: List<Pair<String, String>>): List<VarnirWallet> {
    var attempt = 1
    while (true) {
        val claims = specs.map { (chain, keyMethod) -> claimFromAnyGateway(Networks.chainConfig(chain), keyMethod) }

        // One wallet keeps the original `wallet` label; more get wallet2, wallet3...
        val outputs = JsonObject()
        claims.forEachIndexed { i, claim ->
            outputs.put(if (i == 0) "wallet" else "wallet${i + 1}", JsonObject().put("\$stream", claim.id))
        }

        val tx = JsonObject()
            .put("\$contract", config.contractRef("assignOwner"))
            .put("\$namespace", config.namespace)
            // The owner is an INPUT, not an output - AssignOwner's vote reads
            // $i.owner, so the owner's own signature is what authorises this.
            .put(
                "\$i",
                JsonObject().put(
                    "owner",
                    JsonObject().put("\$stream", identity).put("personal", true),
                ),
            )
            .put("\$o", outputs)
        // Time-bound and make the tx unique BEFORE signing; the signature is
        // keyed by the identity's STREAM ID (submit's sigKey), not by the $i
        // object key - keying it 'owner' fails with "Input Signature Incorrect".
        Transactions.stampExpiry(tx)

        try {
            submit(tx, identity)
        } catch (exception: Exception) {
            val alreadyAssigned = KEY_ALREADY_ASSIGNED.containsMatchIn(exception.message.orEmpty())
            if (attempt < ASSIGN_ATTEMPTS && alreadyAssigned) {
                attempt++
                continue
            }
            throw exception
        }

        return claims.mapIndexed { i, claim ->
            val (chain, keyMethod) = specs[i]
            val chainConfig = Networks.chainConfig(chain)
            VarnirWallet(
                id = claim.id,
                address = claim.address,
                chain = chainConfig.alias,
                symbol = chainConfig.nativeSymbol,
                keyMethod = claim.keyMethod ?: keyMethod,
            )
        }
    }
}

private data class PregenClaim(val id: String, val address: String, val keyMethod: String?)

/**
 * Claim a pregenerated wallet, trying EVERY gateway rather than only the first
 * that answers.
 *
 * [Transport] fails over on transport errors alone, which is right for a read
 * every gateway answers identically. A pool claim is not one of those: each
 * gateway serves from its own watchlist, those watchlists drift apart in
 * practice, and a gateway with nothing left replies 200 with an error body - so
 * the usual failover never triggers and the claim fails with wallets sitting on
 * the gateway next door. Seen locally with one gateway on zero while three
 * others held four each.
 *
 * "No wallet here" is a node-local answer rather than a network-wide truth,
 * which is what makes trying the next one correct instead of merely hopeful -
 * unlike a ledger rejection, where every node agrees and moving on is just
 * asking a second time for the same no.
 */
private fun VarnirClient.claimFromAnyGateway(
    chainConfig: Networks.ChainConfig,
    keyMethod: String,
): PregenClaim {
    val path = "/pregen-pool/claim/${encodeSegment(chainConfig.alias)}" +
        "/${encodeSegment(chainConfig.poolSymbol)}/${encodeSegment(keyMethod)}" +
        // ?identity= lets the gateway refuse an account already past its wallet cap.
        "?identity=${encodeSegment(identity)}"

    var lastError: String? = null

    for (gateway in config.gateways) {
        val claim = try {
            transport.gatewayGet(listOf(gateway), path)
        } catch (exception: VarnirException) {
            lastError = exception.message
            continue
        }

        // A plan refusal is the account's, not this gateway's: every gateway
        // would say the same.
        val planRefusal = PlanLimits.parsePlanLimit(claim)
        if (planRefusal != null) {
            throw VarnirException(VarnirErrorCode.PLAN_LIMIT, planRefusal.error, planLimit = planRefusal)
        }
        if (Json.str(claim, "code") == "plan_limit") {
            throw VarnirException(
                VarnirErrorCode.PLAN_LIMIT,
                Json.str(claim, "error") ?: "plan limit reached",
            )
        }

        val error = Json.str(claim, "error")
        if (error != null) {
            lastError = error
            continue
        }

        val id = Json.str(claim, "id")
        val address = Json.str(claim, "address")
        if (id != null && address != null) {
            return PregenClaim(id, address, Json.str(claim, "key_method"))
        }
        lastError = "$gateway returned no wallet for ${chainConfig.alias}."
    }

    throw VarnirException(
        VarnirErrorCode.NOT_FOUND,
        "no ${chainConfig.alias} wallet could be claimed from any of the " +
            "${config.gateways.size} gateways. Last answer: ${lastError ?: "none"}",
    )
}

/**
 * This identity's wallet balances as the CHAIN reports them.
 *
 * L1, not L2: a live read against the chain rather than the ledger's own
 * book-keeping. The two disagree whenever a deposit has landed on chain but not
 * yet been credited, which is exactly when a caller is most likely to be
 * looking.
 */
fun VarnirClient.getWalletL1Balances(chain: String): List<VarnirWalletL1Balance> {
    val chainConfig = Networks.chainConfig(chain)
    val wallets = listWallets().filter { it.chain == chainConfig.alias }
    if (wallets.isEmpty()) return emptyList()

    val body = jsonBody(
        "network" to chainConfig.alias,
        "addresses" to wallets.map { it.address },
    )

    val response = transport.gatewayPost(config.gateways, "/l1-native-balance", body)
    if (Json.str(response, "status") != "ok") {
        val message = Json.str(response, "error") ?: "reading L1 wallet balances failed."
        throw VarnirException(Errors.classifyRejectionMessage(message), message)
    }

    val balances = Json.obj(response, "balances")
    return wallets.map { wallet ->
        val raw = Json.str(balances, wallet.address)
        VarnirWalletL1Balance(
            wallet = wallet,
            raw = raw,
            amount = raw?.let { Amounts.fromRaw(it, chainConfig.nativeDecimals) },
        )
    }
}

/**
 * An L1 contract address as the registry and the L2 partition key store it:
 * lowercase, no `0x` or Tron `41` prefix.
 *
 * Mirrors minigate's own normalisation - if the two ever disagreed, every
 * deposit of that token would miss its registry entry in silence.
 */
fun normaliseTokenAddress(address: String): String {
    val normalised = address.trim().lowercase()
    return when {
        normalised.startsWith("0x") -> normalised.substring(2)
        normalised.startsWith("41") && normalised.length == 42 -> normalised.substring(2)
        else -> normalised
    }
}
