package site.varnir.sdk

import com.google.gson.JsonElement

/** The fields of a markets-access request a user signs. */
data class MarketsAccessFields(
    val operator: String,
    val tenant: String,
    val identity: String,
    val nonce: String,
    val at: Long,
)

/** Pure tenant helpers: the markets-access text and the membership record's master. */
object TenantHelpers {
    const val MARKETS_ACCESS_JOIN_PREFIX: String = "Markets access: join\n"
    const val MARKETS_ACCESS_LEAVE_PREFIX: String = "Markets access: leave\n"

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /**
     * The text a user signs (as a Varnir signed message, see [SignedMessages])
     * to join an operator's prediction markets, or to leave them
     * ([action] `"join"` or `"leave"`). It says in plain words what signing
     * does, naming the operator as the page showed it, and starts with a fixed
     * tag line so a wallet can recognise such a request. The tenant id binds it
     * to one operator; the nonce and time make it a one-time request. A join
     * can never be replayed as a leave: the texts differ.
     */
    @JvmStatic
    @JvmOverloads
    fun marketsAccessMessage(r: MarketsAccessFields, action: String = "join"): String {
        val words = if (action == "leave") {
            "${MARKETS_ACCESS_LEAVE_PREFIX}Leave ${r.operator} markets: stop showing my activity on its scanner."
        } else {
            "${MARKETS_ACCESS_JOIN_PREFIX}Join ${r.operator} markets and show my activity on its scanner."
        }
        return "$words\ntenant: ${r.tenant}\nidentity: ${r.identity}\nnonce: ${r.nonce}\ntime: ${r.at}"
    }

    /**
     * The tenant master id a membership record names (`tm.m`), or null for an
     * older record without one, a malformed value, or no record. Pass the `tm`
     * field of an identity stream ([VarnirClient.getIdentityStream]), not the
     * whole stream.
     */
    @JvmStatic
    fun membershipMasterOf(tm: JsonElement?): String? {
        if (tm == null || !tm.isJsonObject) return null
        val m = tm.asJsonObject.get("m")
        if (m == null || !m.isJsonPrimitive || !m.asJsonPrimitive.isString) return null
        return m.asString.takeIf { HEX64.matches(it) }
    }
}

/** See [TenantHelpers.marketsAccessMessage]. */
@JvmOverloads
fun marketsAccessMessage(r: MarketsAccessFields, action: String = "join"): String =
    TenantHelpers.marketsAccessMessage(r, action)

/** See [TenantHelpers.membershipMasterOf]. */
fun membershipMasterOf(tm: JsonElement?): String? = TenantHelpers.membershipMasterOf(tm)

/** See [PlanLimits.advancedOfferedOn]. */
fun advancedOfferedOn(networkCode: String, environment: String): Boolean =
    PlanLimits.advancedOfferedOn(networkCode, environment)
