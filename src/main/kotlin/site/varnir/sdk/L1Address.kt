package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.bouncycastle.jcajce.provider.digest.Keccak

/**
 * L1 destination validation, run by [VarnirClient.send] before anything is
 * looked up, signed or sent (core contract section 5.2).
 *
 * One rule per address family, chosen by the NETWORK's registry family:
 * - `evm`: `0x` + 40 hex. A mixed-case address must carry a valid EIP-55
 *   checksum; all-lower or all-upper carries none and is accepted.
 * - `tron`: a base58check T-address (21 bytes, version byte `0x41`).
 * - `bitcoin`: btc-core's rules for the network ([Bitcoin]).
 *
 * Any other family FAILS CLOSED: it is refused, naming the family. Pinned by `addresses.json`, generated from
 * the TypeScript reference. Keccak-256 (original padding, not NIST SHA-3) is a
 * hash from BouncyCastle, which this SDK already depends on; it is not signing.
 */
object L1Address {

    private val EVM_SHAPE = Regex("^0x[0-9a-fA-F]{40}$")

    /** Ethereum's Keccak-256 (original padding). */
    @JvmStatic
    fun keccak256(data: ByteArray): ByteArray = Keccak.Digest256().digest(data)

    private fun evmChecksumOk(address: String): Boolean {
        val body = address.substring(2)
        if (body == body.lowercase() || body == body.uppercase()) return true
        val lower = body.lowercase()
        val digest = keccak256(lower.toByteArray(Charsets.US_ASCII))
        val expected = buildString {
            for (i in lower.indices) {
                val byte = digest[i / 2].toInt() and 0xff
                val nibble = if (i % 2 == 0) byte shr 4 else byte and 0x0f
                append(if (nibble >= 8) lower[i].uppercaseChar() else lower[i])
            }
        }
        return expected == body
    }

    private fun tronOk(address: String): Boolean {
        val payload = try {
            Bitcoin.base58checkDecode(address)
        } catch (e: VarnirException) {
            return false
        }
        return payload.size == 21 && payload[0] == 0x41.toByte() && address.length == 34
    }

    /**
     * Why [address] is not a valid destination on [network] (any registry code
     * or alias, enabled or not), or null when it is. An unknown network is
     * itself a problem.
     */
    @JvmStatic
    fun problem(network: String, address: String): String? {
        val entry = Networks.registryEntry(network) ?: return "unknown chain \"$network\""
        if (address.isEmpty()) return "the address is empty"
        val canonical = entry.get("canonical").asString
        return when (entry.get("family").asString) {
            "evm" -> when {
                !EVM_SHAPE.matches(address) ->
                    "$address is not an EVM address (0x and 40 hex characters) for $canonical"
                !evmChecksumOk(address) -> "$address fails its EIP-55 checksum"
                else -> null
            }
            "tron" ->
                if (tronOk(address)) null
                else "$address is not a valid Tron address (base58check, starts with T) for $canonical"
            "bitcoin" -> try {
                Bitcoin.decode(canonical, address)
                null
            } catch (e: VarnirException) {
                "$address is not a valid Bitcoin address for $canonical: ${e.message}"
            }
            else -> "$canonical is in the '${entry.get("family").asString}' address family, which has no destination rules; refusing rather than send unchecked"
        }
    }

    /** Whether [address] is a valid destination on [network]. */
    @JvmStatic
    fun isValid(network: String, address: String): Boolean = problem(network, address) == null

    /** Throws [VarnirException] with [VarnirErrorCode.VALIDATION] naming the problem; returns when valid. */
    @JvmStatic
    fun assertValid(network: String, address: String) {
        val problem = problem(network, address)
        if (problem != null) throw VarnirException(VarnirErrorCode.VALIDATION, problem)
    }
}
