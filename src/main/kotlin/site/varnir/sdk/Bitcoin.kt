package site.varnir.sdk

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Bitcoin address validation: bech32/bech32m and base58check.
 *
 * A port of the btc-core package's `address.ts` (`decodeAddress` /
 * `normaliseBtcAddress`), pinned by `bitcoin.json`, which is generated FROM
 * btc-core. We pay P2PKH, P2SH, P2WPKH, P2WSH and P2TR; witness versions 2-16
 * and v1 programs that are not 32 bytes are refused (fail closed), and so is an
 * address for another Bitcoin network.
 */
object Bitcoin {

    /** A decoded Bitcoin address. */
    class Address(
        /** `p2pkh`, `p2sh`, `p2wpkh`, `p2wsh` or `p2tr`. */
        val type: String,
        /** The hash or witness program the address commits to. */
        val hash: ByteArray,
        /** The canonical form (bech32 lower-case, base58 as given). */
        val address: String,
    )

    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val B58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val GENERATOR = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
    private const val BECH32 = 1
    private const val BECH32M = 0x2bc830a3

    private class Params(val hrp: String, val p2pkh: Int, val p2sh: Int)

    // btc-core's BTC_NETWORKS.
    private val NETWORKS = mapOf(
        "btc" to Params("bc", 0x00, 0x05),
        "btc-testnet4" to Params("tb", 0x6f, 0xc4),
        "btc-signet" to Params("tb", 0x6f, 0xc4),
        "btc-regtest" to Params("bcrt", 0x6f, 0xc4),
    )

    private fun bad(message: String) = VarnirException(VarnirErrorCode.VALIDATION, message)

    private fun polymod(values: List<Int>): Int {
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if (((top ushr i) and 1) == 1) chk = chk xor GENERATOR[i]
        }
        return chk
    }

    private fun hrpExpand(hrp: String): List<Int> =
        hrp.map { it.code shr 5 } + 0 + hrp.map { it.code and 31 }

    private class Bech32(val hrp: String, val data: List<Int>, val constant: Int)

    private fun bech32Decode(s: String): Bech32 {
        if (s.length > 90) throw bad("Bech32 string too long")
        var hasLower = false
        var hasUpper = false
        for (c in s) {
            if (c.code < 33 || c.code > 126) throw bad("Bech32 character out of range")
            if (c in 'a'..'z') hasLower = true
            if (c in 'A'..'Z') hasUpper = true
        }
        if (hasLower && hasUpper) throw bad("Bech32 mixed case")
        val lower = s.lowercase()
        val pos = lower.lastIndexOf('1')
        if (pos < 1) throw bad("Bech32 missing or empty human-readable part")
        if (pos + 7 > lower.length) throw bad("Bech32 checksum too short")
        val hrp = lower.substring(0, pos)
        val data = lower.substring(pos + 1).map {
            val d = CHARSET.indexOf(it)
            if (d == -1) throw bad("Bech32 invalid data character")
            d
        }
        val check = polymod(hrpExpand(hrp) + data)
        if (check != BECH32 && check != BECH32M) throw bad("Bech32 invalid checksum")
        return Bech32(hrp, data.dropLast(6), check)
    }

    private fun bits5to8(data: List<Int>): List<Int> {
        var acc = 0
        var bits = 0
        val out = ArrayList<Int>()
        for (v in data) {
            acc = (acc shl 5) or v
            bits += 5
            while (bits >= 8) {
                bits -= 8
                out.add((acc shr bits) and 0xff)
            }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bits >= 5 || acc != 0) throw bad("Invalid padding")
        return out
    }

    private fun decodeSegwit(expectedHrp: String, addr: String): Pair<Int, List<Int>> {
        val d = bech32Decode(addr)
        if (d.hrp != expectedHrp) throw bad("Wrong network prefix")
        if (d.data.isEmpty()) throw bad("Empty data section")
        val version = d.data[0]
        if (version > 16) throw bad("Invalid witness version")
        val program = bits5to8(d.data.drop(1))
        if (program.size < 2 || program.size > 40) throw bad("Invalid program length")
        if (version == 0 && program.size != 20 && program.size != 32) {
            throw bad("Invalid program length for witness version 0")
        }
        if ((version == 0) != (d.constant == BECH32)) {
            throw bad(if (version == 0) "Witness v0 must use bech32" else "Witness v1+ must use bech32m")
        }
        return version to program
    }

    private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    /** base58check to its payload; throws [VarnirException] (VALIDATION) otherwise. */
    @JvmStatic
    fun base58checkDecode(s: String): ByteArray {
        var n = BigInteger.ZERO
        val fiftyEight = BigInteger.valueOf(58)
        for (ch in s) {
            val d = B58.indexOf(ch)
            if (d == -1) throw bad("Invalid base58 character")
            n = n.multiply(fiftyEight).add(BigInteger.valueOf(d.toLong()))
        }
        val body = n.toByteArray().let { if (n.signum() == 0) ByteArray(0) else if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val zeros = s.takeWhile { it == '1' }.length
        val raw = ByteArray(zeros) + body
        if (raw.size < 5) throw bad("base58check too short")
        val payload = raw.copyOfRange(0, raw.size - 4)
        val check = raw.copyOfRange(raw.size - 4, raw.size)
        if (!sha256(sha256(payload)).copyOfRange(0, 4).contentEquals(check)) {
            throw bad("Invalid base58check checksum")
        }
        return payload
    }

    /**
     * Decode an address for one network (`"btc"`, `"btc-testnet4"`, `"btc-signet"` or
     * `"btc-regtest"`). Throws [VarnirException] with
     * [VarnirErrorCode.VALIDATION] on anything malformed, on an address for
     * another network, and on witness versions we refuse to pay.
     */
    @JvmStatic
    fun decode(network: String, address: String): Address {
        val params = NETWORKS[network] ?: throw bad("Unknown Bitcoin network: $network")
        if (address.isEmpty()) throw bad("Empty address")
        if (address.trim() != address) throw bad("Address has surrounding whitespace")
        if (address.lowercase().startsWith(params.hrp + "1")) {
            val (version, program) = decodeSegwit(params.hrp, address)
            val canonical = address.lowercase()
            val hash = ByteArray(program.size) { program[it].toByte() }
            if (version == 0) return Address(if (program.size == 20) "p2wpkh" else "p2wsh", hash, canonical)
            if (version == 1 && program.size == 32) return Address("p2tr", hash, canonical)
            throw bad("Unsupported witness version $version")
        }
        val payload = try {
            base58checkDecode(address)
        } catch (e: VarnirException) {
            throw bad("Not a valid Bitcoin address for this network")
        }
        if (payload.size != 21) throw bad("Invalid base58 address length")
        val version = payload[0].toInt() and 0xff
        val hash = payload.copyOfRange(1, payload.size)
        if (version == params.p2pkh) return Address("p2pkh", hash, address)
        if (version == params.p2sh) return Address("p2sh", hash, address)
        throw bad("Address is for a different network")
    }

    /** The canonical form of a valid address; throws exactly when [decode] does. */
    @JvmStatic
    fun normalise(network: String, address: String): String = decode(network, address).address

    /** Whether [decode] accepts the address. */
    @JvmStatic
    fun isValid(network: String, address: String): Boolean =
        try {
            decode(network, address)
            true
        } catch (e: VarnirException) {
            false
        }
}
