package site.varnir.sdk

import com.google.gson.JsonElement
import java.math.BigInteger
import java.util.logging.Logger

/**
 * The advisory reserved/available guard: what THIS identity has committed to
 * its own open resting orders, and the check that stops a send, a transfer, a
 * swap or a new order from stranding them. Ported from `reservedByPartition`
 * and `assertWithinAvailable` in the reference client.
 *
 * Fund safety is enforced by `Varnir.Swap` regardless (it re-checks the balance
 * at fill); this only stops a caller stranding its own resting orders.
 */
// NOT PINNED: the request counts (requests.json) and the getBalances figures
// (results.json) are pinned; the guard's DECISIONS are not (when it refuses,
// strictReservedGuard, approved holds not counted twice). See ReservedGuardTest.
private val guardLog: Logger = Logger.getLogger("site.varnir.sdk.ReservedGuard")

internal fun partitionKey(network: String, token: String): String = "$network:$token"

/** A raw decimal-string amount, or null when it is not a plain integer string - so a malformed order-book row degrades instead of throwing. */
internal fun safeBigInt(value: String?): BigInteger? =
    if (value != null && value.isNotEmpty() && value.all { it in '0'..'9' }) BigInteger(value) else null

/** The order hashes an identity holds funds for - its approved orders, which `reserved` must not count again. */
internal fun heldOrderHashes(state: JsonElement?): Set<String> =
    Json.obj(state, "orderHold").keySet().toSet()

/**
 * What an identity's approved orders hold, per partition key
 * (`<network>:<token>`), raw units. Empty for a recovered identity
 * (`recoveredTo` set): recovery copies its state, holds included, to the new
 * identity, which is where they count.
 */
internal fun heldByPartition(state: JsonElement?): Map<String, BigInteger> {
    val held = LinkedHashMap<String, BigInteger>()
    if (state == null || !state.isJsonObject) return held
    if (Json.str(state, "recoveredTo") != null) return held
    for ((_, hold) in Json.obj(state, "orderHold").entrySet()) {
        if (!hold.isJsonObject) continue
        val network = hold.asJsonObject.get("network")
        if (network == null || !network.isJsonPrimitive || !network.asJsonPrimitive.isString) continue
        val tokenRaw = hold.asJsonObject.get("token")
        val token = if (tokenRaw != null && tokenRaw.isJsonPrimitive && tokenRaw.asJsonPrimitive.isString && tokenRaw.asString.isNotEmpty()) {
            tokenRaw.asString
        } else {
            NATIVE_TOKEN_KEY
        }
        val amount = safeBigInt(Json.text(hold.asJsonObject.get("amount"))) ?: continue
        val key = partitionKey(network.asString, token)
        held[key] = (held[key] ?: BigInteger.ZERO).add(amount)
    }
    return held
}

/**
 * Sums THIS identity's OWN open resting orders' `give` amounts, per asset
 * partition, exactly. Reads the public order book via [getOrderBook], so it can
 * throw (gateway down) - every caller here treats that as best-effort.
 *
 * [held] names this identity's APPROVED orders (its `orderHold` keys): their
 * give already left the balance at approval, so counting them here as well
 * would subtract the same funds twice.
 */
internal fun VarnirClient.reservedByPartition(held: Set<String> = emptySet()): Map<String, BigInteger> {
    val map = LinkedHashMap<String, BigInteger>()
    for (entry in getOrderBook()) {
        val order = entry.order
        val maker = try { order.getString("maker") } catch (_: Exception) { null }
        if (maker != identity) continue
        if (entry.orderHash.isNotEmpty() && entry.orderHash in held) continue
        val give = try { order.getObject("give") } catch (_: Exception) { null } ?: continue
        val network = try { give.getString("network") } catch (_: Exception) { null } ?: continue
        val token = try { give.getString("token") } catch (_: Exception) { null } ?: NATIVE_TOKEN_KEY
        val amount = safeBigInt(try { give.getString("amount") } catch (_: Exception) { null }) ?: continue
        val key = partitionKey(network, token)
        map[key] = (map[key] ?: BigInteger.ZERO).add(amount)
    }
    return map
}

internal fun warnAdvisoryReserved(action: String, error: Throwable) {
    guardLog.warning(
        "[varnir] $action: could not read open orders for the advisory reserved/available guard; " +
            "proceeding without it (fund safety is enforced by the contract). ${error.message}",
    )
}

/**
 * ADVISORY, BEST-EFFORT phantom-order guard for a debit of [amountRaw] (raw
 * smallest units) from [network]/[tokenKey]. Throws
 * [VarnirErrorCode.INSUFFICIENT_BALANCE] only when it can POSITIVELY prove the
 * debit would strand one of THIS identity's own open resting orders - the
 * amount exceeds `available` (= total balance - reserved).
 *
 * Any failure reading the open orders leaves the operation to PROCEED
 * (logged), never hard-blocking a send when the gateway is flaky - unless
 * [VarnirClient.strictReservedGuard] was set, in which case a fetch failure
 * throws. It reads the identity's total balance only when there actually IS
 * something reserved on this partition.
 */
internal fun VarnirClient.assertWithinAvailable(network: String, tokenKey: String, amountRaw: String, action: String) {
    val key = partitionKey(network, tokenKey)
    var reserved: BigInteger = try {
        reservedByPartition()[key] ?: BigInteger.ZERO
    } catch (error: Exception) {
        if (strictReservedGuard) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "$action: could not read open orders to check available balance, and strictReservedGuard is set. ${error.message}",
            )
        }
        warnAdvisoryReserved(action, error)
        return
    }
    if (reserved.signum() <= 0) return // nothing committed - nothing to strand

    // There IS a reservation; now the total is needed to compute available.
    // The same read names the approved orders, whose give is already out of
    // the balance (in a hold) and so reserves nothing more.
    val total: BigInteger
    try {
        val stream = getIdentityStream()
        total = safeBigInt(Json.str(Json.obj(Json.obj(Json.obj(stream, "layer2"), network), tokenKey), "balance") ?: "0")
            ?: BigInteger.ZERO
        val held = heldOrderHashes(stream)
        if (held.isNotEmpty()) {
            reserved = reservedByPartition(held)[key] ?: BigInteger.ZERO
            if (reserved.signum() <= 0) return
        }
    } catch (error: Exception) {
        warnAdvisoryReserved(action, error)
        return // can't compute available -> advisory guard steps aside
    }
    val available = if (total > reserved) total - reserved else BigInteger.ZERO
    val amount = safeBigInt(amountRaw)
    if (amount != null && amount > available) {
        throw VarnirException(
            VarnirErrorCode.INSUFFICIENT_BALANCE,
            "$action: amount $amountRaw exceeds the available balance of $available on $network/$tokenKey. " +
                "Your total is $total, but $reserved is committed to your own open resting orders, " +
                "which would be left unfillable. Cancel an order or reduce the amount. " +
                "(Advisory: the Varnir.Swap contract still guarantees fund safety regardless.)",
        )
    }
}
