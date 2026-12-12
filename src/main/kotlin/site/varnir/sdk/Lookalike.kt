package site.varnir.sdk

/** How close a lookalike is: [STRONG] is the first 3 and last 4 characters; [WEAK] is a banner, not a stop. */
enum class LookalikeLevel(val wire: String) { STRONG("strong"), WEAK("weak") }

/** A trusted address a candidate resembles. */
data class Lookalike(
    /** The trusted address (as given) the candidate resembles. */
    val of: String,
    val level: LookalikeLevel,
    /** How many leading characters (of the comparable part) match. */
    val start: Int,
    /** How many trailing characters (of the comparable part) match. */
    val end: Int,
)

/**
 * Address poisoning: is a destination a LOOKALIKE of one the user already pays?
 * (the address-poisoning design; ported from `address-lookalike.ts`.)
 *
 * An attacker sends dust from an address that shares the first and last few
 * characters with one the victim uses, hoping the victim later copies the
 * lookalike out of their history. This pure function is the one rule every
 * client uses, so they all agree.
 *
 * TRUSTED means addresses the user has PAID or SAVED (contacts), plus their own
 * wallets. NEVER pass addresses that have only sent TO the user: that is where
 * the attacker's dust address lives.
 *
 * A null result means "no lookalike" ONLY if the address parsed. An unparseable
 * candidate also gives null, so callers must first validate the exact string
 * they will send ([L1Address]) and pass that same string here. Cleaning it
 * differently would silently switch this check off.
 *
 * What counts as "the same characters": the part every address of a kind
 * shares is NOT counted (`0x` on EVM, the leading `T` on Tron, the
 * human-readable part, separator and witness-version letter on bech32, the
 * version character on legacy Bitcoin). EVM and bech32 ignore case; Tron and
 * legacy Bitcoin base58 are case-sensitive for equality but their ends are
 * compared ignoring case, because c/C, k/K, s/S, u/U, v/V, w/W, x/X, z/Z look
 * alike to a person and an attacker grinds the cheaper case-folded match.
 * Addresses of different kinds never match each other.
 *
 * STRONG: the first 3 and last 4 characters match. WEAK: the first 2 and last
 * 2, or 6 or more at ONE end alone.
 */
object Lookalikes {
    const val STRONG_START: Int = 3
    const val STRONG_END: Int = 4
    const val WEAK_START: Int = 2
    const val WEAK_END: Int = 2

    /** Matching characters at one end alone that make a weak lookalike. */
    const val ONE_END: Int = 6

    private const val BASE58 = "[1-9A-HJ-NP-Za-km-z]"
    private val EVM = Regex("^0x[0-9a-fA-F]{40}$")
    private val TRON = Regex("^T$BASE58{33}$")
    private val BECH32 = Regex("^(?:bc|tb|bcrt)1[a-z0-9]{10,}$", RegexOption.IGNORE_CASE)
    private val LEGACY_BTC = Regex("^[123mn]$BASE58{25,34}$")

    internal data class Comparable(val kind: String, val part: String, val full: String)

    /**
     * The part of an address that is compared, normalised, tagged with its kind
     * so different kinds never meet. Null for anything that is not an address
     * of a kind we compare (an unknown network, a malformed or empty string).
     */
    internal fun comparablePart(network: String, address: String): Comparable? {
        val family = Networks.networkFamily(network) ?: return null
        val a = address.trim()
        return when (family) {
            "evm" -> if (EVM.matches(a)) Comparable("evm", a.substring(2).lowercase(), a.lowercase()) else null
            "tron" -> if (TRON.matches(a)) Comparable("tron", a.substring(1), a) else null
            "bitcoin" -> {
                // bech32 / bech32m: one case only; drop `hrp` + `1` + the witness-version letter.
                if (BECH32.matches(a) && (a == a.lowercase() || a == a.uppercase())) {
                    val lower = a.lowercase()
                    val hrp = if (lower.startsWith("bcrt")) 4 else 2
                    Comparable("bech32", lower.substring(hrp + 2), lower)
                } else if (LEGACY_BTC.matches(a)) {
                    // Legacy base58 (1..., 3..., m..., n..., 2...): drop the version character; case matters.
                    Comparable("base58", a.substring(1), a)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun sharedPrefix(a: String, b: String): Int {
        val max = minOf(a.length, b.length)
        var i = 0
        while (i < max && a[i] == b[i]) i++
        return i
    }

    private fun sharedSuffix(a: String, b: String, limit: Int): Int {
        val max = minOf(a.length, b.length, limit)
        var i = 0
        while (i < max && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
        return i
    }

    /** True when both are the same address on this network (case rules above). */
    @JvmStatic
    fun sameL1Address(network: String, a: String, b: String): Boolean {
        val x = comparablePart(network, a)
        val y = comparablePart(network, b)
        return x != null && y != null && x.kind == y.kind && x.full == y.full
    }

    /**
     * The trusted address [candidate] most resembles, or null. [trusted] is
     * every address for THIS network the user has PAID or SAVED. A candidate
     * equal to a trusted address is known, not a lookalike.
     */
    @JvmStatic
    fun findLookalike(network: String, candidate: String, trusted: List<String>): Lookalike? {
        val c = comparablePart(network, candidate) ?: return null
        // Base58 kinds are matched ignoring case at the ends; equality below stays exact.
        val folded = c.kind == "tron" || c.kind == "base58"
        fun cmp(part: String) = if (folded) part.lowercase() else part
        val cPart = cmp(c.part)
        var best: Lookalike? = null
        var bestScore = -1
        for (k in trusted) {
            val p = comparablePart(network, k) ?: continue
            if (p.kind != c.kind) continue
            // The very same address (the full normalised string, not just the compared part) is known.
            if (p.full == c.full) return null
            val pPart = cmp(p.part)
            // Same compared part but a different prefix (bc1q vs bc1p, 1 vs 3) or only a different case on a
            // base58 kind: not the same address, and as close as it gets.
            if (pPart == cPart) {
                val score = 2000 + cPart.length
                if (score > bestScore) {
                    bestScore = score
                    best = Lookalike(k, LookalikeLevel.STRONG, cPart.length, 0)
                }
                continue
            }
            val start = sharedPrefix(cPart, pPart)
            // Suffix is counted only up to what the prefix has not already covered.
            val end = sharedSuffix(cPart, pPart, minOf(cPart.length, pPart.length) - start)
            val level = when {
                start >= STRONG_START && end >= STRONG_END -> LookalikeLevel.STRONG
                (start >= WEAK_START && end >= WEAK_END) || start >= ONE_END || end >= ONE_END -> LookalikeLevel.WEAK
                else -> null
            } ?: continue
            val score = (if (level == LookalikeLevel.STRONG) 1000 else 0) + start + end
            if (score > bestScore) {
                bestScore = score
                best = Lookalike(k, level, start, end)
            }
        }
        return best
    }
}

/** See [Lookalikes.findLookalike]. */
fun findLookalike(network: String, candidate: String, trusted: List<String>): Lookalike? =
    Lookalikes.findLookalike(network, candidate, trusted)
