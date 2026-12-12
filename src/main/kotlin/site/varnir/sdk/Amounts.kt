package site.varnir.sdk

import java.math.BigInteger

/**
 * Amount encoding: decimal strings in, raw integer strings out.
 *
 * A faithful port of `toRawAmount` / `fromRawAmount` in
 * the TypeScript SDK's `src/networks.ts`. See the SDK core contract, section 4.
 *
 * **No floating point appears anywhere in this file, and none ever should.**
 * `Double` cannot hold 18 decimal places - at wei scale the rounding error is
 * whole tokens - so the money path is `String` and [BigInteger] only. There is
 * deliberately no overload taking a `Double`: an API that accepts one invites a
 * caller to lose precision before this code is ever reached.
 *
 * Three behaviours look like strictness for its own sake and are not. Each is
 * copied from the reference implementation, and the shared golden vectors pin
 * all three:
 *
 * 1. **Amounts are non-negative.** A negative amount is a direction, and
 *    direction is which way a transfer goes, never a sign on the number.
 * 2. **Excess precision is an error, even when the extra digits are zeros.**
 *    `"1.0000001"` at 6 decimals is refused rather than truncated, because
 *    truncating moves a different amount than the caller wrote.
 * 3. **An amount that rounds to zero is refused.** `"0.1"` at 0 decimals would
 *    otherwise become a transfer of nothing that looks like it succeeded.
 */
object Amounts {

    private val PLAIN_DECIMAL = Regex("""^\d*(\.\d*)?$""")
    private val DIGITS = Regex("""^\d+$""")
    private val LEADING_ZEROS = Regex("""^0+(?=\d)""")

    /**
     * `"1.5"` at 6 decimals becomes `"1500000"`.
     *
     * Pure string arithmetic: the point is removed and the fraction padded,
     * never multiplied by `10.pow(decimals)` as a floating-point value.
     *
     * @throws IllegalArgumentException for a negative or malformed amount, for
     *   more precision than the asset can represent, or for an amount that
     *   would round to zero.
     */
    @JvmStatic
    fun toRaw(amount: String, decimals: Int): String {
        val trimmed = amount.trim()
        require(PLAIN_DECIMAL.matches(trimmed) && trimmed.isNotEmpty() && trimmed != ".") {
            "'$trimmed' is not a plain non-negative decimal amount."
        }

        val point = trimmed.indexOf('.')
        val whole = if (point >= 0) trimmed.substring(0, point) else trimmed
        val fraction = if (point >= 0) trimmed.substring(point + 1) else ""

        require(fraction.length <= decimals) {
            "Amount '$trimmed' has more than $decimals decimal places, which this asset can't represent."
        }

        val padded = whole.ifEmpty { "0" } + fraction.padEnd(decimals, '0')
        val raw = LEADING_ZEROS.replace(padded, "")
        require(raw != "0") { "Amount '$trimmed' rounds to zero." }
        return raw
    }

    /**
     * `"1500000"` at 6 decimals becomes `"1.5"`.
     *
     * The inverse of [toRaw], with one deliberate asymmetry: a value that is
     * not a plain digit string is **returned unchanged** rather than throwing.
     * This is display-side, and a caller rendering a balance would rather show
     * whatever the ledger said than crash a page over one unexpected field.
     */
    @JvmStatic
    fun fromRaw(raw: String, decimals: Int): String {
        if (!DIGITS.matches(raw)) return raw
        if (decimals == 0) return raw.trimStart('0').ifEmpty { "0" }

        val padded = raw.padStart(decimals + 1, '0')
        val whole = padded.substring(0, padded.length - decimals).ifEmpty { "0" }
        val fraction = padded.substring(padded.length - decimals).trimEnd('0')
        return if (fraction.isEmpty()) whole else "$whole.$fraction"
    }
}
