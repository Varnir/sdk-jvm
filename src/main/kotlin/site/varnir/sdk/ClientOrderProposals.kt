package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject
import java.math.BigInteger

// Approved exchange orders (treasury trading design,
// the treasury trading design, sections 5 and
// 5.14). An order that needs a second key's approval is raised with
// Varnir.Swap `proposeOrder`, approved with `approveOrder` (which moves the
// order's whole give out of the balance into `orderHold[orderHash]` on the
// identity's own stream), and then settles from that hold.
// Ported from `order-proposals.ts` and the order-proposal methods of the
// reference client.
//
// NOT PINNED (covered by OrderProposalBehaviourTest): requests.json records each
// method only up to its first refused request, so the approval and void refusals
// (own proposal, expired, settled, role checks), placeOrder's routing (posted,
// proposed, or raised once on APPROVAL_REQUIRED), the proposal-id fallback to the
// first created stream and OUTCOME_UNKNOWN are transcribed from varnir-client.ts.

/** An order proposal, read off its own `swap.order-proposal` stream - the authority on its terms. */
data class OrderProposal(
    /** The proposal's stream id - what [approveOrder] and [voidOrderProposal] take. */
    val id: String,
    /** The identity the order is for. */
    val identity: String,
    /** The order the proposal carries: the same signed shape [createOrder] makes. */
    val order: GsonObject,
    /** The order signature, by the proposing key. */
    val sig: String,
    val orderHash: String,
    /** The hash of the key that raised it. The approver must be a different key. */
    val proposedBy: String?,
    /** When it was raised (the ledger's consensus time), as stored. */
    val at: String?,
    /** When it stops being approvable, as an absolute ISO instant. */
    val expiresAt: String?,
    /**
     * Whether it can no longer be approved: past [expiresAt] (a missing one
     * reads as expired, as Varnir.Swap reads it) or past the order's own expiry.
     */
    val isExpired: Boolean,
    /** The approving transaction's umid, else null. */
    val approved: String?,
    val approvedAt: String?,
    /** The hash of the key that approved it, else null. */
    val approvedBy: String?,
    /** The voiding transaction's umid, else null. */
    val voided: String?,
    val voidedAt: String?,
    val voidedBy: String?,
)

/** An order proposal waiting for an approving key, as summarised on the identity's own stream. */
data class PendingOrderApproval(
    /** The proposal's stream id. */
    val id: String,
    val orderHash: String,
    val give: GsonObject?,
    val want: GsonObject?,
    /** The order's own expiry, ms since epoch. */
    val expire: Long?,
    val proposedBy: String?,
    val at: String?,
    val expiresAt: String?,
    val isExpired: Boolean,
)

/** Whether [placeOrder] posted the order to the book or raised it for approval. */
enum class PlacedOrderStatus(val wire: String) { POSTED("posted"), AWAITING_APPROVAL("awaiting_approval") }

/**
 * What [placeOrder] and [proposeOrder] return: the signed order, and either
 * that it was posted, or the proposal that now waits for an approving key.
 */
data class PlacedOrder(
    val status: PlacedOrderStatus,
    val signed: SignedOrder,
    /** The proposal's stream id, when [status] is [PlacedOrderStatus.AWAITING_APPROVAL]. */
    val proposal: String? = null,
    /** The proposing transaction's umid, when awaiting approval. */
    val umid: String? = null,
    /** When the proposal stops being approvable, when awaiting approval and the ledger said. */
    val expiresAt: String? = null,
)

/** What [approveOrder] reports. */
data class ApprovedOrder(val proposal: String, val orderHash: String, val umid: String)

/** What [voidOrderProposal] reports. */
data class VoidedOrderProposal(val proposal: String, val umid: String)

private fun stringOrNull(doc: GsonObject, name: String): String? {
    val value = doc.get(name) ?: return null
    return if (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotEmpty()) value.asString else null
}

/** Fail-closed, as the contract reads it: a missing or unreadable instant is already past. */
internal fun isInstantPast(at: String?, now: Long): Boolean {
    if (at.isNullOrEmpty()) return true
    val ms = WithdrawalHolds.parseIso(at) ?: return true
    return now >= ms
}

/** `Number(value)` for a JSON value, or null when it is NaN. */
private fun jsNumber(value: JsonElement?): Double? {
    if (value == null || !value.isJsonPrimitive) return null
    val p = value.asJsonPrimitive
    return when {
        p.isNumber -> p.asDouble
        p.isString -> p.asString.trim().toDoubleOrNull()
        p.isBoolean -> if (p.asBoolean) 1.0 else 0.0
        else -> null
    }
}

/** An order proposal from its stream document, or null when the document is not one (`kind: "swap-order"`). */
internal fun orderProposalFromDoc(id: String, doc: GsonObject?, now: Long = System.currentTimeMillis()): OrderProposal? {
    if (doc == null || stringOrNull(doc, "kind") != "swap-order") return null
    val order = doc.get("order")
    if (order == null || !order.isJsonObject) return null
    val expiresAt = stringOrNull(doc, "expiresAt")
    val orderExpire = jsNumber(order.asJsonObject.get("expire"))
    return OrderProposal(
        id = id,
        identity = stringOrNull(doc, "identity") ?: "",
        order = order.asJsonObject,
        sig = stringOrNull(doc, "sig") ?: "",
        orderHash = stringOrNull(doc, "orderHash") ?: "",
        proposedBy = stringOrNull(doc, "proposedBy"),
        at = stringOrNull(doc, "at"),
        expiresAt = expiresAt,
        isExpired = isInstantPast(expiresAt, now) || !(orderExpire != null && orderExpire > now),
        approved = stringOrNull(doc, "approved"),
        approvedAt = stringOrNull(doc, "approvedAt"),
        approvedBy = stringOrNull(doc, "approvedBy"),
        voided = stringOrNull(doc, "voided"),
        voidedAt = stringOrNull(doc, "voidedAt"),
        voidedBy = stringOrNull(doc, "voidedBy"),
    )
}

/** `BigInt(text)` the way JavaScript parses it (surrounding whitespace allowed, empty is zero); null when it throws. */
private fun jsBigInt(text: String): BigInteger? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return BigInteger.ZERO
    return trimmed.toBigIntegerOrNull()
}

private fun truthy(value: JsonElement?): Boolean {
    if (value == null || value.isJsonNull) return false
    if (value.isJsonPrimitive) {
        val p = value.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isNumber -> p.asDouble != 0.0 && !p.asDouble.isNaN()
            else -> p.asString.isNotEmpty()
        }
    }
    return true
}

/**
 * Whether an order giving [giveAmount] of [giveNetwork]/[giveToken] needs a
 * second key's approval before it can trade - Varnir.Swap's rule (spec 5.9), as
 * far as the client can judge it from the identity's [state] and the signing
 * key ([stake] and spend [policy]):
 *
 * - a treasury identity (`hasTreasury`) and a non-owner key (stake below 100),
 *   with the WHOLE give over `requiresTreasury` (a string, or keyed
 *   `<network>.<token>`; "-1" never, "0" or missing always); or
 * - the key's own `coSignOver`, per asset first and then the top-level value,
 *   armed at 0 and above, exceeded by the give.
 *
 * The contract stays the authority; this decides whether to propose.
 */
fun orderNeedsApproval(
    state: JsonElement?,
    stake: Int,
    policy: GsonObject?,
    giveNetwork: String,
    giveToken: String,
    giveAmount: String,
): Boolean {
    val amount = BigInteger(giveAmount.trim())
    val stateObject = if (state != null && state.isJsonObject) state.asJsonObject else null
    if (truthy(stateObject?.get("hasTreasury")) && stake < 100) {
        val req = stateObject?.get("requiresTreasury")
        val min: String = when {
            req != null && req.isJsonPrimitive && req.asJsonPrimitive.isString -> req.asString
            req != null && req.isJsonObject ->
                req.asJsonObject.get("$giveNetwork.$giveToken")?.takeIf { !it.isJsonNull }?.let { Json.text(it) } ?: "0"
            else -> "0"
        }
        if (min != "-1") {
            val threshold = jsBigInt(min)
            if (threshold == null || threshold.signum() == 0 || threshold < amount) return true
        }
    }
    if (policy != null) {
        var rule: GsonObject? = null
        val rules = policy.get("rules")
        if (rules != null && rules.isJsonObject) {
            for ((ruleKey, value) in rules.asJsonObject.entrySet()) {
                val sep = ruleKey.indexOf(':')
                if (sep < 0) continue
                if (ruleKey.substring(0, sep).lowercase() == giveNetwork.lowercase() &&
                    ruleKey.substring(sep + 1).lowercase() == giveToken.lowercase()
                ) {
                    rule = if (value.isJsonObject) value.asJsonObject else null
                    break
                }
            }
        }
        val ruleCoSign = rule?.get("coSignOver")?.takeIf { !it.isJsonNull }
        val coSignOver = ruleCoSign ?: policy.get("coSignOver")?.takeIf { !it.isJsonNull }
        if (coSignOver != null) {
            val threshold = jsBigInt(Json.text(coSignOver))
            // An unreadable threshold is the contract's to judge.
            if (threshold != null && threshold.signum() >= 0 && amount > threshold) return true
        }
    }
    return false
}

private fun VarnirClient.orderNeedsApprovalFor(give: OrderLeg): Boolean {
    val leg = resolveAssetLeg(give, "order give")
    requireKey("placeOrder")
    val ownPublicKey = ownKeyPair()!!.publicKey
    val keys = listLedgerKeys()
    val stream = getIdentityStream()
    val own = keys.firstOrNull { Keys.samePublicKey(it.publicKey, ownPublicKey) } ?: return false
    return orderNeedsApproval(
        stream, own.stake, own.policy,
        leg.getString("network"), leg.getString("token"), leg.getString("amount"),
    )
}

/**
 * Sign an order and place it: posted to every gateway's book when it can trade
 * on this key's own signature, or raised for approval ([proposeOrder]) when it
 * needs a second key's - in the same way [send] returns a proposal for a held
 * transfer. Check [PlacedOrder.status]. Whether approval is needed is read from
 * this identity's state and this key's policy; the contract stays the
 * authority.
 *
 * When this client judged that no approval was needed but the gateways refuse
 * the order with APPROVAL_REQUIRED (state changed between the read and the
 * post, say), it raises THAT signed order for approval once and returns
 * [PlacedOrderStatus.AWAITING_APPROVAL]. It does not retry again after that.
 * The same when one gateway asked for approval and another did not answer: the
 * proposal names the same order, so it settles once whatever that one booked.
 */
@JvmOverloads
fun VarnirClient.placeOrder(give: OrderLeg, want: OrderLeg, expireMs: Long, salt: String? = null): PlacedOrder {
    if (orderNeedsApprovalFor(give)) return proposeOrder(give, want, expireMs, salt)
    val signed = createOrder(give, want, expireMs, salt)
    try {
        postOrder(signed)
    } catch (error: VarnirException) {
        if (error.code == VarnirErrorCode.TREASURY_GATED) return submitOrderProposal(signed)
        if ((error.cause as? VarnirException)?.code != VarnirErrorCode.TREASURY_GATED) throw error
        try {
            return submitOrderProposal(signed)
        } catch (proposal: VarnirException) {
            // A refused proposal does not settle whether the order is on a book.
            throw if (proposal.code == VarnirErrorCode.OUTCOME_UNKNOWN) proposal else error
        }
    }
    return PlacedOrder(PlacedOrderStatus.POSTED, signed)
}

/**
 * Raise an order for approval (Varnir.Swap `proposeOrder`): sign it as
 * [createOrder] does and record it on the ledger as a proposal. Moves and holds
 * nothing. The order's `expireMs` must be at most 7 days away; the proposal
 * itself can be approved for 24 hours.
 */
@JvmOverloads
fun VarnirClient.proposeOrder(give: OrderLeg, want: OrderLeg, expireMs: Long, salt: String? = null): PlacedOrder {
    requireSwapContract("proposeOrder")
    return submitOrderProposal(createOrder(give, want, expireMs, salt))
}

/** Submits Varnir.Swap `proposeOrder` for an order this client has already signed. */
private fun VarnirClient.submitOrderProposal(signed: SignedOrder): PlacedOrder {
    val swapContract = requireSwapContract("proposeOrder")
    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "proposeOrder")
        // The proposing key signs both the order and this transaction; the
        // contract requires the two to be the same key.
        .put(
            "\$i",
            JsonObject().put(
                "maker",
                JsonObject().put("\$stream", identity).put("order", signed.order).put("sig", signed.sig),
            ),
        )
    Transactions.stampExpiry(tx)
    val response = submit(tx, identity)
    val umid = Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "The ledger accepted the order proposal but returned no transaction id to track it by.",
    )
    var reply: GsonObject? = null
    val responses = response.get("\$responses")
    if (responses != null && responses.isJsonArray) {
        reply = responses.asJsonArray
            .firstOrNull { it.isJsonObject && it.asJsonObject.get("proposal")?.let { p -> p.isJsonPrimitive && p.asJsonPrimitive.isString } == true }
            ?.asJsonObject
    }
    val proposal = reply?.get("proposal")?.asString
        ?: Json.array(Json.obj(response, "\$streams"), "new").firstOrNull()?.let { Json.str(it, "id") }
        ?: throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "Order proposal $umid COMMITTED, but the ledger named no proposal stream. Do NOT resend: " +
                "check listPendingOrderApprovals() once the gateways catch up.",
            committedUmid = umid,
        )
    return PlacedOrder(
        PlacedOrderStatus.AWAITING_APPROVAL, signed, proposal, umid,
        reply?.let { stringOrNull(it, "expiresAt") },
    )
}

/** An order proposal by its stream id, or null when that stream is not one. */
fun VarnirClient.getOrderProposal(id: String): OrderProposal? = orderProposalFromDoc(id, readStreamDocOrThrow(id))

/**
 * Order proposals on this identity waiting for an approving key. Read off the
 * identity's own `pendingOrderApprovals` and checked against each proposal
 * stream, so one already approved or voided is not reported.
 */
fun VarnirClient.listPendingOrderApprovals(): List<PendingOrderApproval> {
    val stream = getIdentityStream()
    val out = mutableListOf<PendingOrderApproval>()
    for ((id, summary) in Json.obj(stream, "pendingOrderApprovals").entrySet()) {
        val proposal = try {
            getOrderProposal(id)
        } catch (_: Exception) {
            null
        }
        if (proposal == null || proposal.approved != null || proposal.voided != null) continue
        fun leg(name: String): GsonObject? =
            if (summary.isJsonObject && summary.asJsonObject.get(name)?.isJsonObject == true) summary.asJsonObject.getAsJsonObject(name) else null
        val expire = jsNumber(proposal.order.get("expire"))
        out.add(
            PendingOrderApproval(
                id = id,
                orderHash = proposal.orderHash,
                give = leg("give") ?: proposal.order.get("give")?.takeIf { it.isJsonObject }?.asJsonObject,
                want = leg("want") ?: proposal.order.get("want")?.takeIf { it.isJsonObject }?.asJsonObject,
                expire = expire?.takeIf { it.isFinite() }?.toLong(),
                proposedBy = proposal.proposedBy,
                at = proposal.at,
                expiresAt = proposal.expiresAt,
                isExpired = proposal.isExpired,
            )
        )
    }
    return out
}

private fun VarnirClient.requireProposal(proposalId: String): OrderProposal =
    getOrderProposal(proposalId)
        ?: throw VarnirException(VarnirErrorCode.NOT_FOUND, "$proposalId is not an order proposal on this network.")

private fun VarnirClient.ownWireKey(action: String): String {
    requireKey(action)
    return Keys.onWirePublicKey(ownKeyPair()!!.publicKey)
}

/**
 * Approve an order proposal (Varnir.Swap `approveOrder`). This moves the
 * order's whole give from the balance into a hold on this identity's stream and
 * lets the gateways book it. Needs a key with stake 80 or more that is not
 * read-only or off-ledger and did not raise the proposal, and the transaction
 * is signed by that one key alone. Checked here first; the contract is the
 * enforcement, and also refuses when the balance does not cover the order or
 * the proposer's period cap would be exceeded.
 */
fun VarnirClient.approveOrder(proposalId: String): ApprovedOrder {
    val swapContract = requireSwapContract("approveOrder")
    val proposal = requireProposal(proposalId)
    if (proposal.approved != null) {
        throw VarnirException(VarnirErrorCode.ALREADY_SETTLED, "Order proposal $proposalId was already approved by ${proposal.approvedBy}.")
    }
    if (proposal.voided != null) {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED,
            "Order proposal $proposalId was voided by ${proposal.voidedBy} and cannot be approved.",
        )
    }
    if (proposal.isExpired) {
        throw VarnirException(
            VarnirErrorCode.EXPIRED,
            if (isInstantPast(proposal.expiresAt, System.currentTimeMillis())) {
                "Order proposal $proposalId can no longer be approved: its approval window ended" +
                    "${proposal.expiresAt?.let { " at $it" } ?: ""}. Void it, or raise it again."
            } else {
                "Order proposal $proposalId can no longer be approved: the order itself has expired. Void it."
            },
        )
    }
    val ownWire = ownWireKey("approveOrder")
    val ownKey = listLedgerKeys().firstOrNull { Keys.samePublicKey(it.publicKey, ownWire) }
    if (!hasTreasuryAuthority(ownKey) || ownKey!!.isExpired) {
        throw VarnirException(
            VarnirErrorCode.NOT_OWNER,
            "This key cannot approve order proposal $proposalId: approving needs a live key with stake >= 80 that is not " +
                "read-only or off-ledger, and this key " +
                (if (ownKey != null) {
                    "has role '${ownKey.role().name.lowercase()}' at stake ${ownKey.stake}${if (ownKey.isExpired) " and has expired" else ""}"
                } else {
                    "is not attached to this identity at all"
                }) + ".",
        )
    }
    if (proposal.proposedBy != null && proposal.proposedBy == keyHashHex(ownWire)) {
        throw VarnirException(
            VarnirErrorCode.TREASURY_GATED,
            "Cannot verify your own proposal: $proposalId was raised by this same key. Approve it with a different key.",
        )
    }
    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "approveOrder")
        .put("\$i", JsonObject().put("maker", JsonObject().put("\$stream", identity)))
        // The terms are re-read by the contract from this stream; nothing about them is sent.
        .put("\$o", JsonObject().put("proposal", JsonObject().put("\$stream", proposalId)))
    Transactions.stampExpiry(tx)
    val response = submit(tx, identity)
    val umid = Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "The ledger accepted the approval but returned no transaction id to track it by.",
    )
    return ApprovedOrder(proposalId, proposal.orderHash, umid)
}

/**
 * Retire an unapproved order proposal (Varnir.Swap `voidOrder`). Open to the
 * key that raised it, or any key with stake 80 or more that is not read-only or
 * off-ledger; allowed after it expires. Moves nothing. An approved order is
 * cancelled with [cancelOrder] instead, which also returns what is left in its
 * hold.
 */
fun VarnirClient.voidOrderProposal(proposalId: String): VoidedOrderProposal {
    val swapContract = requireSwapContract("voidOrderProposal")
    val proposal = requireProposal(proposalId)
    if (proposal.approved != null) {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED,
            "Order proposal $proposalId was already approved. Cancel the order with cancelOrder('${proposal.orderHash}') instead.",
        )
    }
    if (proposal.voided != null) {
        throw VarnirException(VarnirErrorCode.ALREADY_SETTLED, "Order proposal $proposalId was already voided by ${proposal.voidedBy}.")
    }
    val ownWire = ownWireKey("voidOrderProposal")
    val isProposer = proposal.proposedBy != null && proposal.proposedBy == keyHashHex(ownWire)
    val ownKey = listLedgerKeys().firstOrNull { Keys.samePublicKey(it.publicKey, ownWire) }
    val readOrOffledger = ownKey != null && (ownKey.role() == KeyRole.READONLY || ownKey.role() == KeyRole.OFFLEDGER)
    if (readOrOffledger || (!isProposer && !hasTreasuryAuthority(ownKey))) {
        throw VarnirException(
            VarnirErrorCode.NOT_OWNER,
            "This key cannot void order proposal $proposalId: voiding needs the key that raised it or a key with stake >= 80, " +
                "never a read-only or off-ledger key, and this key " +
                (if (ownKey != null) "has role '${ownKey.role().name.lowercase()}' at stake ${ownKey.stake}" else "is not attached to this identity at all") + ".",
        )
    }
    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "voidOrder")
        .put("\$i", JsonObject().put("maker", JsonObject().put("\$stream", identity)))
        .put("\$o", JsonObject().put("proposal", JsonObject().put("\$stream", proposalId)))
    Transactions.stampExpiry(tx)
    val response = submit(tx, identity)
    val umid = Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "The ledger accepted the void but returned no transaction id to track it by.",
    )
    return VoidedOrderProposal(proposalId, umid)
}

/**
 * Return an approved order's hold to its owner's balance (Varnir.Swap
 * `release`), once the order can no longer settle: closed, expired, its
 * proposing key gone, or moved by social recovery. Permissionless - this client
 * only submits it, and the contract credits nobody but [owner] (this identity by
 * default). The gateways sweep these themselves; this is for not waiting on
 * them. Returns the umid.
 */
@JvmOverloads
fun VarnirClient.releaseOrderHold(orderHash: String, owner: String = identity): String {
    val swapContract = requireSwapContract("releaseOrderHold")
    val tx = JsonObject()
        .put("\$contract", contractRef(swapContract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "release")
        .put("\$i", JsonObject().put("submitter", JsonObject().put("\$stream", identity)))
        .put("\$o", JsonObject().put("owner", JsonObject().put("\$stream", owner).put("orderHash", orderHash)))
    Transactions.stampExpiry(tx)
    val response = submit(tx, identity)
    return Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "The ledger accepted the release but returned no transaction id to track it by.",
    )
}
