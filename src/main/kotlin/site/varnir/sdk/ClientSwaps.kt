package site.varnir.sdk

import io.activeledger.sdk.json.JsonObject

/** One side of a direct swap: who, and what they put in. */
data class SwapLeg(
    val identity: String,
    val chain: String,
    val amount: String,
    val token: String? = null,
)

/**
 * A co-signed swap, part-built.
 *
 * Both parties sign the SAME transaction, so this is passed between them
 * gathering signatures. [body] must not be rebuilt once anyone has signed: each
 * signature covers the exact bytes as they stood.
 */
class SwapTx internal constructor(
    /** The `$tx` both parties sign. */
    val body: JsonObject,
) {
    /** Signatures gathered so far, keyed by identity stream id. */
    val sigs: MutableMap<String, String> = LinkedHashMap()

    /** The exact bytes each party signs. */
    fun canonical(): String = Transactions.canonical(body)

    /**
     * The full envelope, as submitted. `$sigs` before `$tx`, matching the
     * TypeScript reference's own `{$sigs, $tx}` object literal order - see
     * the note on [Transactions.envelope].
     */
    internal fun envelope(): JsonObject {
        val signatures = JsonObject()
        for ((key, value) in sigs) signatures.put(key, value)

        return JsonObject().put("\$sigs", signatures).put("\$tx", body)
    }
}

/**
 * Build a direct, co-signed swap between two identities.
 *
 * Both legs settle in one transaction or neither does. Unlike an order, nothing
 * rests: both parties are expected to be live, and both sign the same
 * transaction before it is submitted.
 *
 * Because both assets are L2 balances on the same ledger, the two legs may be
 * on DIFFERENT chains - Tron USDT one way and Sepolia ETH the other is the same
 * operation twice, not a bridge.
 */
fun VarnirClient.buildSwap(maker: SwapLeg, taker: SwapLeg): SwapTx {
    val swapContract = try {
        config.contract("swap")
    } catch (_: IllegalArgumentException) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "buildSwap: this network has no Varnir.Swap contract configured.",
        )
    }

    if (maker.identity.isEmpty() || taker.identity.isEmpty()) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "a swap leg is missing an identity.")
    }
    if (maker.identity == taker.identity) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "a swap needs two different identities (maker and taker cannot be the same).",
        )
    }

    val makerLeg = resolveSwapLeg(maker, "maker")
    val takerLeg = resolveSwapLeg(taker, "taker")
    // Advisory phantom-order guard on the maker leg, but only when the maker is
    // THIS identity (reserved is computed for this identity's own resting
    // orders). Best-effort - see assertWithinAvailable.
    if (maker.identity == identity) {
        assertWithinAvailable(makerLeg.getString("network"), makerLeg.getString("token"), makerLeg.getString("amount"), "buildSwap")
    }

    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "swap")
        .put("\$i", JsonObject().put("maker", makerLeg).put("taker", takerLeg))
    // Time-bound the co-signed tx: the maker's leg cannot rest indefinitely
    // while waiting for the other signature.
    Transactions.stampExpiry(tx)

    return SwapTx(tx)
}

private fun VarnirClient.resolveSwapLeg(leg: SwapLeg, label: String): JsonObject {
    val chainConfig = Networks.chainConfig(leg.chain)
    var tokenKey = NATIVE_TOKEN_KEY
    var decimals = chainConfig.nativeDecimals

    if (leg.token != null) {
        val normalised = normaliseTokenAddress(leg.token)
        val described = getToken(chainConfig.ledgerCode, normalised)
        if (described?.decimals == null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "${leg.token} is not in the token registry for ${leg.chain}, so its " +
                    "decimals are unknown and the swap $label amount cannot be scaled safely.",
            )
        }
        tokenKey = normalised
        decimals = described.decimals
    }

    // $stream first, then the resolved fields in their own order - this is the
    // input shape the contract reads.
    return JsonObject()
        .put("\$stream", leg.identity)
        .put("network", chainConfig.ledgerCode)
        .put("token", tokenKey)
        .put("amount", Amounts.toRaw(leg.amount, decimals))
}

/**
 * Add this client's signature to a swap.
 *
 * Each party signs on their own client, over the **same** bytes. The returned
 * object carries one more signature, ready to be threaded to the other party
 * and then submitted.
 */
fun VarnirClient.signSwap(tx: SwapTx): SwapTx {
    tx.sigs[identity] = Signing.signPayload(tx.canonical(), requireKey("signSwap"))
    return tx
}

/**
 * Submit a swap both parties have signed.
 *
 * Refuses a swap carrying fewer than two signatures. The ledger would refuse it
 * too, but "this needs the other party's signature" is a more useful answer
 * than a signature rejection that names neither party.
 */
fun VarnirClient.submitSwap(tx: SwapTx): String {
    if (tx.sigs.isEmpty()) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "a swap needs both parties' signatures and carries none. Each " +
                "party calls signSwap on their own client before it is submitted.",
        )
    }

    val response = transport.sendToAnyNode(
        config.ledgerNodes, Transactions.canonical(tx.envelope())
    )

    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the ledger accepted the swap but returned no transaction id to track it by.",
    )
}
