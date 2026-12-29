package site.varnir.sdk

import io.activeledger.sdk.json.JsonObject

/**
 * What [leaveTenant] reports: the leaving transaction's umid, or `null` with
 * [alreadyLeft] true when this identity held no membership record at all.
 */
data class LeaveTenantResult(val umid: String?, val alreadyLeft: Boolean)

// NOT PINNED: the tenantId validation (64 lowercase hex, not this identity) is checked
// by RecoveryTenantBehaviourTest; results.json pins one bad id and the missing contract.
private val TENANT_ID = Regex("^[0-9a-f]{64}$")
private val NOTHING_TO_LEAVE = Regex("holds no membership record: there is nothing to leave")

/**
 * Leaves a tenant: ends this identity's membership (Varnir.Tenants `leave`).
 *
 * [tenantId] (the 64-character lowercase hex id of the tenant master stream) is
 * sent only when named, as a read-only `$r.tenant`; omit it and the contract
 * reads the tenant from the identity's own membership record. Needs the
 * Varnir.Tenants contract id, which the testnet config does not carry: put it
 * in the network config's `contracts["tenants"]`.
 *
 * A ledger rejection saying this identity holds no membership record is not an
 * error: it returns `umid = null, alreadyLeft = true`. A committed answer with
 * no umid is [VarnirErrorCode.OUTCOME_UNKNOWN].
 */
@JvmOverloads
fun VarnirClient.leaveTenant(tenantId: String? = null): LeaveTenantResult {
    if (tenantId != null && !TENANT_ID.matches(tenantId)) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "leaveTenant: tenantId must be the 64-character lowercase hex id of the tenant master stream.",
        )
    }
    if (tenantId == identity) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "leaveTenant: tenantId names this identity, not a tenant master.")
    }
    val contract = config.contracts["tenants"] ?: throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "leaveTenant needs the Varnir.Tenants contract id, which this network's config does not carry. " +
            "Pass it in the network config's contracts when constructing the client.",
    )
    val tx = JsonObject()
        .put("\$contract", contractRef(contract))
        .put("\$namespace", config.namespace)
        .put("\$entry", "leave")
        // The only input: the contract refuses any other $i or $o, so leaving
        // locks this identity's stream and nothing shared.
        .put("\$i", JsonObject().put("owner", JsonObject().put("\$stream", identity)))
        // Read-only (never locked); only when the caller names the tenant.
        .put("\$r", if (tenantId != null) JsonObject().put("tenant", tenantId) else JsonObject())
    Transactions.stampExpiry(tx)

    val response = try {
        submit(tx, identity)
    } catch (rejection: LedgerRejectionException) {
        // Varnir.Tenants runLeave's exact words for "no record at all".
        if (NOTHING_TO_LEAVE.containsMatchIn(rejection.message ?: "")) return LeaveTenantResult(null, true)
        throw rejection
    } catch (exception: VarnirException) {
        // Leaving again after a leave that did land answers alreadyLeft.
        throw exception.repeatSafe(true)
    }
    val umid = Json.str(response, "\$umid") ?: throw VarnirException(
        VarnirErrorCode.OUTCOME_UNKNOWN,
        "The ledger accepted the leave but returned no transaction id to track it by.",
    )
    return LeaveTenantResult(umid, false)
}
