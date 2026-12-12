package site.varnir.sdk

/** The tone a surface maps to its own styling. */
enum class PayoutStatusTone(val wire: String) {
    PENDING("pending"), CONFIRMED("confirmed"), FAILED("failed"), HELD("held"), CANCELLED("cancelled"),
}

/** What to show for a transaction's status. */
data class PayoutStatusView(
    val tone: PayoutStatusTone,
    /** The headline badge text. */
    val label: String,
    /** One plain sentence for a detail page, or null when the label says it all. */
    val detail: String?,
    /** Nothing about it will change any more (stop polling). */
    val final: Boolean,
)

/**
 * THE ONE place a transaction's status is turned into words (ported from
 * `payout-status.ts`), so a payout can never read "Confirmed" in one place and
 * "Failed" in another.
 *
 * Two separate ideas, deliberately not merged: the row's `status` says whether
 * the LEDGER transaction committed; a withdrawal's `outcome`
 * (Varnir.ConfirmWithdraw's billing record) says what happened to the L1
 * payout. A failed outcome is ALWAYS refunded in full on the ledger, so it
 * reads "Failed - refunded", never "Confirmed".
 */
object PayoutStatuses {
    const val FAILED_REFUNDED_LABEL: String = "Failed — refunded"
    const val AWAITING_REFUND_LABEL: String = "Awaiting refund"
    private const val REFUSED: String =
        "The network refused this send to the recipient address (for example, a contract that does not accept coin sends)"

    /**
     * @param status the row's own status: `pending`, `confirmed` or `failed`.
     * @param outcome only withdrawals have one: `sent`, `failed-on-chain` or `failed-before-inclusion`.
     * @param kind `withdrawal` makes a bare `failed` read "Failed - refunded".
     * @param hold the new-recipient hold's state on this payment, if there is one.
     * @param refundAt set when the network refused the payout at the gas estimate: when it is refunded, as the
     *   reader should see it. Added last, so the existing Java overloads (@JvmOverloads) keep their signatures.
     */
    @JvmStatic
    @JvmOverloads
    fun payoutStatus(
        status: String,
        outcome: String? = null,
        kind: String? = null,
        hold: String? = null,
        refundAt: String? = null,
    ): PayoutStatusView {
        if (hold == "held") {
            return PayoutStatusView(
                PayoutStatusTone.HELD, "Held",
                "The first payment to a new recipient waits 24 hours. Nothing has been sent yet.", false,
            )
        }
        if (hold == "cancelled") {
            return PayoutStatusView(PayoutStatusTone.CANCELLED, "Cancelled", "Cancelled while held. Nothing was sent.", true)
        }
        // refundAt: the network refused the payout at the gas estimate; when it is refunded, as the reader should see it.
        if (!refundAt.isNullOrEmpty()) {
            if (outcome == "failed-on-chain" || outcome == "failed-before-inclusion" || status == "failed") {
                return PayoutStatusView(
                    PayoutStatusTone.FAILED, FAILED_REFUNDED_LABEL,
                    "$REFUSED, so the full amount was refunded to your balance and Varnir covered any network fee. " +
                        "Recorded on the ledger.",
                    true,
                )
            }
            if (status == "confirmed" || outcome == "sent") {
                return PayoutStatusView(PayoutStatusTone.CONFIRMED, "Confirmed", null, true)
            }
            return PayoutStatusView(
                PayoutStatusTone.HELD, AWAITING_REFUND_LABEL,
                "$REFUSED. Varnir keeps re-checking it; if it is still refused at $refundAt, the full amount is " +
                    "refunded to your balance automatically.",
                false,
            )
        }
        if (outcome == "failed-on-chain") {
            return PayoutStatusView(
                PayoutStatusTone.FAILED, FAILED_REFUNDED_LABEL,
                "The payout was included on chain but failed. The full amount was refunded to your balance and Varnir " +
                    "covered the network fee. Recorded on the ledger.",
                true,
            )
        }
        if (outcome == "failed-before-inclusion") {
            return PayoutStatusView(
                PayoutStatusTone.FAILED, FAILED_REFUNDED_LABEL,
                "The payout never made it into a block (cancelled or expired). The full amount was refunded to your " +
                    "balance. Recorded on the ledger.",
                true,
            )
        }
        if (status == "failed") {
            return if (kind == "withdrawal") {
                PayoutStatusView(PayoutStatusTone.FAILED, FAILED_REFUNDED_LABEL, "The payout failed and the full amount was refunded.", true)
            } else {
                PayoutStatusView(PayoutStatusTone.FAILED, "Failed", null, true)
            }
        }
        if (status == "confirmed" || outcome == "sent") {
            return PayoutStatusView(PayoutStatusTone.CONFIRMED, "Confirmed", null, true)
        }
        return PayoutStatusView(PayoutStatusTone.PENDING, "Pending", null, false)
    }
}

/** See [PayoutStatuses.payoutStatus]. */
@JvmOverloads
fun payoutStatus(
    status: String,
    outcome: String? = null,
    kind: String? = null,
    hold: String? = null,
    refundAt: String? = null,
): PayoutStatusView = PayoutStatuses.payoutStatus(status, outcome, kind, hold, refundAt)
