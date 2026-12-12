package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject

/**
 * Chain identity: aliases, ledger codes, decimals.
 *
 * Ported from the TypeScript SDK's `src/networks.ts` and
 * the network-codes package's `index.ts`. See the SDK core contract, section 5.
 *
 * A chain is nameable three ways and they are **not** interchangeable:
 *
 * - the **alias** a caller passes (`sep`, `niles`, `tbnb`)
 * - the **ledger code** the ledger stores (`SEP`, `TRX-NILE`, `tBNB`)
 * - the **registry key** the on-ledger token registry uses (upper-case)
 *
 * Getting this wrong does not throw; it silently addresses a different asset.
 * So every conversion goes through this file rather than an ad-hoc
 * `uppercase()` at a call site.
 */
object Networks {

    /** One chain's identity and money-shape facts. */
    data class ChainConfig(
        val alias: String,
        val label: String,
        val ledgerCode: String,
        val poolSymbol: String,
        val nativeSymbol: String,
        val nativeDecimals: Int,
        /** Raw smallest units held back from a native send to cover L1 gas. */
        val nativeSendGasReserve: String,
    )

    const val SEPOLIA = "sep"
    const val TRON_NILE = "niles"
    const val BNB_TESTNET = "tbnb"
    /** Base Sepolia. Its ledger code is the same string. */
    const val BASE_SEPOLIA = "base-sepolia"
    /** Polygon Amoy. Its ledger code is the same string. */
    const val POLYGON_AMOY = "polygon-amoy"
    /** Arbitrum Sepolia. Its ledger code is the same string. */
    const val ARB_SEPOLIA = "arb-sepolia"

    /**
     * The network registry this library ships (`networks.json` on the
     * classpath, from `vectors/networks.json`, which
     * generate.ts writes from `@varnir/network-codes`), verbatim.
     */
    internal fun networksJson(): String =
        (Networks::class.java.getResourceAsStream("/networks.json")
            ?: error("networks.json is missing from the classpath"))
            .use { it.reader(Charsets.UTF_8).readText() }

    /**
     * The chain table from a networks.json document: every enabled testnet
     * entry with a pregen pool (generate.ts's rule), keyed by alias, in registry order - the same rule as the
     * TypeScript reference.
     */
    internal fun chainsFromRegistry(json: String): Map<String, ChainConfig> {
        val out = linkedMapOf<String, ChainConfig>()
        val networks = Gson().fromJson(json, JsonObject::class.java).getAsJsonArray("networks")
        for (element in networks) {
            val n = element.asJsonObject
            if (n.get("enabled")?.asBoolean != true) continue
            if (n.get("environment")?.asString != "testnet") continue
            val pool = n.get("pool")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val alias = n.get("canonical").asString
            out[alias] = ChainConfig(
                alias = alias,
                label = n.get("label").asString,
                ledgerCode = n.get("ledger").asString,
                poolSymbol = pool.get("symbol").asString,
                nativeSymbol = n.get("nativeSymbol").asString,
                nativeDecimals = n.get("nativeDecimals").asInt,
                nativeSendGasReserve = n.get("nativeGasReserve").asString,
            )
        }
        return out
    }

    /**
     * Every known chain, keyed by alias, read from the embedded network
     * registry rather than written out by hand: Sepolia (0.0001 ETH native
     * send reserve), Tron Nile (1.1 TRX) and BNB Smart Chain testnet
     * (0.0005 BNB) today.
     */
    val CHAINS: Map<String, ChainConfig> = chainsFromRegistry(networksJson())

    /** The aliases of the chains in one environment (`"testnet"`), in registry order. */
    @JvmStatic
    fun chainsForEnvironment(environment: String): List<String> {
        val envs = Gson().fromJson(networksJson(), JsonObject::class.java).getAsJsonArray("networks")
            .associate { it.asJsonObject.get("canonical").asString to it.asJsonObject.get("environment").asString }
        return CHAINS.keys.filter { envs[it] == environment }
    }

    /**
     * ANY registry network, enabled or not, by canonical code, ledger code or
     * alias (case-insensitive): its decoded entry, or null when not carried.
     */
    internal fun registryEntry(network: String): JsonObject? {
        val want = network.trim().lowercase()
        val networks = Gson().fromJson(networksJson(), JsonObject::class.java).getAsJsonArray("networks")
        for (element in networks) {
            val n = element.asJsonObject
            val names = listOf(n.get("canonical").asString, n.get("ledger").asString) +
                (n.getAsJsonArray("aliases")?.map { it.asString } ?: emptyList())
            if (names.any { it.lowercase() == want }) return n
        }
        return null
    }

    /**
     * The family of ANY registry network, enabled or not: `"evm"`, `"tron"`,
     * `"solana"` or `"bitcoin"`; null for a code the registry does not carry.
     * Unlike [chainConfig] it reads the whole registry, so a disabled network
     * such as `"btc-testnet4"` still answers.
     */
    @JvmStatic
    fun networkFamily(network: String): String? = registryEntry(network)?.get("family")?.asString

    // Every spelling that resolves to a chain - alias and ledger code, folded.
    private val index: Map<String, ChainConfig> = buildMap {
        for (config in CHAINS.values) {
            put(config.alias.lowercase(), config)
            put(config.ledgerCode.lowercase(), config)
        }
    }

    /**
     * Resolve a chain by alias (`"sep"`) or ledger code (`"SEP"`).
     *
     * Throws rather than guessing: an unknown chain resolving to a default
     * would address the wrong asset silently.
     */
    @JvmStatic
    fun chainConfig(network: String): ChainConfig =
        index[network.trim().lowercase()]
            ?: throw IllegalArgumentException(
                "unknown chain '$network' - known aliases: " +
                    CHAINS.values.joinToString(", ") { it.alias }
            )

    /** Reverse of [chainConfig]`.ledgerCode`: `"TRX-NILE"` to `"niles"`. */
    @JvmStatic
    fun chainFromLedgerCode(ledgerCode: String): String? =
        index[ledgerCode.trim().lowercase()]?.alias

    /**
     * The ledger's own spelling for a chain.
     *
     * Returns the code **exactly** as [CHAINS] declares it, including the
     * mixed-case `tBNB`. An unrecognised value comes back trimmed and
     * upper-cased, matching the convention the ad-hoc folds used before this
     * was centralised.
     *
     * `tBNB` here versus `TBNB` in the on-ledger registry is a real,
     * acknowledged inconsistency (core contract section 10.2), not a bug in
     * this function. A call site that needs `TBNB` wants
     * [toRegistryNetworkKey]; switching one for the other addresses a
     * different asset.
     */
    @JvmStatic
    fun toLedgerCode(network: String): String =
        index[network.trim().lowercase()]?.ledgerCode ?: network.trim().uppercase()

    /**
     * The upper-case key the on-ledger token registry is keyed by.
     *
     * This is where `tBNB` becomes `TBNB`. Deliberately a separate function so
     * the difference is a decision at the call site rather than a casing
     * accident.
     */
    @JvmStatic
    fun toRegistryNetworkKey(network: String): String = toLedgerCode(network).uppercase()
}
