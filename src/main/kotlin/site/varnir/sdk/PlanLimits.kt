package site.varnir.sdk

import com.google.gson.JsonElement

/**
 * A plan-limit refusal: the body every gate answers with when an account is at
 * a cap of its plan, rebuilt locally so a client always shows the same neutral
 * sentence whatever the server sent. Ported from `@varnir/plan-limits`'
 * `PlanLimitRefusal`.
 */
data class PlanLimitRefusal(
    /** Which cap refused: `standardWallets`, `advancedWallets`, `pendingInvoices`, `openOrders` or `csvExport`. */
    val limit: String,
    val planId: String,
    /** The plan's display name ("Free", "Acme Desk Pro"); `"current"` for an unknown plan id. */
    val planName: String,
    /** How many the identity already has. */
    val count: Long,
    val cap: Long,
    /** Set for a per-network wallet cap. */
    val network: String? = null,
    /** The account is already PAST this wallet cap, not at it: new wallets, invoices and orders are paused, funds are not. */
    val over: Boolean = false,
    /** The plan could not be read, so Free's limits were applied: retry shortly. */
    val stale: Boolean = false,
    /** A neutral sentence (no prices, no upgrade wording) - safe to show anywhere. */
    val error: String,
) {
    /** Always `"plan_limit"`. */
    val code: String get() = "plan_limit"
}

/** Plan limits and Advanced-wallet availability: the pure rules of `@varnir/plan-limits` that the SDK reads. */
object PlanLimits {
    private val LIMIT_NAMES = listOf("standardWallets", "advancedWallets", "pendingInvoices", "openOrders", "csvExport")

    private val PLAN_NAMES = mapOf(
        "free" to "Free",
        "lite" to "Lite",
        "hobbyist" to "Hobbyist",
        "trader" to "Trader",
        "enterprise" to "Enterprise",
    )

    /** Whether Advanced (MPC) wallets are switched on, by environment. Off on production until the MPC replacement ships. */
    private val MPC_ENABLED = mapOf("testnet" to true, "production" to false)

    /** Which chain families have Advanced (MPC) wallets at all. Solana never has them. */
    private val ADVANCED_FAMILIES = mapOf("evm" to true, "tron" to true, "solana" to false, "bitcoin" to true)

    private fun plural(n: Long, one: String, many: String) = "$n ${if (n == 1L) one else many}"

    /**
     * The plain sentence for a refusal. Neutral on purpose: it names the limit
     * and the count, never a price, a plan to buy or a link.
     */
    @JvmStatic
    @JvmOverloads
    fun planLimitMessage(
        limit: String,
        planName: String,
        count: Long,
        cap: Long,
        network: String? = null,
        over: Boolean = false,
        stale: Boolean = false,
    ): String {
        if (stale) {
            return "This account's plan couldn't be checked just now, so the Free plan's limits were applied. Try again shortly."
        }
        val plan = "The $planName plan"
        val where = if (!network.isNullOrEmpty()) " on ${network.uppercase()}" else ""
        if (over && (limit == "standardWallets" || limit == "advancedWallets")) {
            val kind = if (limit == "standardWallets") "Standard" else "Advanced"
            return "$plan allows ${plural(cap, "$kind wallet", "$kind wallets")}$where, and this account has $count. " +
                "New wallets, invoices and orders are paused while it has more than that. Deposits and withdrawals keep working."
        }
        return when (limit) {
            "pendingInvoices" ->
                "$plan allows ${plural(cap, "pending invoice", "pending invoices")}, and this account has $count. " +
                    "An invoice stops counting once it is paid, cancelled or expired."
            "openOrders" ->
                "$plan allows ${plural(cap, "open order", "open orders")} on the book, and this account has $count. " +
                    "Cancel one, or wait for one to fill or expire."
            "standardWallets" ->
                "$plan allows ${plural(cap, "Standard wallet", "Standard wallets")}$where, and this account has $count."
            "advancedWallets" ->
                if (cap == 0L) "Advanced (MPC-TSS) wallets are not included in the $planName plan."
                else "$plan allows ${plural(cap, "Advanced wallet", "Advanced wallets")}$where, and this account has $count."
            else -> "CSV export is not included in the $planName plan."
        }
    }

    private fun wholeNumber(value: JsonElement?): Long? {
        if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
        return value.asBigDecimal.toLong()
    }

    private fun nonEmptyString(value: JsonElement?): String? =
        if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotEmpty()) value.asString else null

    /** A `plan_limit` refusal out of any parsed response body, or null. */
    @JvmStatic
    fun parsePlanLimit(body: JsonElement?): PlanLimitRefusal? {
        if (body == null || !body.isJsonObject) return null
        val b = body.asJsonObject
        if (nonEmptyString(b.get("code")) != "plan_limit") return null
        val limit = nonEmptyString(b.get("limit"))
        if (limit == null || limit !in LIMIT_NAMES) return null
        val planId = nonEmptyString(b.get("planId")) ?: return null
        val count = wholeNumber(b.get("count")) ?: return null
        val cap = wholeNumber(b.get("cap")) ?: return null
        val planName = nonEmptyString(b.get("planName"))?.take(60) ?: PLAN_NAMES[planId] ?: "current"
        val network = nonEmptyString(b.get("network"))
        val stale = b.get("stale")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
        val over = b.get("over")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
        // Rebuilt locally rather than trusting the server's words, so a client
        // always shows the same neutral sentence whatever the server sent.
        return PlanLimitRefusal(
            limit = limit,
            planId = planId,
            planName = planName,
            count = count,
            cap = cap,
            network = network,
            over = over,
            stale = stale,
            error = planLimitMessage(limit, planName, count, cap, network, over, stale),
        )
    }

    /** Whether the chain family has Advanced wallets at all (any environment). An unknown family is refused. */
    @JvmStatic
    fun advancedFamilyOffered(family: String?): Boolean = !family.isNullOrEmpty() && ADVANCED_FAMILIES[family] == true

    /**
     * Whether Advanced (MPC) wallets are offered on [networkCode] in
     * [environment] (`"testnet"` or `"production"`): the environment's switch
     * and the network's chain family. A network the registry does not know is
     * refused.
     */
    @JvmStatic
    fun advancedOfferedOn(networkCode: String, environment: String): Boolean =
        MPC_ENABLED[environment] == true && advancedFamilyOffered(Networks.networkFamily(networkCode))

    /** Whether the network's chain has Advanced wallets at all, in any environment. */
    @JvmStatic
    fun advancedSupportedOn(networkCode: String): Boolean = advancedFamilyOffered(Networks.networkFamily(networkCode))
}
