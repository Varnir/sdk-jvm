package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject
import java.math.BigInteger

/*
 * Invoices on the ledger (`Varnir.Invoices`): create, cancel, register the display copy.
 *
 * Ported from the Python SDK (`varnir/_commerce.py`, the reference port) following
 * the SDK ledger-invoices design, section 6b included. Where the Python reads `error.after_transport_failure`
 * this reads [LedgerRejectionException.afterTransportFailure]; it signs and sends through the client's own `submit`
 * (the helper `send` and `transferOnLedger` use) and reads ledger streams through `invoiceRead` (an agreed node read: no gateway fallback, 2 nodes off the testnet).
 */

private val HEX64 = Regex("[0-9a-f]{64}")

/** A token given by address (hex, with or without 0x, or a Tron base58 address) rather than by symbol. */
private val TOKEN_ADDRESS = Regex("(0x)?[0-9a-fA-F]{20,}|T[1-9A-HJ-NP-Za-km-z]{33}")

/**
 * The scanner's refusals that only mean "not yet": it cannot see the new invoice on its node, the ledger could
 * not be read just then, a just-claimed wallet is not in its wallet table yet, or the creating transaction is not
 * in its ledger read yet.
 */
private val REGISTER_LAG = Regex(
    "may not have reached every node|could not be read just now|No such invoice on the ledger" +
        "|is not one of this identity's wallets here|created that stream is not on the ledger",
    RegexOption.IGNORE_CASE,
)

/** Varnir.Invoices' own refusals of THIS wallet (walletRefusal): another wallet of the account may do. */
private val WALLET_REFUSAL = Regex(
    "Invoices - (the wallet (is not a deposit wallet|is a signing record|was replaced|cannot take an invoice)" +
        "|\\\$o\\.wallet is not a wallet|Bitcoin invoices are not paid)",
)

/**
 * How long after a token's `$expire` a transaction that a node accepted may still commit: the node's contract run
 * timeout (20 minutes) plus 5 minutes, as the ops notes say (the servers' environment variables
 * GAS_MOVE_UNCONFIRMED_SUBMIT_MS, the memory-tuning notes). Only after this and a clock-skew margin is "nothing
 * was committed under this token" definite.
 */
private const val LATE_COMMIT_WINDOW_MS: Long = 25 * 60 * 1000
private const val CLOCK_SKEW_MARGIN_MS: Long = 60 * 1000

/** The longest a retry token may lie ahead (it is the transaction's own expiry). */
private const val MAX_TOKEN_AHEAD_MS: Long = 30 * 60 * 1000

/** How often the scanner is asked again about a "not yet" answer, and how many `create`s one wallet may see. */
private const val REGISTER_RETRIES = 8
private const val CREATE_ATTEMPTS = 4

private const val DAY_MS: Long = 24 * 60 * 60 * 1000

/** A wallet read from the ledger for an invoice: [state] is null when it could not be read. */
private class InvoiceWallet(
    val id: String,
    val address: String,
    val network: String,
    val state: GsonObject?,
    val wallet: VarnirWallet,
    /** Why this wallet must not be used (the ledger says otherwise than the listing did), else null. */
    val rejected: String? = null,
    /** The read FAILED (no usable answer): an outage, not "unusable", so it never leads to a claim. */
    val unreadable: Boolean = false,
    /** What the failed read said (for [unreadable]). */
    val why: String = "",
)

/** A wallet to try: a listed one (its ledger state is read when it is tried) or one already read. */
private class Candidate(
    private val listed: VarnirWallet?,
    private var view: InvoiceWallet?,
    private val cfg: Networks.ChainConfig? = null,
) {
    fun view(client: VarnirClient): InvoiceWallet =
        view ?: client.invoiceWalletView(listed!!, cfg!!).also { view = it }
}

/** What one create call asks for, after validation. */
private class Ask(
    val contract: String,
    val cfg: Networks.ChainConfig,
    val tokenKey: String,
    val decimals: Int,
    val askedRaw: String,
    val expires: Long,
    val onAmountTaken: String,
    val fixedExpireAt: Long?,
    val name: String,
    val description: String?,
    val reference: String?,
    val callbackUrl: String?,
) {
    /** The creator's tenancy for a member-signed invoice, once read ([memberTenancy]); null for a hub invoice. */
    var tenancy: Tenancy? = null

    /** Whether this call has signed a create yet: "nothing was signed" is true only while it has not. */
    var signedAny = false
}

/** The tenancy a member-signed invoice belongs to, with the terms it carries. */
private class Tenancy(val id: String, val version: Int, val shardId: String, val fees: InvoiceFees)

/** What is true about this call's signatures so far: nothing signed, or every signed create refused. */
private fun signedNote(ask: Ask?): String =
    if (ask?.signedAny == true) "Every create this call signed was refused, so nothing was committed." else "Nothing was signed."

/** An invoice this identity made earlier: its id, its `create` umid and its raw amount. */
private class Hit(val invoiceId: String, val umid: String?, val amount: String)

/** A refusal another wallet of the account could avoid (full, tenancy-fee wallet). */
private class TryNextWallet(val error: VarnirException) : RuntimeException(error.message)

/**
 * Create an invoice ON THE LEDGER (`Varnir.Invoices` `create`).
 *
 * This identity builds and signs the `create` locally with its own owner key and sends it to the ledger nodes;
 * the ledger decides, and from then on the ledger alone decides which payment pays it. Then it registers the
 * display copy with the scanner ([registerInvoice]). The scanner holds no key and creates nothing.
 *
 * **What the ledger holds** is only the wallet, `network`, `token`, `amount` and the expiry. [name],
 * [description], [reference] and [callbackUrl] (the webhook) are the scanner's display copy and stay there.
 * [name] is required for that copy.
 *
 * [amount] is a human decimal (`"25.50"`), scaled to raw units at the token's decimals. [currency] is
 * `"native"`, a token address from the registry, or its symbol (`"USDT"`, which must be unambiguous on the chain).
 *
 * **Wallet.** One invoice is paid to ONE wallet, on one chain, in one asset. By default this reuses a wallet the
 * account already owns on [chain] (the same address carries invoice after invoice): the first one that is not
 * full, and only if there is none, or all are full, is one claimed (as [createWallet]). [walletId] names a wallet
 * yourself ([chain] is then read from it). [newWallet] = true always claims a fresh address; it counts towards
 * the plan's wallet allowance.
 *
 * **Same amount twice.** The ledger refuses a second open invoice for the same amount and asset on a wallet and
 * names the next free amount. By default ([onAmountTaken] = `"refuse"`, decision 2026-11-25 #4: declined, never
 * adjusted) this throws and [VarnirException.nextFreeAmount] is the free one. `"next_free"` is an explicit
 * opt-in: it uses that amount and [VarnirInvoice.amountAdjusted] says so, so the payer must pay the returned
 * `amount`, not the one asked for.
 *
 * **Expiry.** [expiresAt] (ms since the epoch) or [expiresIn] (seconds from now), at most 30 days on the ledger's
 * own clock; the default leaves a margin under that.
 *
 * **Deposit minimum.** An invoice is paid by one deposit of the exact amount, and a deposit below its asset's
 * minimum is never registered, so an amount below it is refused with `VALIDATION` before a wallet is listed or claimed and before anything is signed (a named wallet id and the token registry are read first) (the published defaults of @varnir/network-codes deposit-minimum.ts: about US$1 of each native
 * coin, a small fixed amount on a testnet, one whole unit of a dollar stablecoin; any other token and Bitcoin are
 * not gated).
 *
 * **Tenancy members.** A member of a tenancy that allows member-signed invoices (`invoiceFee.memberSigned: true`,
 * membership signing) gets a tenancy invoice: the tag with the fee terms that apply now
 * ([Invoices.invoiceTermsFor]), its shard as an unsigned `$o.tenant`, `$r.tenant`, signed by the member alone; the
 * ledger checks the terms and the membership again, and [VarnirInvoice.tenant] says which. Any other member gets
 * `VALIDATION` before anything is signed (the tenancy does not allow member-signed invoices; every invoice is
 * member-signed, there is no gateway path); a ledger refusal that says so is `CONTRACT_REJECTED`. The ledger's own refusal is `CONTRACT_REJECTED` for anything else
 * (`INVOICE_WALLET_FULL`, a wallet that cannot take invoices...). On a network whose config has no `invoices` contract (production today) it throws `VALIDATION`
 * naming that, and [createScannerInvoice] is the explicit scanner-only path.
 *
 * **Retrying after a lost reply.** [fixedExpireAt] (ms, a few minutes ahead) is the RETRY TOKEN, and it IS the
 * expiry: with it [expiresAt] is refused and the invoice's expiry is derived from it, so only calls with the same
 * token are the same logical request. If a call fails with `NODE_UNREACHABLE` or `OUTCOME_UNKNOWN` the create MAY
 * have committed: call again with the SAME arguments and mode (the same [chain] or [walletId]; [newWallet] is
 * refused with a token) and the SAME token. Before signing anything the SDK then scans ALL open entries of every
 * candidate wallet for this network and asset, one wallet at a time, for this account's own open invoice with
 * that expiry, whatever amount it was signed at, and returns (and registers) it instead of creating another. A
 * call with a token NEVER claims a wallet (the first call may have claimed one the wallet list does not show
 * yet): with no usable wallet it throws `VALIDATION`; pass [walletId] (a failure after a claim carries it as
 * [VarnirException.walletId]). An unreadable wallet or invoice is `OUTCOME_UNKNOWN`, never "not ours". A
 * post-quantum signature is randomised, so a resend is matched by that scan, not by bytes. When the first
 * invoice is no longer in the open index, the rebuilt create has the same `$tx`, which the ledger refuses as
 * "Transaction Exists" (every key at network build 51103 or more, classical keys at any build); the SDK then
 * reads the invoice that entry made (by its umid): open, it is returned; paid, cancelled or expired, it is
 * `ALREADY_SETTLED` with [VarnirException.invoiceId] (a new invoice needs a new token). Without a token there is
 * no lookup: two calls are two invoices (or a clash), and a refusal after a node that timed out, or a
 * "Transaction Exists", is `OUTCOME_UNKNOWN`. A call that may need a retry should pass [fixedExpireAt] from the start.
 *
 * **The token must be unique per logical request** (a bare timestamp is not: add random milliseconds). Two
 * different requests that share a token would be taken for each other: a hit at another amount than asked
 * (lower, or any different in `refuse` mode) is refused with `VALIDATION`, but one at an equal or higher amount
 * in `next_free` mode cannot be told from an adjustment, and the display copy of the invoice found is registered
 * again (last write wins). A retry with a different [walletId], [expiresIn], mode or amount is a NEW request.
 * **A node that timed out can still commit the first transaction until the token has passed**, so the fully
 * safe recipe is: wait until [fixedExpireAt] has passed by 25 minutes (a node's contract run timeout plus 5
 * minutes; plus a minute for clock skew), then call with the same token. A token in the past runs the lookup
 * ONLY (nothing is ever signed) and returns the invoice found; a miss is `OUTCOME_UNKNOWN` naming the time to
 * wait until, and only after that time `NOT_FOUND`: "no OPEN invoice exists under this token" (it may have been paid, cancelled or expired; check listInvoices before creating another with a new token).
 *
 * Only the identity's own owner key (stake 100) may create an invoice on the ledger: a scoped `offledger` key
 * with `invoices:create` cannot.
 */
@JvmOverloads
fun VarnirClient.createInvoice(
    name: String,
    amount: String,
    chain: String? = null,
    walletId: String? = null,
    currency: String = "native",
    newWallet: Boolean = false,
    keyMethod: String = "standard",
    expiresAt: Long? = null,
    expiresIn: Long? = null,
    onAmountTaken: String = "refuse",
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
    fixedExpireAt: Long? = null,
): VarnirInvoice {
    requireNodes()
    val contract = invoicesContract()
    if (name.isBlank()) throw VarnirException(VarnirErrorCode.VALIDATION, "createInvoice: a name is required.")
    if (onAmountTaken != "next_free" && onAmountTaken != "refuse") {
        throw VarnirException(VarnirErrorCode.VALIDATION, "onAmountTaken must be 'next_free' or 'refuse'.")
    }
    if (walletId != null && newWallet) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "Give either walletId or newWallet, not both.")
    }
    if (newWallet && fixedExpireAt != null) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "A retry (fixedExpireAt) must name the wallet the first call used: pass walletId, " +
                "not newWallet = true (a new call would claim another wallet).",
        )
    }
    if (walletId == null && chain == null) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION, "createInvoice: give a chain, or the walletId to pay into.",
        )
    }
    val now = invoiceNowMs()
    if (fixedExpireAt != null) {
        if (expiresAt != null) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "fixedExpireAt (the retry token) already fixes the invoice's expiry: give " +
                    "expiresIn, or nothing, with it, not expiresAt.",
            )
        }
        if (fixedExpireAt > now + MAX_TOKEN_AHEAD_MS) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "fixedExpireAt is the transaction's expiry and the default invoice expiry derives " +
                    "from it: a few minutes ahead, at most 30 minutes (the ledger allows an invoice " +
                    "30 days by default).",
            )
        }
    }
    // A token already in the past is LOOKUP ONLY (nothing is signed). The lookup sees OPEN entries only, so even
    // after the late-commit window a miss never proves that nothing was created (see the NOT_FOUND text).
    val lookupOnly = fixedExpireAt != null && fixedExpireAt <= now
    val base = if (fixedExpireAt == null) now else fixedExpireAt - Transactions.LEDGER_TX_TTL_MS
    val expires = invoiceExpiry(now, base, expiresAt, expiresIn, lookupOnly)

    var explicit: InvoiceWallet? = null
    var chainName = chain
    if (walletId != null) {
        val found = invoiceWalletFromLedger(walletId, fixedExpireAt != null)
        val chainAlias = Networks.chainFromLedgerCode(found.network)
            ?: throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "wallet $walletId is on '${found.network}', a network this build does not know.",
            )
        if (chain != null && chainOf(chain).alias != chainAlias) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION, "wallet $walletId is on $chainAlias, not ${chainOf(chain).alias}.",
            )
        }
        explicit = found
        chainName = chainAlias
    }
    val cfg = chainOf(chainName!!)
    val (tokenKey, decimals, symbol) = invoiceAsset(cfg, currency)
    val askedRaw = try {
        Amounts.toRaw(amount, decimals)
    } catch (e: IllegalArgumentException) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "createInvoice: ${e.message}", cause = e)
    }
    if (!Regex("[1-9][0-9]{0,29}").matches(askedRaw)) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "createInvoice: the amount must be at least one smallest unit and fit 30 digits.",
        )
    }
    // Before a wallet is listed or claimed and before anything is signed (a named wallet id and the token registry
    // are read first): an invoice below the deposit minimum could never be paid.
    Invoices.ledgerInvoiceMinimumProblem(cfg.ledgerCode, cfg.label, tokenKey, symbol, decimals, askedRaw)?.let {
        throw VarnirException(VarnirErrorCode.VALIDATION, it)
    }
    val ask = Ask(
        contract, cfg, tokenKey, decimals, askedRaw, expires, onAmountTaken, fixedExpireAt, name, description,
        reference, callbackUrl,
    )
    // A tenancy member's invoice carries the tenancy's fees. Read just before signing: without a token now (before
    // a wallet is claimed); with a token only after the retry scan missed, so a first call's invoice is found
    // whatever the tenancy's rule says now (nothing is signed on the lookup-only path).
    if (fixedExpireAt == null) ask.tenancy = memberTenancy(cfg, tokenKey, invoiceNowMs() + Transactions.LEDGER_TX_TTL_MS)

    // Wallets to try, in order: the named one, or the account's own on this chain, or (none usable) one claimed.
    // Reading the wallet is what lets the amount be clash-free before anything is signed; the ledger re-checks it
    // all.
    val claimedIds = mutableListOf<String>()
    fun claimWallet(): VarnirWallet {
        val claimedWallet = createWallet(cfg.alias, keyMethod)
        claimedIds.add(claimedWallet.id)
        return claimedWallet
    }

    try {
        var claimed = false
        var queue: List<Candidate>
        if (explicit != null) {
            queue = listOf(Candidate(null, explicit))
        } else if (newWallet) {
            queue = listOf(Candidate(null, invoiceWalletView(claimWallet(), cfg, claimed = true)))
            claimed = true
        } else {
            // Listed only: each wallet's ledger state is read when it is tried.
            queue = listWallets()
                .filter { it.chain == cfg.alias && it.keyMethod == keyMethod }
                .map { Candidate(it, null, cfg) }
            if (queue.isEmpty() && fixedExpireAt != null) throw noUsableWallet(null)
        }

        if (fixedExpireAt != null) {
            // A retry (fixedExpireAt is the retry token): before anything is signed, look for this call's own
            // earlier create on EVERY candidate wallet, lazily, stopping at the first hit.
            var reused: String? = null
            for (candidate in queue) {
                val view = candidate.view(this)
                // No state at all, whether the read failed or the nodes agree the wallet is not there (it may be
                // a wallet the first call just claimed, not visible yet): never skipped, since signing on another
                // wallet could duplicate the first call's invoice. Only a wallet whose state IS known and is not
                // this identity's (or the listing's) is skipped.
                val state = view.state ?: throw VarnirException(
                    VarnirErrorCode.OUTCOME_UNKNOWN,
                    "A retry could not see wallet ${view.id} on the ledger nodes (" +
                        "${view.why.ifEmpty { view.rejected ?: "no answer" }}) to tell whether the first call's " +
                        "invoice exists. Nothing was signed; try again, or pass walletId (the wallet the first call used).",
                )
                if (view.rejected != null) continue
                val (hit, clash) = priorInvoice(state, view.id, ask, preSign = true)
                if (clash != null && reused == null) reused = clash
                if (hit != null) {
                    return finishInvoice(hit.invoiceId, hit.umid, view, ask, hit.amount, hit.amount != askedRaw)
                }
            }
            if (reused != null) {
                // Nothing acceptable on ANY wallet, and an invoice of this identity with this token's expiry at
                // an amount that cannot be this request's: the token is another request's. Pre-sign only, so
                // nothing was signed.
                throw VarnirException(
                    VarnirErrorCode.VALIDATION,
                    "This fixedExpireAt is already used by another invoice request ($reused, not $askedRaw). " +
                        "A retry token must be unique per logical request: use a new one (add random " +
                        "milliseconds, never a bare timestamp). Nothing was signed.",
                )
            }
        }
        if (lookupOnly) {
            val safeAt = fixedExpireAt!! + LATE_COMMIT_WINDOW_MS + CLOCK_SKEW_MARGIN_MS
            if (invoiceNowMs() >= safeAt) {
                throw VarnirException(
                    VarnirErrorCode.NOT_FOUND,
                    "No OPEN invoice exists under this retry token. The invoice may never have been created, or it " +
                        "may have been created and since paid, cancelled or expired, which the open-invoice index " +
                        "cannot show. Check listInvoices (and your payments) before creating another with a new " +
                        "fixedExpireAt. Nothing was signed.",
                )
            }
            throw VarnirException(
                VarnirErrorCode.OUTCOME_UNKNOWN,
                "No open invoice was found under this retry token. It passed less than 25 minutes ago, so a " +
                    "node that timed out may still commit it, and the invoice may also have been created and " +
                    "since paid, cancelled or expired, which the open-invoice index cannot show. Nothing was " +
                    "signed. Look again with the same fixedExpireAt after $safeAt (ms since the epoch), then " +
                    "check listInvoices (and your payments) before creating another.",
            )
        }
        if (fixedExpireAt != null) ask.tenancy = memberTenancy(cfg, tokenKey, fixedExpireAt)
        var last: VarnirException? = null
        var anyUnreadable = false
        var unreadableWhy = ""
        while (true) {
            for (candidate in queue) {
                val view = candidate.view(this)
                if (view.unreadable) {
                    anyUnreadable = true
                    unreadableWhy = view.why
                }
                val problem = view.rejected
                    ?: if (view.state == null) "its ledger state could not be read" else invoiceWalletProblem(view.state, ask.tenancy?.id)
                if (problem != null) {
                    last = VarnirException(
                        VarnirErrorCode.CONTRACT_REJECTED, "wallet ${view.id} cannot take an invoice: $problem",
                    )
                    continue
                }
                try {
                    return createInvoiceOn(view, ask)
                } catch (skip: TryNextWallet) {
                    last = skip.error
                }
            }
            if (explicit != null || claimed) {
                throw last ?: VarnirException(VarnirErrorCode.CONTRACT_REJECTED, "no wallet could take the invoice.")
            }
            if (anyUnreadable) {
                // A transient read outage is not "unusable": claiming now would burn the plan's wallet allowance.
                // Claim only when every candidate was read and found unusable.
                throw VarnirException(
                    VarnirErrorCode.NODE_UNREACHABLE,
                    "A wallet of this account could not be read from the ledger nodes " +
                        "(${unreadableWhy.ifEmpty { "no answer" }}), so no wallet was claimed. " +
                        "${signedNote(ask)} Try again.",
                )
            }
            // A retry never claims: the first call may have claimed a wallet the (asynchronous) wallet list does
            // not show yet.
            if (fixedExpireAt != null) throw noUsableWallet(ask)
            // Every wallet of the account on this chain is full or unusable: one fresh address, then it is a
            // wallet like the others.
            queue = listOf(Candidate(null, invoiceWalletView(claimWallet(), cfg, claimed = true, ask = ask)))
            claimed = true
        }
    } catch (e: VarnirException) {
        if (claimedIds.isNotEmpty()) {
            // This call claimed a wallet: say which, so the caller can look at it (and pass it as walletId).
            if (e.walletId == null) e.walletId = claimedIds.last()
            // The same call again would claim another.
            e.repeatSafe(false)
        }
        // The retry token makes the same call safe to repeat: it finds the first call's invoice, and never claims again.
        if (ask.fixedExpireAt != null) e.repeatSafe(true)
        throw e
    } catch (e: InterruptedException) {
        throw claimedIds.lastOrNull()?.let { interruptedAfterClaim(it, e) } ?: e
    }
}

/**
 * The old form, `createInvoice(walletIds, ...)`, is now [createScannerInvoice]: `createInvoice` makes the
 * invoice on the ledger, for one wallet in one asset.
 */
@Deprecated(
    "createInvoice now creates the invoice on the ledger: use createInvoice(name, amount, chain = ...) or " +
        "createScannerInvoice(walletIds, ...) for the old scanner-only path.",
    ReplaceWith("createScannerInvoice(walletIds, name, amount, currency, description, reference, callbackUrl)"),
    level = DeprecationLevel.ERROR,
)
@JvmOverloads
fun VarnirClient.createInvoice(
    walletIds: List<String>,
    name: String,
    amount: String,
    currency: String = "native",
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
): Nothing {
    invoicesContract()
    throw oldInvoiceForm()
}

/** The old form, `createInvoice(newWallets, ...)`: see [createScannerInvoice]. */
@Deprecated(
    "createInvoice now creates the invoice on the ledger: use createInvoice(name, amount, chain = ...) or " +
        "createScannerInvoice(newWallets, ...) for the old scanner-only path.",
    ReplaceWith("createScannerInvoice(newWallets, name, amount, currency, description, reference, callbackUrl)"),
    level = DeprecationLevel.ERROR,
)
@JvmOverloads
fun VarnirClient.createInvoice(
    newWallets: NewInvoiceWallets,
    name: String,
    amount: String,
    currency: String = "native",
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
): Nothing {
    invoicesContract()
    throw oldInvoiceForm()
}

private fun oldInvoiceForm() = VarnirException(
    VarnirErrorCode.VALIDATION,
    "createInvoice now creates the invoice on the ledger, for one wallet in one asset " +
        "(chain = ..., walletId = ..., newWallet = ...). The old walletIds / newWallets form is createScannerInvoice.",
)

/**
 * Save the scanner's display copy of a ledger invoice this identity created.
 *
 * `POST /api/invoices` with `ledgerInvoiceId`: the scanner reads the invoice from the ledger, proves it was made
 * by `Varnir.Invoices` `create`, and keeps the name, description, reference and webhook URL (which the ledger
 * does not hold) beside it. The amount, asset, wallet and expiry are the ledger's, never this request's. Retried
 * while the scanner has not yet seen a just-created invoice. Safe to call again after a refusal (a reference
 * already in use, a bad callback URL).
 */
@JvmOverloads
fun VarnirClient.registerInvoice(
    invoiceId: String,
    name: String,
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
): VarnirInvoiceRegistration {
    val body = jsonBody(
        "owner" to identity,
        "ledgerInvoiceId" to invoiceId,
        "name" to name,
        "description" to description,
        "reference" to reference,
        "callbackUrl" to callbackUrl,
    )
    var attempt = 0
    while (true) {
        try {
            // Re-signed on every attempt: the signature covers a timestamp.
            val response = apiSigned("POST", "/api/invoices", "POST /api/invoices", body)
            return VarnirInvoiceRegistration(Json.str(response, "id"), Json.str(response, "url"))
        } catch (e: VarnirException) {
            if (attempt >= REGISTER_RETRIES || !REGISTER_LAG.containsMatchIn(e.message ?: "")) throw e
            attempt++
            Thread.sleep(invoiceRegisterRetryDelayMs)
        }
    }
}

/**
 * Cancel an open ledger invoice this identity created (`Varnir.Invoices` `cancel`).
 *
 * Reads the invoice from the ledger for its wallet, builds and signs the `cancel` locally and sends it. The
 * amount is free again at once. A refusal that follows a node that timed out re-reads the invoice: cancelled by
 * us means done ([VarnirInvoiceCancel]), anything else is `OUTCOME_UNKNOWN`. The scanner's display copy follows
 * from the ledger's `invoice-cancelled` event; nothing is sent to the scanner. Throws `NOT_FOUND` (no such
 * invoice), `NOT_OWNER` (another identity made it) or `ALREADY_SETTLED` (it is paid, cancelled or expired
 * already).
 */
@JvmOverloads
fun VarnirClient.cancelInvoice(invoiceId: String, fixedExpireAt: Long? = null): VarnirInvoiceCancel {
    requireNodes()
    val contract = invoicesContract()
    if (!HEX64.matches(invoiceId)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "cancelInvoice: the invoice id is 64 hex characters.")
    }
    val read = invoiceRead(listOf(invoiceId)).getValue(invoiceId)
    val doc = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(VarnirErrorCode.NOT_FOUND, "invoice $invoiceId is not on the ledger (${read.why}).")
        } else {
            // A failed read is never "not found": the invoice may be open and payable.
            VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "invoice $invoiceId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}). " +
                    "Nothing was signed. Try again.",
            )
        }
    )
    if (strictString(doc, "kind") != "varnir.invoice") {
        throw VarnirException(VarnirErrorCode.NOT_FOUND, "$invoiceId is not an invoice.")
    }
    if (strictString(doc, "creator") != identity) {
        throw VarnirException(VarnirErrorCode.NOT_OWNER, "only the identity that created an invoice may cancel it.")
    }
    if (strictString(doc, "state") != "open") {
        throw VarnirException(
            VarnirErrorCode.ALREADY_SETTLED, "this invoice is ${Json.text(doc.get("state"))}, not open.",
        )
    }
    val wallet = strictString(doc, "wallet")
    if (wallet == null || !HEX64.matches(wallet)) {
        throw VarnirException(VarnirErrorCode.NOT_FOUND, "the invoice names no wallet.")
    }
    val tx = Invoices.cancelTx(contract, identity, invoiceId, wallet, config.namespace, fixedExpireAt)
    val response = try {
        submit(tx, identity)
    } catch (e: VarnirException) {
        if (!afterTransportFailure(e)) throw e
        val fresh = invoiceRead(listOf(invoiceId)).getValue(invoiceId).doc
        if (fresh != null && strictString(fresh, "state") == "cancelled" && strictString(fresh, "creator") == identity) {
            return VarnirInvoiceCancel(invoiceId, strictString(fresh, "closedUmid"))
        }
        val state = if (fresh != null) strictString(fresh, "state") else null
        if (state == "paid" || state == "expired" || state == "cancelled") {
            throw VarnirException(VarnirErrorCode.ALREADY_SETTLED, "this invoice is $state, not open.", cause = e)
        }
        throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "A cancel may have committed: a node did not answer and the next refused it. " +
                "Read the invoice before trying again. The ledger said: " + (e.message ?: ""),
            cause = e,
        )
    }
    return VarnirInvoiceCancel(invoiceId, Json.str(response, "\$umid"))
}

/**
 * Pays an open ledger invoice, hub or tenancy, from this identity's balance (Varnir.CryptoTransfer `payinvoice`): one
 * transaction, no L1 transfer. Everything signed is read from agreed ledger nodes first and refused before signing
 * when it cannot be paid: `NOT_FOUND`, `ALREADY_SETTLED` (not open, expired, or already paid), `VALIDATION` (own
 * invoice, a held payment already reserves it), `INSUFFICIENT_BALANCE` (below the amount, plus the payer's own tenancy
 * fee when tagged).
 *
 * A tenancy invoice names its creator's shard (`$o.invoiceTenant`, worked out as the ledger proves it) and is refused
 * with the retryable `NODE_UNREACHABLE` when that shard cannot be worked out now or the tenancy cannot price the
 * payment (an unusable fee config copy, or no `invoice.service` credit price).
 *
 * A tenancy MEMBER always pays tagged (decisions 2026-11-29 Q1, Q2): automatically for a member of the invoice's own
 * tenancy, otherwise only with [tenantId] naming its tenancy (`VALIDATION` without it). A tenancy that signs every
 * transfer itself (signing live) is `TENANT_NEEDS_GATEWAY` (Q5); a revoked membership of a named tenancy is
 * `TENANT_NOT_MEMBER` (no membership lease). A payment that names a tenancy and would need a co-signer's or
 * the treasury's approval, or a tagged one from a key with a spending policy, is `VALIDATION` (Q4), except (M-B) a
 * member's TAGGED payment once tag-free tenancy fees are on ([VarnirClient.readTagFreeFeesOn], read fresh just before
 * signing; any failure reads OFF): the ledger then enforces the policy, and one that needs approval is raised as a
 * proposal with the payer's tenancy fee held in escrow (`proposal.tenantFee`; [confirmTransfer] confirms it). An
 * untagged payment of a tenancy invoice that needs approval is refused either way. [asMember]
 * `REFUSE` is for a surface that cannot name a tenancy.
 *
 * The ledger switch `payInvoice.enabled` is off until it is switched on: the ledger refuses until then (not yet
 * proven live). A lost reply re-reads the invoice: paid by this identity is `ALREADY_SETTLED`, anything else
 * `OUTCOME_UNKNOWN`. [VarnirClient.send] never routes here.
 */
@JvmOverloads
fun VarnirClient.payInvoice(
    invoiceId: String,
    fixedExpireAt: Long? = null,
    tenantId: String? = null,
    asMember: PayInvoiceAsMember = PayInvoiceAsMember.ALLOW,
): VarnirInvoicePayment {
    requireNodes()
    if (!HEX64.matches(invoiceId)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "payInvoice: the invoice id is 64 hex characters.")
    }
    if (tenantId != null && !HEX64.matches(tenantId)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "payInvoice: tenantId is the tenancy master's 64-hex stream id.")
    }
    val reads = invoiceRead(listOf(invoiceId, identity))
    val read = reads.getValue(invoiceId)
    val doc = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(VarnirErrorCode.NOT_FOUND, "invoice $invoiceId is not on the ledger (${read.why}).")
        } else {
            VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "invoice $invoiceId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}). " +
                    "Nothing was signed. Try again.",
            )
        }
    )
    val now = invoiceNowMs()
    val check = Invoices.payInvoiceDocProblem(invoiceId, identity, doc, now, tenancy = true)
    check.refusal?.let { throw VarnirException(it.code, it.message) }
    val fields = check.fields!!
    // The wallet's index must list this invoice, unreserved: otherwise the ledger refuses (a held payment is in flight).
    val walletDoc = invoiceRead(listOf(fields.wallet)).getValue(fields.wallet).doc
    val payerDoc = reads.getValue(identity).doc
    Invoices.payInvoiceFundsProblem(invoiceId, fields, walletDoc, payerDoc)
        ?.let { throw VarnirException(it.code, it.message) }
    val expire = fixedExpireAt ?: (now + Transactions.LEDGER_TX_TTL_MS)

    // The payer's tenancy (Q1, Q2): a member always pays tagged. `at`: the latest the payment can reach the ledger.
    val at = maxOf(now, expire)
    if (asMember == PayInvoiceAsMember.REFUSE) {
        Invoices.payInvoiceMemberHereProblem(payerDoc, at)?.let { throw VarnirException(it.code, it.message) }
    }
    var who = Invoices.payInvoicePayerTenancy(doc, identity, payerDoc, at, tenantId)
    if (who.lookup != null) {
        val r = invoiceRead(listOf(who.lookup!!)).getValue(who.lookup!!)
        if (r.doc == null && !absent(r.why)) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "The tenancy ${who.lookup} this identity's membership record names could not be read from the ledger " +
                    "nodes (${r.why.ifEmpty { "no answer" }}). Nothing was signed. Try again.",
            )
        }
        who = Invoices.payInvoicePayerTenancy(doc, identity, payerDoc, at, tenantId, recordMasterGiven = true, recordMaster = r.doc)
    }
    who.error?.let { throw VarnirException(it.code, it.message) }
    var memberMaster: GsonObject? = null
    var memberParent: GsonObject? = null
    val memberId: String? = who.tenantId
    var member = false
    if (memberId != null) {
        val master = tenancyMaster(memberId)
        val tm = payerDoc?.get("tm")?.takeIf { it.isJsonObject }?.asJsonObject
        val revokedBefore = Invoices.integerOf(master.get("revokedBefore")) ?: BigInteger.ZERO
        val issued = tm?.let { Invoices.integerOf(it.get("issued")) }
        // A member of the invoice's own tenancy whose record that tenancy has revoked is no member: it pays untagged.
        // A named tenancy is checked in full when the payment is built (TENANT_NOT_MEMBER).
        if (who.named || (issued != null && issued > revokedBefore)) {
            if (truthy(master.get("suspended"))) {
                throw VarnirException(VarnirErrorCode.CONTRACT_REJECTED, Invoices.payInvoiceSuspendedMessage(memberId))
            }
            val mode = try {
                TenantTag.signingMode(master)
            } catch (e: IllegalArgumentException) {
                throw VarnirException(VarnirErrorCode.VALIDATION, "${e.message}. Nothing was signed.", cause = e)
            }
            if (mode != "membership") {
                throw VarnirException(
                    VarnirErrorCode.TENANT_NEEDS_GATEWAY,
                    "This identity belongs to tenancy $memberId, which signs every transfer itself (signing live): a " +
                        "tagged invoice payment needs that tenancy's own signature, and its gateway cannot pay " +
                        "invoices, so this invoice cannot be paid from the balance. Pay its address on L1. " +
                        "Nothing was signed.",
                )
            }
            member = true
            memberMaster = master
            val parentId = strictString(master, "parentId")
            if (parentId != null) memberParent = tenancyMaster(parentId)
        }
    }

    // The invoice's tenancy: the creator's shard, and whether the ledger can price the payment now.
    var invoiceTenant: String? = null
    var invoiceFamily: String? = null
    if (fields.kind == PayInvoiceKind.TENANCY) {
        val shard = invoiceShard(fields.tenantId!!, fields.creator)
        InvoiceTenancy.unpriceable(shard.state, fields.tenantId, at)?.let { why ->
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "The invoice's tenancy cannot price this payment now ($why): the ledger would refuse it, and a ledger " +
                    "payment cannot wait. Retry after the tenancy's next sync, or pay the invoice's address on L1. " +
                    "Nothing was signed.",
            )
        }
        invoiceTenant = shard.id
        // A tenancy's family root enters it: a sub-tenancy's copy names its parent.
        val parentId = shard.state.get("copy")?.takeIf { it.isJsonObject }?.asJsonObject?.let { strictString(it, "parentId") }
        invoiceFamily = if (parentId != null && HEX64.matches(parentId)) parentId else fields.tenantId
    }

    // Q4: a payment that names a tenancy is never raised for approval.
    if (member || fields.kind == PayInvoiceKind.TENANCY) {
        requireKey("payInvoice")
        val key = try {
            val ownWire = Keys.onWirePublicKey(ownKeyPair()!!.publicKey)
            listLedgerKeys().firstOrNull { Keys.samePublicKey(it.publicKey, ownWire) }
                ?.let { PayInvoiceKey(it.stake, keyHashHex(ownWire), it.policy) }
        } catch (e: VarnirException) {
            throw VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "This key's authority on the identity could not be read, so whether the payment needs approval is " +
                    "unknown. Nothing was signed. Try again.",
                cause = e,
            )
        }
        val tenancyInvoice = fields.kind == PayInvoiceKind.TENANCY
        var approval = Invoices.payInvoiceApprovalProblem(
            payerDoc, key, fields.network, fields.token, fields.amount, member, tenancyInvoice,
        )
        // M-B: a member's tagged payment the switch-off rule refuses is checked again once the switch reads on (fresh,
        // just before signing; any failure reads off and keeps the refusal). The owner key's direct payment is never
        // refused here, so it never reads the switch.
        if (approval != null && member && key != null) {
            val on = try {
                readTagFreeFeesOn(fresh = true)
            } catch (_: Exception) {
                false
            }
            if (on) {
                approval = Invoices.payInvoiceApprovalProblem(
                    payerDoc, key, fields.network, fields.token, fields.amount, true, tenancyInvoice, tagFreeOn = true,
                )
            }
        }
        approval?.let { throw VarnirException(it.code, it.message) }
    }

    val contract = config.contractRef("cryptoTransfer")
    val tx: JsonObject
    var payerFee = "0"
    var payerShard: String? = null
    var entryLabel: String? = invoiceFamily
    if (member) {
        val built = Invoices.memberPayTx(
            contract, identity, invoiceId, fields.wallet, fields.creator, fields.network, fields.token, fields.amount,
            memberId!!, memberMaster, payerDoc, expire, memberParent, config.namespace, now, invoiceTenant,
        )
        tx = built.tx
        payerFee = built.quote.fee
        payerShard = built.shardId
        // Routed by the payer's tenancy family: the tag writes its shard (the invoice's shard may be another family's).
        entryLabel = built.entryLabel
        Invoices.payInvoiceFundsProblem(invoiceId, fields, walletDoc, payerDoc, payerFee)
            ?.let { throw VarnirException(it.code, it.message) }
    } else {
        tx = Invoices.payTx(
            contract, identity, invoiceId, fields.wallet, fields.creator,
            fields.network, fields.token, fields.amount, config.namespace, expire, invoiceTenant,
        )
    }
    val serviceFee = if (fields.kind == PayInvoiceKind.TENANCY) Invoices.invoiceServiceFee(fields.fees, fields.amount) else "0"
    val response = try {
        submit(tx, identity, entryLabel = entryLabel)
    } catch (e: VarnirException) {
        if (!afterTransportFailure(e)) throw e
        val fresh = invoiceRead(listOf(invoiceId)).getValue(invoiceId).doc
        if (fresh != null && strictString(fresh, "state") == "paid" && strictString(fresh, "paidBy") == identity) {
            throw VarnirException(VarnirErrorCode.ALREADY_SETTLED, "this invoice was paid by this identity.", cause = e)
        }
        throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "A payment may have committed: a node did not answer and the next refused it. " +
                "Read the invoice before paying again. The ledger said: " + (e.message ?: ""),
            cause = e,
        )
    }
    if (Json.str(response, "\$umid").isNullOrEmpty()) {
        throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "The ledger accepted the payment but returned no transaction id to track it by.",
        )
    }
    val sent = readSendResponse(response, "l2")
    sent.hold?.let { rememberHold(sent.umid, it) }
    return VarnirInvoicePayment(
        invoiceId = invoiceId,
        umid = sent.umid,
        held = sent.hold != null,
        holdId = sent.hold?.id,
        holdUntil = sent.hold?.until,
        proposal = sent.proposal,
        serviceFee = serviceFee,
        payerFee = payerFee,
        shardIds = buildMap {
            invoiceTenant?.let { put("invoice", it) }
            payerShard?.let { put("payer", it) }
        },
    )
}

/**
 * The `$o.invoiceTenant` a confirm of a `payinvoice` proposal must name (Varnir.CryptoTransfer re-runs every invoice
 * check at the confirm): the invoice creator's shard of its tenancy, worked out now from the agreed read, as
 * [payInvoice] works it out; null for a hub invoice, and for a malformed tenancy one. The proposal does not record it:
 * a reshard since the raise moves it. Nothing is signed; a read that fails is the retryable `NODE_UNREACHABLE`.
 */
internal fun VarnirClient.confirmInvoiceTenant(invoiceId: String?): String? {
    if (invoiceId == null || !HEX64.matches(invoiceId)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "confirmTransfer: the proposal records no valid invoice id.")
    }
    requireNodes()
    val read = invoiceRead(listOf(invoiceId)).getValue(invoiceId)
    val doc = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(VarnirErrorCode.NOT_FOUND, "invoice $invoiceId is not on the ledger (${read.why}). Nothing was signed.")
        } else {
            VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "invoice $invoiceId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}). " +
                    "Nothing was signed. Try again.",
            )
        }
    )
    if (InvoiceTenancy.tenancyOf(doc) != PayInvoiceKind.TENANCY) return null
    val creator = strictString(doc, "creator")
    if (creator == null || !HEX64.matches(creator)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "the invoice names no creator. Nothing was signed.")
    }
    return invoiceShard(strictString(doc, "tenantId")!!, creator).id
}

/** A tenancy master read with the agreed invoice read; nothing is signed when it fails. */
private fun VarnirClient.tenancyMaster(tenantId: String): GsonObject {
    val read = invoiceRead(listOf(tenantId)).getValue(tenantId)
    val master = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "The tenancy $tenantId is not on the ledger nodes (${read.why}). Nothing was signed.",
            )
        } else {
            VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "The tenancy $tenantId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}). " +
                    "Nothing was signed. Try again.",
            )
        }
    )
    if (strictString(master, "kind") != "varnir.tenant" || strictString(master, "tenantId") != tenantId) {
        throw VarnirException(VarnirErrorCode.TENANT_READ_FAILED, "$tenantId is not a tenancy stream. Nothing was signed.")
    }
    return master
}

/**
 * The invoice creator's shard of [tenantId] ([InvoiceTenancy.creatorShard] over agreed reads). A stream no agreeing
 * nodes could read, or shard copies that do not settle on one shard (a reshard in flight), is the retryable
 * `NODE_UNREACHABLE`.
 */
private fun VarnirClient.invoiceShard(tenantId: String, creator: String): InvoiceShard {
    var unreadable: String? = null
    return try {
        InvoiceTenancy.creatorShard(tenantId, creator) { id ->
            val r = invoiceRead(listOf(id)).getValue(id)
            if (r.doc == null && !absent(r.why)) unreadable = r.why.ifEmpty { "no answer" }
            r.doc
        }
    } catch (e: RuntimeException) {
        val why = unreadable?.let { "a stream could not be read from the ledger nodes: $it" } ?: (e.message ?: e.toString())
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "The invoice's tenancy shard for its creator could not be worked out ($why), so the payment cannot name it. " +
                "Nothing was signed. Retry later, or pay the invoice's address on L1.",
            cause = e,
        )
    }
}

// -- helpers for the ledger invoice ----------------------------------------------------------------------------

private fun afterTransportFailure(e: VarnirException): Boolean =
    e is LedgerRejectionException && e.afterTransportFailure

/** A string field, only when the JSON value really is a string (a number or boolean is not one). */
private fun strictString(doc: GsonObject, name: String): String? {
    val value = doc.get(name)
    return if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
}

/** Python truthiness of a JSON value: null, false, 0, "" and empty containers are false. */
private fun truthy(value: JsonElement?): Boolean = when {
    value == null || value.isJsonNull -> false
    value.isJsonPrimitive -> {
        val p = value.asJsonPrimitive
        when {
            p.isBoolean -> p.asBoolean
            p.isString -> p.asString.isNotEmpty()
            else -> p.asBigDecimal.signum() != 0
        }
    }
    value.isJsonArray -> value.asJsonArray.size() > 0
    else -> value.asJsonObject.size() > 0
}

/** The invoices contract id of the known testnet: the one network where a single node may answer an invoice read. */
private val TESTNET_INVOICES_CONTRACT: String? = VarnirNetworks.get().contracts["invoices"]

/**
 * How many agreeing nodes an invoice read needs: the client's own `nodeReadQuorum` only when the configured
 * invoices contract is the known testnet's or [VarnirClient.allowSingleNodeInvoiceReads] is set, else at least 2.
 * An explicit signal, never the config's name (a mislabelled or repointed config would keep quorum 1).
 */
internal fun VarnirClient.invoiceQuorum(): Int =
    if (config.contracts["invoices"] == TESTNET_INVOICES_CONTRACT || allowSingleNodeInvoiceReads) {
        nodeReadQuorum
    } else {
        maxOf(nodeReadQuorum, 2)
    }

/** Up front: nodes are configured, and at least as many as the agreement the invoice reads need. */
private fun VarnirClient.requireNodes() {
    val have = config.ledgerNodes.size
    if (have == 0) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "This network config has no ledger nodes, so an invoice cannot be read from or sent to the ledger.",
        )
    }
    val need = invoiceQuorum()
    if (have < need) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "Invoice reads need $need agreeing ledger nodes (outside the known testnet at least 2, or " +
                "nodeReadQuorum if higher; allowSingleNodeInvoiceReads is only for a private dev/test ledger), " +
                "but this config lists $have. Give at least $need ledger nodes. Nothing was signed.",
        )
    }
}

/**
 * The ledger read behind the pay-to address, the amount recompute, the token registry and the retry lookups. Its
 * strength is [invoiceQuorum] nodes agreeing: `nodeReadQuorum` (default ONE node) on the known testnet or with
 * `allowSingleNodeInvoiceReads`, else at least 2. The gateway fallback is NEVER used here (a gateway must not be
 * able to name the address a customer pays, or the decimals an amount is signed at).
 */
internal fun VarnirClient.invoiceRead(ids: List<String>): Map<String, VarnirClient.AgreedStream> =
    readAgreedStreams(ids, invoiceQuorum(), gatewayFallback = false)

/** Only an ABSENCE the read nodes agree on says "not found on ..."; any other no-answer is a failed read. */
private fun absent(why: String) = why.startsWith("not found on")

private fun VarnirClient.invoicesContract(): String =
    config.contracts["invoices"]?.takeIf { it.isNotEmpty() } ?: throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "Invoices are not on the ledger on this network (config.contracts has no 'invoices'). Pass " +
            "config.contracts + (\"invoices\" to <Varnir.Invoices id>) when the scanner has it switched on, " +
            "or use createScannerInvoice() where it has not.",
    )

/**
 * A token call never claims a wallet. Not an unknown outcome (a retry would loop for ever): the caller must claim
 * one, or name the one the failed first call claimed ([VarnirException.walletId]).
 */
private fun noUsableWallet(ask: Ask?) = VarnirException(
    VarnirErrorCode.VALIDATION,
    "no usable wallet: claim one with createWallet() and pass walletId (a call with fixedExpireAt never claims a " +
        "wallet, as the first call may have claimed one the wallet list does not show yet: its failure carried " +
        "it as walletId). ${signedNote(ask)}",
)

/**
 * The invoice's expiry. [lookupOnly] (a retry token already in the past) derives the SAME expiry the first call
 * signed, even one that is now behind us (a short `expiresIn`): nothing is signed on that path, so only the lookup
 * needs it, and a short-lived invoice must not turn a lookup into a VALIDATION error.
 */
private fun invoiceExpiry(now: Long, base: Long, expiresAt: Long?, expiresIn: Long?, lookupOnly: Boolean = false): Long {
    if (expiresAt != null && expiresIn != null) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "Give either expiresAt or expiresIn, not both.")
    }
    val expires = when {
        expiresAt != null -> BigInteger.valueOf(expiresAt)
        expiresIn != null -> BigInteger.valueOf(base).add(BigInteger.valueOf(expiresIn).multiply(BigInteger.valueOf(1000)))
        else -> BigInteger.valueOf(base).add(BigInteger.valueOf(Invoices.DEFAULT_TTL_MS))
    }
    if (!lookupOnly && expires <= BigInteger.valueOf(now)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "The invoice's expiry must be a time (ms) after now.")
    }
    if (expires > BigInteger.valueOf(now).add(BigInteger.valueOf(90 * DAY_MS))) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION, "An invoice may stay open at most 90 days on any ledger (30 by default).",
        )
    }
    return expires.toLong()
}

/**
 * The token key, its decimals and its symbol (the registry's; the chain's native symbol for native) for [currency]: `native`, an address or a symbol. A token comes from the
 * on-ledger registry read with the agreed invoice read (never the gateway's token endpoints): the address and
 * decimals are signed into the invoice, so a lying or stale gateway must not be able to choose them.
 */
private fun VarnirClient.invoiceAsset(cfg: Networks.ChainConfig, currency: String): Triple<String, Int, String> {
    val text = if (currency.isEmpty()) "native" else currency.trim()
    if (text.lowercase() == "native" || text.lowercase() == "#native") {
        return Triple(NATIVE_TOKEN_KEY, cfg.nativeDecimals, cfg.nativeSymbol)
    }
    val isAddress = TOKEN_ADDRESS.matches(text)
    val normalised = if (isAddress && text.startsWith("T")) {
        // The registry keys a Tron token by its hex address without the 41 prefix, not base58.
        // Decoded only on a Tron chain: elsewhere a T... string would alias an EVM token's bytes.
        if (Networks.registryEntry(cfg.ledgerCode)?.get("family")?.asString != "tron") {
            throw VarnirException(VarnirErrorCode.VALIDATION, "a Tron address is not a token on ${cfg.alias}.")
        }
        val payload = try {
            Bitcoin.base58checkDecode(text)
        } catch (e: VarnirException) {
            ByteArray(0)
        }
        // The length check is defensive: 34 base58 characters always decode to 21 bytes.
        if (payload.size != 21 || payload[0] != 0x41.toByte()) {
            throw VarnirException(VarnirErrorCode.VALIDATION, "$currency is not a valid Tron address.")
        }
        payload.copyOfRange(1, 21).joinToString("") { "%02x".format(it) }
    } else {
        normaliseTokenAddress(text)
    }
    val key = Networks.toRegistryNetworkKey(cfg.ledgerCode)
    val onChain = invoiceRegistry().filter { Networks.toRegistryNetworkKey(it.network) == key }
    val token: VarnirToken
    if (isAddress) {
        val found = onChain.filter { it.address.equals(normalised, ignoreCase = true) }
        if (found.size > 1) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "$currency is listed more than once in the token registry for ${cfg.alias}: refusing to guess.",
            )
        }
        token = found.firstOrNull()?.takeIf { it.enabled != false }
            ?: throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "$currency is " + (if (found.isNotEmpty()) "disabled" else "not") + " in the token registry for " +
                    "${cfg.alias}, so an invoice cannot be asked in it. See listTokens().",
            )
    } else {
        val named = onChain.filter { (it.symbol ?: "").lowercase() == text.lowercase() }
        val live = named.filter { it.enabled != false }
        if (live.size != 1) {
            throw VarnirException(
                VarnirErrorCode.VALIDATION,
                "'$currency' is " +
                    (if (live.size > 1) "ambiguous" else if (named.isNotEmpty()) "disabled" else "not a token") +
                    " on ${cfg.alias}: give its address (listTokens() shows them).",
            )
        }
        token = live[0]
    }
    val decimals = token.decimals
    if (decimals == null || decimals !in 0..36) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "${token.address} has no usable decimals (0 to 36) in the token registry for ${cfg.alias}, so an " +
                "amount cannot be scaled safely. See listTokens().",
        )
    }
    return Triple(token.address, decimals, token.symbol ?: token.address)
}

/**
 * The token registry as the ledger nodes agree on it (the agreed invoice read, never the gateway). Unreadable,
 * with no agreement, or not a registry: a retryable `NODE_UNREACHABLE` and nothing is signed.
 */
private fun VarnirClient.invoiceRegistry(): List<VarnirToken> {
    val id = config.tokenRegistryStream
    val read = invoiceRead(listOf(id)).getValue(id)
    val doc = read.doc
    if (doc == null || !doc.has("tokens") || !doc.get("tokens").isJsonObject) {
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "The token registry could not be read from the ledger nodes with agreement " +
                "(${read.why.ifEmpty { "it is not a registry" }}), so the asset's address and decimals cannot be " +
                "trusted. Nothing was signed. Try again.",
        )
    }
    return parseTokenRegistry(doc)
}

/** A wallet named by id, read from the ledger: it must be this identity's. */
private fun VarnirClient.invoiceWalletFromLedger(walletId: String, hasToken: Boolean): InvoiceWallet {
    if (!HEX64.matches(walletId)) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "walletId is the wallet's 64-hex stream id.")
    }
    val read = invoiceRead(listOf(walletId)).getValue(walletId)
    val doc = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(VarnirErrorCode.NOT_FOUND, "wallet $walletId is not on the ledger (${read.why}).")
        } else {
            // Only an absence the nodes agree on is NOT_FOUND. A failed read says nothing about whether an earlier
            // create committed: with the token it is OUTCOME_UNKNOWN, without it a retryable NODE_UNREACHABLE.
            VarnirException(
                if (hasToken) VarnirErrorCode.OUTCOME_UNKNOWN else VarnirErrorCode.NODE_UNREACHABLE,
                "wallet $walletId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}): " +
                    "this says nothing about whether an earlier create committed. Nothing was signed. Try again.",
            )
        }
    )
    if (strictString(doc, "owner") != identity) {
        throw VarnirException(VarnirErrorCode.NOT_OWNER, "an invoice is paid to a wallet its creator owns.")
    }
    val network = strictString(doc, "network")
    val address = strictString(doc, "address")
    if (network == null || address == null) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "$walletId is not a wallet.")
    }
    val chainAlias = Networks.chainFromLedgerCode(network)
    val symbol = if (chainAlias != null) Networks.chainConfig(chainAlias).nativeSymbol else ""
    val wallet = VarnirWallet(
        id = walletId,
        address = address,
        chain = chainAlias ?: network,
        symbol = symbol,
        keyMethod = strictString(doc, "keyMethod")?.ifEmpty { null } ?: "standard",
    )
    return InvoiceWallet(walletId, address, network, doc, wallet)
}

/**
 * A listed or claimed wallet as the LEDGER says it is. The gateway's listing (or the claim reply) only names the
 * id: the pay-to address, owner and network come from the agreed ledger document, and a wallet whose document
 * disagrees with the listing, is not this identity's or is on another chain is [InvoiceWallet.rejected] before
 * anything is signed.
 */
private fun VarnirClient.invoiceWalletView(
    wallet: VarnirWallet,
    cfg: Networks.ChainConfig,
    claimed: Boolean = false,
    ask: Ask? = null,
): InvoiceWallet {
    var read = invoiceRead(listOf(wallet.id)).getValue(wallet.id)
    if (claimed) {
        // Read until the ledger shows the assignment (no owner yet is lag, not a lie): AssignOwner returns when it
        // commits, before every node has applied it. A different owner, or an address other than the claim's, is
        // not retried.
        fun lagging(r: VarnirClient.AgreedStream) = r.doc == null || strictString(r.doc, "owner").isNullOrEmpty()
        for (delay in invoiceClaimReadDelaysMs) {
            if (!lagging(read)) break
            Thread.sleep(delay)
            read = invoiceRead(listOf(wallet.id)).getValue(wallet.id)
        }
        if (lagging(read)) {
            throw VarnirException(
                VarnirErrorCode.OUTCOME_UNKNOWN,
                "The wallet this call claimed (${wallet.id}) is not yet visible as yours on the ledger nodes. " +
                    "${signedNote(ask)} Retry with walletId set to it: never claim again.",
            )
        }
    }
    val doc = read.doc ?: return InvoiceWallet(
        wallet.id, wallet.address, wallet.chain, null, wallet,
        // An absence the nodes agree on is a wallet that does not exist (unusable); a failed read is an outage.
        rejected = if (absent(read.why)) "the ledger nodes agree it does not exist" else null,
        unreadable = !absent(read.why),
        why = read.why,
    )
    val address = strictString(doc, "address")
    val network = strictString(doc, "network")
    val reason = when {
        strictString(doc, "owner") != identity -> "the ledger says it is not this identity's wallet"
        address.isNullOrEmpty() -> "the ledger names no address for it"
        address != wallet.address -> "the listed address differs from the ledger's"
        network == null || Networks.chainFromLedgerCode(network) != cfg.alias -> "the ledger says it is not on ${cfg.alias}"
        else -> null
    }
    val fromLedger = wallet.copy(address = address ?: wallet.address, chain = cfg.alias)
    return InvoiceWallet(wallet.id, address ?: wallet.address, network ?: wallet.chain, doc, fromLedger, reason)
}

private fun chainOf(name: String): Networks.ChainConfig = try {
    Networks.chainConfig(name)
} catch (e: IllegalArgumentException) {
    throw VarnirException(VarnirErrorCode.VALIDATION, e.message ?: "unknown chain '$name'", cause = e)
}

private val BITCOIN_NETWORKS = setOf("btc", "btc-testnet4", "btc-signet", "btc-regtest")

private val SIGNING_RECORD_FIELDS = listOf(
    "signed" to "it is a signing record",
    "btc" to "it is a signing record",
    "sender" to "it is a signing record",
    "umidActual" to "it is a signing record",
    "preSignedStream" to "it is a signing record",
    "replacedBy" to "it was replaced: use its replacement",
    "retired" to "it is retired",
    "mpcFrozen" to "it is frozen",
    "mpcPurged" to "it is purged",
)

/**
 * Why Varnir.Invoices would refuse this wallet state (the cheap checks, as its walletRefusal: a field counts when
 * it is PRESENT, null included), else null. [tenantId]: the creator's tenancy on a member-signed invoice, whose own
 * deposit fee rule does not stop the wallet (another tenancy's does).
 */
private fun invoiceWalletProblem(state: GsonObject?, tenantId: String? = null): String? {
    if (state == null) return null
    if (state.has("role") && strictString(state, "role") != "deposit") return "it is not a deposit wallet"
    if (state.has("type")) return "it is not a wallet"
    val network = state.get("network")
    val networkText = if (network == null || network.isJsonNull) "" else Json.text(network)
    if (state.has("utxoBook") || networkText.lowercase() in BITCOIN_NETWORKS) {
        return "Bitcoin invoices are not paid on the ledger yet"
    }
    for ((field, why) in SIGNING_RECORD_FIELDS) if (state.has(field)) return why
    if (state.has("mpcProtocol") && !state.has("mpcCanary")) {
        val confirmed = state.get("diffConfirmed")
        val proven = confirmed != null && confirmed.isJsonObject && truthy(confirmed.asJsonObject.get("sig"))
        if (!proven) return "the Advanced wallet has no canary signature or signed proof yet"
    }
    val fee = state.get("depositFeeRule")
    if (fee != null && !fee.isJsonNull) {
        if (tenantId != null && fee.isJsonObject && strictString(fee.asJsonObject, "tenantId") == tenantId) return null
        return "it carries a tenancy's deposit fee, so only that tenancy's gateway can invoice on it"
    }
    return null
}

/**
 * Sign and send the `create` for one wallet, following the ledger's next-free-amount answers. Throws
 * [TryNextWallet] for a refusal another wallet of the account could avoid.
 */
private fun VarnirClient.createInvoiceOn(wallet: InvoiceWallet, ask: Ask): VarnirInvoice {
    var state: GsonObject? = wallet.state
    var amountRaw = ask.askedRaw
    var adjusted = false

    fun finish(invoiceId: String, umid: String?, raw: String, adj: Boolean) =
        finishInvoice(invoiceId, umid, wallet, ask, raw, adj)

    fun unknown(message: String, error: Throwable? = null): VarnirException {
        val advice = if (ask.fixedExpireAt == null) {
            "This call had no fixedExpireAt, so it cannot be retried by lookup: check listInvoices() and this " +
                "wallet's open invoices for one at this amount, and do not retry blindly (in next_free mode a " +
                "repeat makes a second invoice at the next amount). Pass fixedExpireAt from the start if you " +
                "may retry. "
        } else {
            "Call createInvoice again with the same arguments and the same fixedExpireAt to find it. "
        }
        return VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "An invoice create may have committed. Nothing was signed again. Do not create it again. $advice$message",
            cause = error,
        )
    }

    /** Our own earlier create on this wallet, from a FRESH read (null if absent); OUTCOME_UNKNOWN when unreadable. */
    fun lookupFresh(error: Throwable): Hit? {
        val fresh = invoiceRead(listOf(wallet.id)).getValue(wallet.id).doc
            ?: throw unknown("The wallet could not be read to check.", error)
        // After a submit: a mismatching entry is simply not ours, and nothing is claimed about what was signed
        // (the caller throws OUTCOME_UNKNOWN on a miss).
        return priorInvoice(fresh, wallet.id, ask, preSign = false).first
    }

    for (attempt in 0 until CREATE_ATTEMPTS) {
        val free = if (state != null) {
            Invoices.nextFreeAmount(state, ask.cfg.ledgerCode, ask.tokenKey, amountRaw, invoiceNowMs())
        } else {
            null
        }
        if (free != null) {
            if (ask.onAmountTaken != "next_free") throw amountTakenError(amountRaw, free)
            amountRaw = followable(ask, free)
            adjusted = true
        }
        val tenancy = ask.tenancy
        val tx = Invoices.createTx(
            contract = ask.contract,
            creator = identity,
            wallet = wallet.id,
            network = ask.cfg.ledgerCode,
            token = ask.tokenKey,
            amount = amountRaw,
            expires = ask.expires,
            namespace = config.namespace,
            fixedExpireAt = ask.fixedExpireAt,
            tenant = tenancy?.let { InvoiceTenant(it.id, it.version, it.shardId, it.fees, memberSigned = true) },
        )
        // The master is read with it, so a shard copy that has lapsed never holds the invoice back (as the gateway).
        if (tenancy != null) tx.put("\$r", JsonObject().put("tenant", tenancy.id))
        val (signed, entry) = signEntry(tx, identity)
        ask.signedAny = true
        val response = try {
            // A tenancy write enters at its family's node.
            sendSigned(entry, tenancy?.id)
        } catch (error: VarnirException) {
            val message = error.message ?: ""
            if (ask.fixedExpireAt == null && error.code == VarnirErrorCode.NODE_UNREACHABLE) {
                // No node answered the submit: a node may still have committed it. Without a retry token a repeat
                // cannot be matched (and in next_free mode would be a second invoice one amount up), so this is
                // never a retryable "try again".
                throw unknown("No ledger node answered the submit: $message", error)
            }
            if (afterTransportFailure(error)) {
                // ANY refusal after a node failed to answer: that node may have committed this create, and the
                // refusal may be caused by it.
                if (ask.fixedExpireAt != null) {
                    val hit = lookupFresh(error)
                    if (hit != null) return finish(hit.invoiceId, hit.umid, hit.amount, hit.amount != ask.askedRaw)
                    // These exact bytes are on the ledger: their umid names the invoice (open, or settled since).
                    if (TRANSACTION_EXISTS in message) return invoiceOfEntry(wallet, ask, signed, entry, error, ::unknown)
                }
                throw unknown("The ledger said: $message", error)
            }
            if (TRANSACTION_EXISTS in message) {
                // A clean "already on the ledger": these exact bytes (a rebuilt identical create: classical keys at
                // any build, every key at build 51103 or more) were committed before, by the first call of this
                // token. Never a plain refusal: with the token, find that invoice; without it, nothing can be
                // matched.
                if (ask.fixedExpireAt == null) throw unknown("The ledger said: $message", error)
                val hit = lookupFresh(error)
                if (hit != null) return finish(hit.invoiceId, hit.umid, hit.amount, hit.amount != ask.askedRaw)
                return invoiceOfEntry(wallet, ask, signed, entry, error, ::unknown)
            }
            // The refusal only says "taken". The number it names is NOT followed (a hostile or buggy node could name
            // any amount): the next free amount is computed here, from a fresh agreed read of the wallet.
            val taken = "INVOICE_AMOUNT_TAKEN" in message
            if (taken && ask.fixedExpireAt != null) {
                // A clean clash on a retry may be our own lost commit: check, with a fresh read, before following it.
                val hit = lookupFresh(error)
                if (hit != null) return finish(hit.invoiceId, hit.umid, hit.amount, hit.amount != ask.askedRaw)
            }
            if (taken) {
                val fresh = invoiceRead(listOf(wallet.id)).getValue(wallet.id).doc
                    ?: throw VarnirException(
                        VarnirErrorCode.CONTRACT_REJECTED,
                        "The ledger refused the amount as taken, and the wallet could not be read to compute the " +
                            "next free one. Nothing was signed again. The ledger said: $message",
                        cause = error,
                    )
                val computed = Invoices.nextFreeAmount(fresh, ask.cfg.ledgerCode, ask.tokenKey, amountRaw, invoiceNowMs())
                val free = computed ?: run {
                    // The nodes' own state shows the amount free although the ledger refused it: our read is behind
                    // that node. Do not fail for ever on it: follow the node's number ONLY if it is a sane
                    // adjustment (above the current amount, a few above the asked one, at most 30 digits).
                    val named = Errors.parseInvoiceAmountTaken(message)
                    val sane = named != null && ask.onAmountTaken == "next_free" &&
                        BigInteger(named) > BigInteger(amountRaw) && saneAdjustment(ask, named)
                    if (!sane) {
                        throw VarnirException(
                            VarnirErrorCode.CONTRACT_REJECTED,
                            "The ledger refused the amount as taken, but a fresh read of the wallet shows it free. " +
                                "Nothing was signed again; try again. The ledger said: $message",
                            cause = error,
                        )
                    }
                    named!!
                }
                if (ask.onAmountTaken != "next_free") throw amountTakenError(amountRaw, free)
                amountRaw = followable(ask, free)
                adjusted = true
                state = fresh
                continue
            }
            if ("INVOICE_WALLET_FULL" in message || "carries its tenancy's deposit fee" in message ||
                WALLET_REFUSAL.containsMatchIn(message)
            ) {
                throw TryNextWallet(error)
            }
            if ("this tenancy approves each invoice" in message || "needs a live tenancy key's signature" in message) {
                throw VarnirException(
                    VarnirErrorCode.CONTRACT_REJECTED,
                    "This identity belongs to a tenancy that does not allow member-signed invoices, so the ledger " +
                        "refused the invoice: ask the tenancy to allow member-signed invoices. The ledger said: $message",
                    cause = error,
                )
            }
            if ("belongs to a tenancy" in message) {
                // The ledger read a membership this client did not: nothing about the tenancy's rule.
                throw VarnirException(
                    VarnirErrorCode.CONTRACT_REJECTED,
                    "The ledger counts this identity as a tenancy member, so it refused the invoice: try again. " +
                        "The ledger said: $message",
                    cause = error,
                )
            }
            if ("own owner key" in message) throw VarnirException(VarnirErrorCode.NOT_OWNER, message, cause = error)
            throw error
        }
        val umid = Json.str(response, "\$umid")
        if (umid == null) {
            throw VarnirException(
                VarnirErrorCode.OUTCOME_UNKNOWN,
                "The ledger accepted the invoice create but returned no transaction id to track it by. It may " +
                    "exist: look at the wallet's open invoices before trying again.",
            )
        }
        return finish(Invoices.idOf(umid), umid, amountRaw, adjusted)
    }
    throw VarnirException(
        VarnirErrorCode.CONTRACT_REJECTED,
        "the amount was still taken after $CREATE_ATTEMPTS tries: another invoice keeps filling the free amounts " +
            "on this wallet.",
    )
}

private const val TRANSACTION_EXISTS = "Transaction Exists"

private val LEDGER_AMOUNT = Regex("[0-9]{1,40}")

/**
 * The invoice a "Transaction Exists" create made: the entry's umid (either build rule, from the exact bytes signed
 * and sent), its invoice stream read with the agreed read. Ours and open: returned (and registered). Ours and paid,
 * cancelled or expired: `ALREADY_SETTLED` with its id ([VarnirException.invoiceId]; a new invoice needs a new
 * fixedExpireAt). Anything else (absent, unreadable, not ours): `OUTCOME_UNKNOWN`.
 */
private fun VarnirClient.invoiceOfEntry(
    wallet: InvoiceWallet,
    ask: Ask,
    signed: String,
    entry: String,
    error: VarnirException,
    unknown: (String, Throwable?) -> VarnirException,
): VarnirInvoice {
    val umids = Invoices.entryUmidCandidates(signed, entry)
    val ids = umids.map { Invoices.idOf(it) }
    val reads = invoiceRead(ids)
    for ((i, invoiceId) in ids.withIndex()) {
        val doc = reads[invoiceId]?.doc ?: continue
        if (strictString(doc, "kind") != "varnir.invoice" || strictString(doc, "creator") != identity ||
            strictString(doc, "wallet") != wallet.id
        ) {
            continue
        }
        val state = strictString(doc, "state")
        val amount = strictString(doc, "amount")
        if (state == "open" && amount != null && LEDGER_AMOUNT.matches(amount)) {
            return finishInvoice(invoiceId, umids[i], wallet, ask, amount, amount != ask.askedRaw)
        }
        if (state == "paid" || state == "cancelled" || state == "expired") {
            throw VarnirException(
                VarnirErrorCode.ALREADY_SETTLED,
                "This fixedExpireAt already made invoice $invoiceId, which is $state now. The ledger refused the " +
                    "identical create again (Transaction Exists), so nothing new was committed. A new invoice for " +
                    "a new order needs a new fixedExpireAt.",
                cause = error,
            ).also { it.invoiceId = invoiceId }
        }
    }
    throw unknown(
        "The ledger said the create exists (${error.message}), but its invoice could not be read as this call's.", error,
    )
}

/**
 * The tenancy this identity's invoice belongs to, when it is a member (an unexpired `tm` record, as
 * Varnir.Invoices memberRecordOf reads it), with the terms a member-signed invoice carries; null for a hub invoice.
 * Only a tenancy in membership signing whose CURRENT invoice fee rule has `memberSigned: true` takes one: any other
 * is `VALIDATION`. Read with the agreed invoice read; nothing is signed when it fails.
 */
private fun VarnirClient.memberTenancy(cfg: Networks.ChainConfig, tokenKey: String, expireAt: Long): Tenancy? {
    val own = invoiceRead(listOf(identity)).getValue(identity)
    val ownDoc = own.doc ?: run {
        // The ledger refuses a create by an identity it does not hold anyway.
        if (absent(own.why)) return null
        throw VarnirException(
            VarnirErrorCode.NODE_UNREACHABLE,
            "This identity's own stream could not be read from the ledger nodes (${own.why.ifEmpty { "no answer" }}), " +
                "so whether it belongs to a tenancy is unknown. Nothing was signed. Try again.",
        )
    }
    val tmField = ownDoc.get("tm")
    val tm = if (tmField != null && tmField.isJsonObject) tmField.asJsonObject else return null
    // No membership lease (2026-11-30): any tm record is a membership; expires is not read.
    val now = invoiceNowMs()
    val tenantId = membershipMasterOf(tm) ?: throw VarnirException(
        VarnirErrorCode.VALIDATION,
        "This identity belongs to a tenancy (an older membership record that does not name it), so the tenancy " +
            "whose fees its invoice carries can't be found: no invoice can be created for it. Nothing was signed.",
    )
    val read = invoiceRead(listOf(tenantId)).getValue(tenantId)
    val master = read.doc ?: throw (
        if (absent(read.why)) {
            VarnirException(
                VarnirErrorCode.TENANT_READ_FAILED,
                "The tenancy $tenantId this identity belongs to is not on the ledger nodes (${read.why}). Nothing was signed.",
            )
        } else {
            VarnirException(
                VarnirErrorCode.NODE_UNREACHABLE,
                "The tenancy $tenantId could not be read from the ledger nodes (${read.why.ifEmpty { "no answer" }}). " +
                    "Nothing was signed. Try again.",
            )
        }
    )
    if (strictString(master, "kind") != "varnir.tenant" || strictString(master, "tenantId") != tenantId) {
        throw VarnirException(VarnirErrorCode.TENANT_READ_FAILED, "$tenantId is not a tenancy stream. Nothing was signed.")
    }
    if (strictString(master, "parentId") != null) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "This identity belongs to a sub-tenancy, which has no invoice fees yet (v1): no invoice can be created " +
                "for it. Nothing was signed.",
        )
    }
    if (truthy(master.get("suspended"))) {
        throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "This identity belongs to a suspended tenancy: its invoices are refused. Nothing was signed.",
        )
    }
    val mode = try {
        TenantTag.signingMode(master)
    } catch (e: IllegalArgumentException) {
        throw VarnirException(VarnirErrorCode.VALIDATION, e.message ?: "the tenant's signing mode is malformed", cause = e)
    }
    if (mode != "membership") {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "This identity belongs to tenancy $tenantId, which signs every transaction itself (signing mode " +
                "'$mode', not membership), so this tenancy does not allow member-signed invoices. Nothing was signed.",
        )
    }
    val fcField = master.get("feeConfig")
    val fc = if (fcField != null && fcField.isJsonObject) fcField.asJsonObject else null
    val rule = fc?.get("invoiceFee")?.takeIf { it.isJsonObject }?.asJsonObject
    val memberSigned = rule?.get("memberSigned")
    if (fc == null || memberSigned == null || !memberSigned.isJsonPrimitive || !memberSigned.asJsonPrimitive.isBoolean ||
        !memberSigned.asBoolean
    ) {
        throw VarnirException(
            VarnirErrorCode.VALIDATION,
            "This identity belongs to tenancy $tenantId, and this tenancy does not allow member-signed invoices: " +
                "ask the tenancy to allow them. Nothing was signed.",
        )
    }
    // The ledger checks the lease at its own clock, at most at $expire.
    TenantTag.membershipProblem(master, identity, ownDoc, maxOf(now, expireAt))?.let { throw it }
    return try {
        val version = Invoices.integerOf(fc.get("version"))
            ?.takeIf { it >= BigInteger.ZERO && it <= BigInteger.valueOf(Int.MAX_VALUE.toLong()) }?.toInt()
            ?: throw IllegalArgumentException("the tenancy's fee config version is malformed")
        val fees = Invoices.invoiceTermsFor(master, version, cfg.ledgerCode, tokenKey)
        Tenancy(tenantId, version, TenantTag.shardStreamId(tenantId, TenantTag.shardIndexFor(identity, fc)), fees)
    } catch (e: IllegalArgumentException) {
        throw VarnirException(VarnirErrorCode.VALIDATION, "${e.message}. Nothing was signed.", cause = e)
    }
}

private val MAX_SAFE_INTEGER: BigInteger = BigInteger.valueOf(9_007_199_254_740_991L)

/**
 * The hit and the conflict. The hit is the invoice THIS identity made on this wallet for this network and token
 * with exactly this `expires` and an acceptable amount, or null; every candidate entry is checked, and an entry
 * whose amount cannot be this request's is skipped as not ours. The conflict describes the first such entry (or
 * null), for the caller to report as token reuse only when nothing acceptable was found anywhere.
 *
 * ONE rule, no amount in it: every open entry of the wallet for this network and token whose index `expires`
 * equals the token-derived expiry is read, and matches on kind `varnir.invoice`, state `open`, creator, wallet,
 * network, token and expiry. (The amount may have been adjusted by the first call, and its neighbours freed or
 * taken since.) An entry that cannot be read is an unknown outcome, never "not ours". Only a RETRY
 * (`fixedExpireAt`) may call this: matching across unrelated calls would hand one caller another's invoice.
 */
private fun VarnirClient.priorInvoice(
    state: GsonObject,
    walletId: String,
    ask: Ask,
    preSign: Boolean,
): Pair<Hit?, String?> {
    val now = invoiceNowMs()
    val prefix = Invoices.indexKey(ask.cfg.ledgerCode, ask.tokenKey, "")
    val expires = BigInteger.valueOf(ask.expires)
    var conflict: String? = null
    for (entry in Invoices.openInvoicesOf(state, now)) {
        if (!entry.key.startsWith(prefix) || entry.expires != expires) continue
        val read = invoiceRead(listOf(entry.invoiceId)).getValue(entry.invoiceId)
        val doc = read.doc ?: throw VarnirException(
            VarnirErrorCode.OUTCOME_UNKNOWN,
            "Invoice ${entry.invoiceId} on the wallet could not be read (${read.why.ifEmpty { "not found" }}), so " +
                "whether it is this call's own earlier invoice is unknown." +
                if (preSign) " Nothing was signed." else " Do not create it again.",
        )
        val amount = strictString(doc, "amount")
        if (strictString(doc, "kind") == "varnir.invoice" &&
            strictString(doc, "state") == "open" &&
            strictString(doc, "creator") == identity &&
            strictString(doc, "wallet") == walletId &&
            strictString(doc, "network") == ask.cfg.ledgerCode &&
            strictString(doc, "token") == Invoices.tokenKey(ask.tokenKey) &&
            Invoices.integerOf(doc.get("expires")) == expires &&
            amount != null
        ) {
            // An adjustment only ever goes UP (next_free) and never happens in refuse mode: a lower or different
            // amount is another request that reused the token.
            val got = BigInteger(amount)
            val asked = BigInteger(ask.askedRaw)
            if (got != asked && !(ask.onAmountTaken == "next_free" && got > asked)) {
                if (conflict == null) conflict = "invoice ${entry.invoiceId}, amount $amount"
                continue
            }
            return Hit(entry.invoiceId, strictString(doc, "umid"), amount) to conflict
        }
    }
    return null to conflict
}

/** The result for a committed invoice, with the display copy registered. */
private fun VarnirClient.finishInvoice(
    invoiceId: String,
    umid: String?,
    wallet: InvoiceWallet,
    ask: Ask,
    amountRaw: String,
    adjusted: Boolean,
): VarnirInvoice {
    val base = config.apiBaseUrl.trimEnd('/')
    val invoice = VarnirInvoice(
        id = invoiceId,
        path = "/pay/$invoiceId",
        url = "$base/pay/$invoiceId",
        wallets = listOf(wallet.wallet),
        address = wallet.address,
        chain = ask.cfg.alias,
        token = ask.tokenKey,
        amount = Amounts.fromRaw(amountRaw, ask.decimals),
        rawAmount = amountRaw,
        amountAdjusted = adjusted,
        walletId = wallet.id,
        expiresAt = ask.expires,
        umid = umid,
        tenant = ask.tenancy?.let { VarnirInvoiceTenant(it.id, it.shardId, it.fees) },
    )
    val shown = try {
        registerInvoice(invoiceId, ask.name, ask.description, ask.reference, ask.callbackUrl)
    } catch (e: VarnirException) {
        // The invoice exists and is payable. Throwing here would hide its id and invite a second create, so it is
        // returned unregistered.
        return invoice.copy(registered = false, registrationError = e.message)
    }
    val path = shown.path
    return if (!path.isNullOrEmpty()) invoice.copy(path = path, url = base + path) else invoice
}

/** The most the next free amount may lie above the asked one: a few neighbours taken, never a jump. */
private const val MAX_ADJUSTMENT = 50L

/** [free] when it is a sane adjustment of the asked amount (above it, at most 50 up, at most 30 digits), else a refusal. */
private fun saneAdjustment(ask: Ask, free: String): Boolean {
    val above = BigInteger(free).subtract(BigInteger(ask.askedRaw))
    return free.length <= 30 && above.signum() > 0 && above <= BigInteger.valueOf(MAX_ADJUSTMENT)
}

private fun followable(ask: Ask, free: String): String {
    if (!saneAdjustment(ask, free)) {
        throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "The next free amount ($free) is not a sane adjustment of the asked ${ask.askedRaw} (more than " +
                "$MAX_ADJUSTMENT above it, or past 30 digits). ${signedNote(ask)}",
        ).also { it.nextFreeAmount = free }
    }
    return free
}

private fun amountTakenError(amountRaw: String, free: String) = VarnirException(
    VarnirErrorCode.CONTRACT_REJECTED,
    "Invoices - INVOICE_AMOUNT_TAKEN $free: an open invoice on this wallet already asks for $amountRaw, and " +
        "nothing was adjusted. Use $free (the next free amount), another wallet, or onAmountTaken = 'next_free'",
).also { it.nextFreeAmount = free }
