package site.varnir.sdk

import com.google.gson.JsonElement
import io.activeledger.sdk.json.JsonNumber
import io.activeledger.sdk.json.JsonObject
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/** One side of a trade: an asset and how much of it. */
data class OrderLeg(
    val chain: String,
    val amount: String,
    val token: String? = null,
)

/**
 * An order and the maker's signature over it.
 *
 * [order] is kept as the exact object that was signed. The contract
 * re-serialises it to verify the signature and recompute the hash, so it must
 * never be rebuilt from parts - a different key order is a different signature.
 */
data class SignedOrder(
    val order: JsonObject,
    val sig: String,
    val orderHash: String,
) {
    /** The order's canonical bytes - what was signed and hashed. */
    fun canonical(): String = Transactions.canonical(order)
}

/** A resting order as the gateway's book holds it. */
data class OrderBookEntry(
    val order: JsonObject,
    val sig: String?,
    val orderHash: String,
    /** When the gateway first saw it. Used for price-time priority. */
    val receivedAt: Long,
)

/** What a market order actually did. */
data class MarketOrderResult(
    val fills: List<Pair<String, String>>,
    val spentGive: String,
    val receivedWant: String,
    val unfilledGive: String,
)

/** Basis-point denominator. 1 bps = 1/10000 = 0.01%. */
private const val BPS_DENOMINATOR = 10_000

/** A market order's default tolerance below the best crossing rate: 0.5%. */
const val DEFAULT_MARKET_SLIPPAGE_BPS = 50

internal fun VarnirClient.requireSwapContract(what: String): String = try {
    config.contract("swap")
} catch (_: IllegalArgumentException) {
    throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "$what: this network has no Varnir.Swap contract configured. Deploy it and " +
            "set its id before trading.",
    )
}

/** Resolve an asset leg to the network, partition key and raw amount the book stores. */
internal fun VarnirClient.resolveAssetLeg(leg: OrderLeg, label: String): JsonObject {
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
                    "decimals are unknown and the $label amount cannot be scaled safely.",
            )
        }
        tokenKey = normalised
        decimals = described.decimals
    }

    return JsonObject()
        .put("network", chainConfig.ledgerCode)
        .put("token", tokenKey)
        .put("amount", Amounts.toRaw(leg.amount, decimals))
}

/**
 * Sign a resting order, off-ledger. Nothing is submitted.
 *
 * **Field order here IS the signed message.** The contract re-serialises this
 * exact object to verify the signature and recompute the hash, so it must not
 * be reordered. `domain` binds the order to this deployment.
 *
 * [salt] is an idempotency handle: the same salt reproduces the same signed
 * bytes and the same order hash on a retry. A fresh random one by default.
 */
@JvmOverloads
fun VarnirClient.createOrder(
    give: OrderLeg,
    want: OrderLeg,
    expireMs: Long,
    salt: String? = null,
): SignedOrder {
    val swapContract = requireSwapContract("createOrder")
    val key = requireKey("createOrder")

    val giveLeg = resolveAssetLeg(give, "order give")
    val wantLeg = resolveAssetLeg(want, "order want")
    // Advisory phantom-order guard: a new order's `give` cannot exceed what is
    // still AVAILABLE (total minus what other open orders already reserve), or
    // one of them would be left unfillable. Best-effort - see assertWithinAvailable.
    assertWithinAvailable(giveLeg.getString("network"), giveLeg.getString("token"), giveLeg.getString("amount"), "createOrder")

    val saltHex = if (salt != null) {
        val candidate = if (salt.startsWith("0x", ignoreCase = true)) salt.substring(2) else salt
        require(candidate.isNotEmpty() && candidate.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            "createOrder: salt must be a hex string when supplied."
        }
        salt
    } else {
        val random = ByteArray(32)
        SecureRandom().nextBytes(random)
        random.joinToString("") { "%02x".format(it) }
    }

    val order = JsonObject()
        .put("maker", identity)
        .put("give", giveLeg)
        .put("want", wantLeg)
        .put("expire", expireMs)
        .put("salt", saltHex)
        .put(
            "domain",
            JsonObject().put("namespace", config.namespace).put("contract", swapContract),
        )

    val canonical = Transactions.canonical(order)
    return SignedOrder(order, Signing.signPayload(canonical, key), computeOrderHash(canonical))
}

/**
 * The order hash exactly as `Varnir.Swap` computes it: hex SHA-256 of the
 * order's canonical JSON.
 */
private fun computeOrderHash(canonical: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Fill a maker's resting order. THIS client is the taker.
 *
 * One ledger transaction settles both legs or neither.
 *
 * **Partial fills:** pass [fillAmount] - a portion of the order's `want`, in
 * smallest units - to take only part of it. The maker's give is pro-rata at the
 * order's OWN signed rate, and that must divide evenly: a fill leaving a
 * fractional smallest unit is rejected here and by the contract, so no dust is
 * ever created. The fill amount is NOT part of the maker's signature, so a
 * partial fill needs no new signature from them.
 *
 * **Taker limit:** [minReceive] is this fill's own floor. A fill always settles
 * at the maker's signed rate, never worse for the taker, so this only ever
 * rejects a fill paying out LESS than the floor - it never changes the settled
 * rate.
 */
@JvmOverloads
fun VarnirClient.fillOrder(
    signed: SignedOrder,
    fillAmount: String? = null,
    minReceive: String? = null,
): String {
    val swapContract = requireSwapContract("fillOrder")

    val maker = signed.order.getString("maker")
    require(maker != identity) {
        "you cannot fill your own order (maker and taker are the same identity)."
    }

    val want = signed.order.getObject("want")
    val give = signed.order.getObject("give")
    val wantAmount = BigInteger(want.getString("amount"))
    val giveAmount = BigInteger(give.getString("amount"))

    var fillWant = wantAmount
    if (fillAmount != null) {
        require(fillAmount.isNotEmpty() && fillAmount.all { it.isDigit() }) {
            "fillAmount must be a decimal integer string in smallest units."
        }
        fillWant = BigInteger(fillAmount)
        require(fillWant > BigInteger.ZERO) { "fillAmount must be greater than 0." }
        require(fillWant <= wantAmount) {
            "fillAmount $fillAmount exceeds the order's want of $wantAmount."
        }
        require((giveAmount * fillWant).mod(wantAmount) == BigInteger.ZERO) {
            "a partial fill of $fillAmount does not divide the order evenly (give " +
                "$giveAmount / want $wantAmount) - it would leave fractional-unit dust. " +
                "Pick a fill amount where give x fill is divisible by want."
        }
    }

    if (minReceive != null) {
        require(minReceive.isNotEmpty() && minReceive.all { it.isDigit() }) {
            "minReceive must be a decimal integer string in smallest units."
        }
        require(BigInteger(minReceive) > BigInteger.ZERO) {
            "minReceive must be greater than 0."
        }
    }

    val taker = JsonObject()
        .put("\$stream", identity)
        .put("network", want.getString("network"))
        .put("token", want.getString("token"))
        .put("amount", fillWant.toString())
    // Appended only when supplied, so an omitted minReceive leaves the signed
    // bytes identical to a build from before the option existed.
    if (minReceive != null) taker.put("minReceive", minReceive)

    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "fill")
        // The taker GIVES this fill's portion of the order's want leg, and
        // signs. The maker rides in $o - writable without the maker signing -
        // carrying its signed order for the contract to verify.
        .put("\$i", JsonObject().put("taker", taker))
        .put(
            "\$o",
            JsonObject().put(
                "maker",
                JsonObject()
                    .put("\$stream", maker)
                    .put("order", signed.order)
                    .put("sig", signed.sig),
            ),
        )
    Transactions.stampExpiry(tx)

    val response = submit(tx, identity)
    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.OUTCOME_UNKNOWN,
        "The ledger accepted the fill but returned no transaction id to track it by.",
    )
}

/**
 * Settle an auto-match: BOTH parties rest as signed orders and this client is
 * the neutral submitter.
 *
 * Neither party is live, so both ride in `$o` and `Varnir.Swap` verifies both
 * order signatures in-contract. Funds move ONLY by those two verified
 * signatures; this client authorises the submission, never any fund movement,
 * so only the traders' signatures move funds.
 *
 * Full-fill only: the two orders must be exact counterparts.
 */
fun VarnirClient.matchOrders(a: SignedOrder, b: SignedOrder): String {
    val swapContract = requireSwapContract("matchOrders")

    val makerA = a.order.getString("maker")
    val makerB = b.order.getString("maker")
    require(makerA != makerB) {
        "cannot match two orders from the same identity (self-trade)."
    }

    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "match")
        // `submitter`, NOT `matcher`. Varnir.Swap reads
        // `this.transactions.$i.submitter` and throws "Match needs a submitter
        // ($i.submitter)" when it is absent, so every match this port ever
        // sent was refused outright. All three of the first ports shared the
        // wrong name; the Rust port caught it against the recorded request
        // vectors, which is the only reason anyone looked.
        .put("\$i", JsonObject().put("submitter", JsonObject().put("\$stream", identity)))
        .put(
            "\$o",
            JsonObject()
                .put(
                    "a",
                    JsonObject().put("\$stream", makerA).put("order", a.order).put("sig", a.sig),
                )
                .put(
                    "b",
                    JsonObject().put("\$stream", makerB).put("order", b.order).put("sig", b.sig),
                ),
        )
    Transactions.stampExpiry(tx)

    val response = submit(tx, identity)
    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the ledger accepted the match but returned no transaction id to track it by.",
    )
}

/** Cancel a resting order. The maker signs its own cancel. */
fun VarnirClient.cancelOrder(orderHash: String): String {
    val swapContract = requireSwapContract("cancelOrder")

    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "cancel")
        .put(
            "\$i",
            JsonObject().put(
                "maker",
                JsonObject().put("\$stream", identity).put("orderHash", orderHash),
            ),
        )
    Transactions.stampExpiry(tx)

    val response = submit(tx, identity)
    val umid = Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the ledger accepted the cancel but returned no transaction id to track it by.",
    )

    // Best-effort fan-out. The cancel above already committed the terminal
    // marker ON-LEDGER, so the order can never be filled from this point on -
    // this only tells each gateway to drop it from its in-memory book NOW
    // rather than waiting for its own periodic sweep.
    try {
        pruneOrder(orderHash)
    } catch (_: VarnirException) {
        // The sweep remains the backstop, and the cancel already succeeded.
    }

    return umid
}

/**
 * Ask every gateway to drop an order from its in-memory book now.
 *
 * A propagation speed-up, never the authority: the on-ledger marker is what
 * makes an order unfillable.
 */
fun VarnirClient.pruneOrder(orderHash: String) {
    transport.gatewayPost(config.gateways, "/order/prune", jsonBody("orderHash" to orderHash))
}

/**
 * Publish a signed order to every gateway's book.
 *
 * Each gateway keeps its own book, so this fans out rather than failing over -
 * an order posted to one gateway is invisible to takers reading another. One
 * gateway succeeding is enough to be tradeable.
 */
fun VarnirClient.postOrder(signed: SignedOrder) {
    val body = """{"order":${signed.canonical()},"sig":"${signed.sig}","orderHash":"${signed.orderHash}"}"""

    val failures = mutableListOf<String>()
    var planRefusal: VarnirException? = null
    var gated: VarnirException? = null
    var unanswered = false
    var posted = 0

    for (gateway in config.gateways) {
        try {
            val answer = transport.gatewayPost(listOf(gateway), "/order", body)
            val status = if (answer.isJsonObject) Json.str(answer, "status") else null
            if (status == "fail") {
                // The gateway's open-orders plan cap (minigate order-plan-gate.ts).
                val refusal = PlanLimits.parsePlanLimit(answer)
                if (refusal != null) throw VarnirException(VarnirErrorCode.PLAN_LIMIT, refusal.error, planLimit = refusal)
                // The gateway's approval gate (treasury trading 5.13): this order
                // needs a second key's approval before it can rest. See placeOrder.
                if (Json.str(answer, "code") == "APPROVAL_REQUIRED") {
                    throw VarnirException(VarnirErrorCode.TREASURY_GATED, Json.str(answer, "error") ?: "Order needs approval")
                }
                throw VarnirException(VarnirErrorCode.CONTRACT_REJECTED, Json.str(answer, "error") ?: "order rejected")
            }
            if (status != "ok") {
                // A 5xx with a JSON body, say: the gateway behind it may have booked the order.
                throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, "the gateway gave no readable answer")
            }
            posted++
        } catch (exception: VarnirException) {
            failures.add("$gateway: ${exception.message}")
            if (exception.code == VarnirErrorCode.NODE_UNREACHABLE) unanswered = true
            if (exception.code == VarnirErrorCode.PLAN_LIMIT && planRefusal == null) planRefusal = exception
            if (exception.code == VarnirErrorCode.TREASURY_GATED && gated == null) gated = exception
        }
    }

    if (posted == 0) {
        // A gateway that did not answer may have booked the order, so a
        // refusal from another is the answer only when every one refused.
        val refusal = planRefusal ?: gated
        if (!unanswered && refusal != null) throw refusal
        val message =
            if (unanswered) "the order may be resting: not every gateway answered. Check your open orders before placing it again. "
            else "no gateway accepted the order: "
        throw VarnirException(VarnirErrorCode.NODE_UNREACHABLE, message + failures.joinToString("; "), cause = refusal)
            // One of them may have booked it; placing it again signs a second order.
            .repeatSafe(failures.isEmpty())
    }
}

/** Every resting order the gateways are carrying. */
fun VarnirClient.getOrderBook(): List<OrderBookEntry> {
    // /book/orders first: on 2026-10-20 the one-segment /orders answered the
    // ledger's LEVEL_NOT_FOUND without reaching the gateway's handler. An older
    // gateway has no /book/orders, so fall back to /orders when it is not a list.
    val first = try {
        transport.gatewayGet(config.gateways, "/book/orders")
    } catch (_: VarnirException) {
        null
    }
    val book = if (first != null && first.isJsonArray) first else transport.gatewayGet(config.gateways, "/orders")
    if (!book.isJsonArray) return emptyList()

    return book.asJsonArray.mapNotNull { row ->
        if (!row.isJsonObject) return@mapNotNull null
        val orderElement = row.asJsonObject.get("order") ?: return@mapNotNull null
        val orderHash = Json.str(row, "orderHash") ?: return@mapNotNull null
        val order = toLedgerJson(orderElement) ?: return@mapNotNull null

        OrderBookEntry(order, Json.str(row, "sig"), orderHash, Json.int(row, "receivedAt").toLong())
    }
}

/**
 * Rebuild a [JsonObject] from a read document, preserving key order.
 *
 * Gson's object model preserves document order, and upstream's [JsonObject]
 * preserves insertion order, so the round trip reproduces the maker's signed
 * bytes. That is what lets a taker verify and fill an order it read from a
 * gateway.
 */
private fun toLedgerJson(element: JsonElement): JsonObject? {
    if (!element.isJsonObject) return null
    val target = JsonObject()

    for ((key, value) in element.asJsonObject.entrySet()) {
        when {
            value.isJsonNull -> target.putNull(key)
            value.isJsonObject -> toLedgerJson(value)?.let { target.put(key, it) } ?: return null
            value.isJsonPrimitive -> {
                val primitive = value.asJsonPrimitive
                when {
                    primitive.isBoolean -> target.put(key, primitive.asBoolean)
                    primitive.isNumber -> target.put(key, primitive.asLong)
                    else -> target.put(key, primitive.asString)
                }
            }
            // An array in an order is not a shape this contract produces;
            // refusing beats silently dropping a field the signature covers.
            else -> return null
        }
    }
    return target
}

/**
 * Fill immediately against the best-priced resting orders that cross this
 * taker, rather than resting a new order and waiting.
 *
 * **Crossing:** a market order sets NO floor on what it wants back, so every
 * resting order on the matching asset pair crosses it. Only the RATE differs,
 * which is what the ranking is for.
 *
 * **Ranking:** by the maker's own signed rate - most want-asset per unit spent
 * - comparing cross-multiplied so there is no division and no rounding. Ties
 * break by earliest seen: price-time priority.
 *
 * **Slippage:** [maxSlippageBps] sets the floor carried into the fill as
 * `minReceive`, so the contract enforces it rather than this client trusting
 * the book it read.
 */
@JvmOverloads
fun VarnirClient.marketOrder(
    give: OrderLeg,
    wantNetwork: String,
    wantToken: String? = null,
    maxSlippageBps: Int = DEFAULT_MARKET_SLIPPAGE_BPS,
): MarketOrderResult {
    requireSwapContract("marketOrder")

    require(maxSlippageBps in 0 until BPS_DENOMINATOR) {
        "maxSlippageBps must be an integer in [0, 10000) (basis points, 10000 = 100%)."
    }

    val giveLeg = resolveAssetLeg(give, "market order give")
    val giveNetwork = giveLeg.getString("network")
    val giveToken = giveLeg.getString("token")
    val budget = BigInteger(giveLeg.getString("amount"))

    // Accepts either the alias or the ledger code, matching give.chain.
    val wantCode = Networks.toLedgerCode(wantNetwork)
    val wantKey = wantToken?.let { normaliseTokenAddress(it) } ?: NATIVE_TOKEN_KEY

    val now = System.currentTimeMillis()
    val candidates = getOrderBook().filter { entry ->
        val order = entry.order
        val want = order.getObject("want")
        val orderGive = order.getObject("give")

        order.getString("maker") != identity &&
            expireOf(order) > now &&
            want.getString("network") == giveNetwork &&
            want.getString("token") == giveToken &&
            orderGive.getString("network") == wantCode &&
            orderGive.getString("token") == wantKey
    }.sortedWith(
        // Best price first: A.give * B.want > B.give * A.want ranks A above B.
        // Cross-multiplied, so no division and no rounding. Ties break by
        // earliest receivedAt - price-time priority.
        Comparator { a, b ->
            val cross = amountOf(a.order, "give") * amountOf(b.order, "want") -
                amountOf(b.order, "give") * amountOf(a.order, "want")
            when {
                cross > BigInteger.ZERO -> -1
                cross < BigInteger.ZERO -> 1
                else -> a.receivedAt.compareTo(b.receivedAt)
            }
        }
    )

    if (candidates.isEmpty()) {
        throw VarnirException(
            VarnirErrorCode.NOT_FOUND,
            "no crossing liquidity available: no resting order gives $wantCode/$wantKey " +
                "for $giveNetwork/$giveToken.",
        )
    }

    var sawUnsigned = false
    var sawRaced = false

    for (candidate in candidates) {
        val sig = candidate.sig
        if (sig == null) {
            sawUnsigned = true
            continue
        }

        val orderGive = amountOf(candidate.order, "give")
        val orderWant = amountOf(candidate.order, "want")

        // Round the fill DOWN to a multiple of the order's smallest dust-free
        // step, so a partial fill never leaves a fractional smallest unit.
        val step = orderWant / orderGive.gcd(orderWant)
        val capped = if (budget < orderWant) budget else orderWant
        val fillWant = (capped / step) * step
        if (fillWant <= BigInteger.ZERO) continue

        val fillGive = orderGive * fillWant / orderWant
        val minReceive = fillGive * BigInteger.valueOf((BPS_DENOMINATOR - maxSlippageBps).toLong()) /
            BigInteger.valueOf(BPS_DENOMINATOR.toLong())

        try {
            val umid = fillOrder(
                SignedOrder(candidate.order, sig, candidate.orderHash),
                fillWant.toString(),
                minReceive.toString(),
            )
            return MarketOrderResult(
                fills = listOf(umid to candidate.orderHash),
                spentGive = fillWant.toString(),
                receivedWant = fillGive.toString(),
                unfilledGive = (budget - fillWant).toString(),
            )
        } catch (exception: VarnirException) {
            // This order was consumed between the book read and the fill - the
            // gateway's book can lag the on-ledger marker, and the live matcher
            // may settle a resting maker first. Try the next best crossing
            // maker rather than failing the whole market order. Any OTHER error
            // is real and propagates, and so does this one after a lost reply:
            // it can be OUR fill that settled the order, and the next order
            // would be a second payment.
            val lostReply = exception is LedgerRejectionException && exception.afterTransportFailure
            if (exception.code != VarnirErrorCode.ALREADY_SETTLED || lostReply) throw exception
            sawRaced = true
        }
    }

    if (sawRaced) {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED,
            "crossing liquidity for $wantCode/$wantKey existed, but every fillable order " +
                "was consumed before this market order could take it - the book raced us. " +
                "Retry against the refreshed book.",
        )
    }
    if (sawUnsigned) {
        throw VarnirException(
            VarnirErrorCode.NOT_FOUND,
            "crossing liquidity exists for $wantCode/$wantKey, but the gateway's book " +
                "carried no maker signature for any of it, so it cannot be filled directly.",
        )
    }
    throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "crossing orders exist for $wantCode/$wantKey, but none can accept a fill of " +
            "${give.amount} without leaving fractional-unit dust.",
    )
}

private fun amountOf(order: JsonObject, leg: String): BigInteger =
    BigInteger(order.getObject(leg).getString("amount"))

/**
 * An order's expiry.
 *
 * Upstream's model carries every number as a Double, matching JavaScript's one
 * numeric type - which is what makes the canonical bytes reproducible. A
 * millisecond instant is far below 2^53, so the round trip through Double is
 * exact; this is not a place where precision is quietly lost.
 */
private fun expireOf(order: JsonObject): Long =
    (order.get("expire") as? JsonNumber)?.value?.toLong() ?: 0L
