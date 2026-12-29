package site.varnir.sdk

import com.google.gson.JsonElement

/**
 * Raise a SCANNER-ONLY invoice (`POST /api/invoices`), the pre-ledger path.
 *
 * **A fallback, not the default.** [createInvoice] creates the invoice on the ledger; this one makes a row in the
 * scanner's database and nothing on the ledger, so the scanner (not the ledger) decides what pays it. Use it only
 * on a deployment whose scanner has not switched invoices onto the ledger (no `invoices` contract in
 * `config.contracts`, as on the production network today). A scanner that HAS switched (testnet, from
 * 2026-11-26) refuses it with `INVOICE_ON_LEDGER`.
 *
 * Raises an invoice payable to this identity's wallets.
 *
 * Scope-gated on `invoices:create`, so a key lacking it surfaces as
 * [VarnirErrorCode.SCOPE_DENIED].
 */
@JvmOverloads
fun VarnirClient.createScannerInvoice(
    walletIds: List<String>,
    name: String,
    amount: String,
    currency: String = "native",
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
): VarnirInvoice = raiseInvoice(walletIds, null, name, amount, currency, description, reference, callbackUrl)

/**
 * Raise a scanner-only invoice on brand-new wallets of its own: one per distinct chain,
 * all claimed and assigned to this identity first in one AssignOwner
 * transaction, and returned on [VarnirInvoice.wallets].
 *
 * Because a payment only matches its own wallet's invoices, two open invoices
 * for the same amount never get mixed up. The wallets stay yours and count
 * towards your plan's wallet allowance even if the invoice is then refused.
 * With currency `native` only one chain is allowed, and that is checked before
 * any wallet is created.
 *
 * Like [createScannerInvoice], this is the pre-ledger path: see there.
 */
@JvmOverloads
fun VarnirClient.createScannerInvoice(
    newWallets: NewInvoiceWallets,
    name: String,
    amount: String,
    currency: String = "native",
    description: String? = null,
    reference: String? = null,
    callbackUrl: String? = null,
): VarnirInvoice = raiseInvoice(null, newWallets, name, amount, currency, description, reference, callbackUrl)

private const val WALLET_NOT_INDEXED_YET = "every wallet must belong to this identity"
private const val INVOICE_WALLET_RETRIES = 10

private fun VarnirClient.postInvoice(body: String, retryUnindexed: Boolean): JsonElement {
    var attempt = 0
    while (true) {
        try {
            return apiSigned("POST", "/api/invoices", "POST /api/invoices", body)
        } catch (exception: VarnirException) {
            val notIndexedYet = exception.message?.contains(WALLET_NOT_INDEXED_YET, ignoreCase = true) == true
            if (!retryUnindexed || attempt >= INVOICE_WALLET_RETRIES || !notIndexedYet) throw exception
            attempt++
            Thread.sleep(invoiceWalletRetryDelayMs)
        }
    }
}

/**
 * An interrupt after the call had claimed a wallet: a bare InterruptedException could not name it. The interrupt flag is
 * restored for the caller's own code.
 */
internal fun interruptedAfterClaim(walletId: String, cause: InterruptedException): VarnirException {
    Thread.currentThread().interrupt()
    return VarnirException(
        VarnirErrorCode.OUTCOME_UNKNOWN,
        "Interrupted after wallet $walletId was assigned; the invoice may or may not have been created. " +
            "The wallet is yours: use it, do not claim another.",
        cause = cause,
    ).also { it.walletId = walletId }
}

private fun VarnirClient.raiseInvoice(
    givenWalletIds: List<String>?,
    newWallets: NewInvoiceWallets?,
    name: String,
    amount: String,
    currency: String,
    description: String?,
    reference: String?,
    callbackUrl: String?,
): VarnirInvoice {
    require(givenWalletIds.isNullOrEmpty() || newWallets == null) { "Give either wallets or newWallets, not both." }
    val created = newWallets?.let { createInvoiceWallets(it, currency) }
    val walletIds = created?.map { it.id } ?: givenWalletIds.orEmpty()
    require(walletIds.isNotEmpty()) { "createScannerInvoice: at least one wallet is required." }

    // `owner` lets the server recognise a signature from this identity's OWN
    // key without any ledger read. It is REQUIRED, not merely harmless: with
    // the D1 api_keys store retired there is no lookup-by-public-key left, so a
    // request naming no owner has nothing to check the signature against and is
    // refused.
    val body = jsonBody(
        "owner" to identity,
        "walletIds" to walletIds,
        "name" to name,
        "amount" to amount,
        "currency" to currency,
        "description" to description,
        "reference" to reference,
        "callbackUrl" to callbackUrl,
        // Marks the wallets as this invoice's own (the scanner records them as
        // invoice wallets, and refuses one any other invoice already uses).
        // Absent - so the body is unchanged - otherwise.
        "newWallets" to (if (created != null) true else null),
    )

    // Each attempt is signed afresh by apiSigned: the signature covers a
    // timestamp. Only wallets created just now are retried: the API checks
    // ownership in its wallet index, which is fed asynchronously, so a
    // brand-new wallet can be refused for a few seconds. Existing wallets never
    // retry.
    val response = try {
        postInvoice(body, retryUnindexed = created != null)
    } catch (exception: VarnirException) {
        // It may have been created; the same call again creates a second one.
        exception.walletId = created?.firstOrNull()?.id
        throw exception.repeatSafe(false)
    } catch (interrupted: InterruptedException) {
        throw created?.firstOrNull()?.let { interruptedAfterClaim(it.id, interrupted) } ?: interrupted
    }

    val id = Json.str(response, "id")
    val path = Json.str(response, "url")
    if (id == null || path == null) {
        throw VarnirException(
            VarnirErrorCode.CONTRACT_REJECTED,
            "the invoice was accepted but came back without an id or URL.",
        ).also { it.walletId = created?.firstOrNull()?.id }
    }

    return VarnirInvoice(id, path, config.apiBaseUrl.trimEnd('/') + path, created)
}

/**
 * The fresh wallets for an invoice: one per distinct chain, all assigned in
 * one AssignOwner transaction signed by this identity ([claimAndAssign]). The
 * shape is checked before anything is claimed, so an obviously invalid request
 * uses up no wallets. The API's wallet index catching up is handled by
 * [postInvoice]'s retry.
 */
private fun VarnirClient.createInvoiceWallets(spec: NewInvoiceWallets, currency: String): List<VarnirWallet> {
    val chains = spec.chains.distinctBy { Networks.chainConfig(it).ledgerCode }
    require(chains.isNotEmpty()) { "newWallets needs at least one chain." }
    require(currency != "native" || chains.size == 1) {
        "A native-coin invoice belongs to one network - give one chain, or use currency 'USDT'."
    }
    return claimAndAssign(chains.map { it to spec.keyMethod })
}

/**
 * Every invoice this identity has raised, each carrying its own paid/unpaid
 * status.
 *
 * What a selling agent polls to learn it got paid, since [createInvoice] alone
 * only ever returns the freshly-created, always-unpaid state.
 *
 * Signed: identity ids are public, so the route authenticates the read rather
 * than hand any caller a merchant's invoices. The key must be the identity's
 * own or an attached key granted `invoices:create`; a refusal surfaces
 * classified, e.g. [VarnirErrorCode.SCOPE_DENIED].
 */
fun VarnirClient.listInvoices(): List<VarnirInvoiceRecord> {
    val rows = apiSigned(
        "GET",
        "/api/users/${encodeSegment(identity)}/invoices",
        "GET /api/users/:id/invoices",
        null,
    )
    if (!rows.isJsonArray) {
        val message = (if (rows.isJsonObject) Json.str(rows, "error") else null)
            ?: "Listing invoices failed: the route did not answer with a list."
        throw VarnirException(Errors.classifyRejectionMessage(message), message)
    }

    return rows.asJsonArray.mapNotNull { row ->
        val id = Json.str(row, "id") ?: return@mapNotNull null
        VarnirInvoiceRecord(
            id = id,
            name = Json.str(row, "name"),
            amount = Json.str(row, "amount"),
            currency = Json.str(row, "currency"),
            paid = Json.bool(row, "paid"),
            createdAt = Json.str(row, "created_at") ?: Json.str(row, "createdAt"),
            reference = Json.str(row, "reference"),
        )
    }
}

/**
 * One invoice by id, or null when this identity has none with that id.
 *
 * There is no dedicated single-invoice route, so this is [listInvoices]
 * filtered client-side - the same one request a caller doing it themselves
 * would make.
 */
fun VarnirClient.getInvoice(id: String): VarnirInvoiceRecord? =
    listInvoices().firstOrNull { it.id == id }

/**
 * This identity's webhook settings.
 *
 * Signed: the response carries the signing secret, so the route
 * authenticates every method. Scope-gated on
 * `webhooks:manage`.
 */
fun VarnirClient.getWebhookSettings(): VarnirWebhookSettings {
    val response = apiSigned(
        "GET",
        "/api/users/${encodeSegment(identity)}/webhook",
        "GET /api/users/:id/webhook",
        null,
    )
    return VarnirWebhookSettings(
        Json.str(response, "callback_url"), Json.str(response, "secret")
    )
}

/** Set or replace this identity's default callback URL. */
fun VarnirClient.setWebhookUrl(callbackUrl: String): VarnirWebhookSettings {
    val response = apiSigned(
        "PUT",
        "/api/users/${encodeSegment(identity)}/webhook",
        "PUT /api/users/:id/webhook",
        jsonBody("callbackUrl" to callbackUrl),
    )
    return VarnirWebhookSettings(
        Json.str(response, "callback_url"), Json.str(response, "secret")
    )
}

/**
 * Remove the default callback.
 *
 * Per-invoice callbacks already set are unaffected - each is its own row, not
 * derived from this.
 */
fun VarnirClient.deleteWebhookUrl() {
    apiSigned(
        "DELETE",
        "/api/users/${encodeSegment(identity)}/webhook",
        "DELETE /api/users/:id/webhook",
        null,
    )
}

/**
 * A single L1 deposit's status, from two independent best-effort signals.
 *
 * - **Has Varnir credited it?** Resolved only once `Varnir.Deposit`'s commit
 *   has actually run. That route talks to one gateway at a time, so every
 *   configured gateway is tried in turn.
 * - **Has the chain even seen it?** An independent RPC cross-check, read-only
 *   and needing no signature.
 *
 * The status is `unknown` rather than a hard "not found" when neither answers
 * yes - see [VarnirDepositStatus].
 */
fun VarnirClient.getDeposit(chain: String, txHash: String): VarnirDepositStatus {
    val alias = Networks.chainConfig(chain).alias

    for (gateway in config.gateways) {
        try {
            val credited = transport.gatewayGet(listOf(gateway), "/d/${encodeSegment(txHash)}")
            val umid = Json.str(credited, "umid")
            if (umid != null) {
                return VarnirDepositStatus(
                    alias, txHash, "confirmed", umid, Json.str(credited, "userStream")
                )
            }
        } catch (_: VarnirException) {
            // This gateway has not seen it. Another may have.
        }
    }

    try {
        val verified = transport.gatewayGet(
            config.gateways,
            "/pull-verify/${encodeSegment(alias)}/${encodeSegment(txHash)}",
        )
        if (Json.obj(verified, "lookup").size() > 0) {
            return VarnirDepositStatus(alias, txHash, "pending", null, null)
        }
    } catch (_: VarnirException) {
        // No configured pull provider covers this chain, or none could find it
        // right now. That reports 'unknown', NOT a hard not-found.
    }

    return VarnirDepositStatus(alias, txHash, "unknown", null, null)
}

/** A transaction's receipt, or null when the ledger has no record of it. */
fun VarnirClient.getTransfer(umid: String): JsonElement? = try {
    val receipt = transport.gatewayGet(config.gateways, "/receipt/${encodeSegment(umid)}")
    // The gateway answers a miss with a bare string rather than a 404, so the
    // shape is the signal.
    if (receipt.isJsonObject) receipt else null
} catch (_: VarnirException) {
    null
}

/**
 * Wait for a transfer to reach a terminal state, polling [getTransfer] until
 * it does.
 *
 * Returns the receipt of a successful transfer. Throws the moment a receipt
 * reports `success: false` - the terminal outcome Varnir.ConfirmWithdraw writes
 * for a withdrawal that failed on L1 and was refunded back onto L2
 * ([VarnirErrorCode.CONTRACT_REJECTED]).
 *
 * **A payment held by the new-recipient protection is refused at once**
 * ([VarnirErrorCode.WITHDRAWAL_HELD], carrying [VarnirException.holdId] and
 * [VarnirException.holdUntil]): it will not produce a receipt for up to 24 hours,
 * far past any sensible timeout. Only a hold this call can SEE counts: the one
 * passed in [hold] (a [SendResult.hold]), or one this client's own send
 * reported. Its state is re-read first (it may have been sped up or cancelled
 * since); a read that fails falls back to what was known.
 *
 * NOT PINNED: the defaults (`timeoutMs` 120000, `intervalMs` 2000) and the timeout
 * (a [VarnirErrorCode.NOT_FOUND] here; a plain Error in the reference).
 *
 * @throws VarnirException it did not appear in time.
 */
@JvmOverloads
fun VarnirClient.waitForTransfer(
    umid: String,
    timeoutMs: Long = 120_000,
    intervalMs: Long = 2_000,
    hold: TransferHold? = null,
): JsonElement {
    val knownHold = hold ?: knownHold(umid)
    if (knownHold != null) {
        val current = try {
            getTransferHold(knownHold.id)
        } catch (_: Exception) {
            null
        } ?: knownHold
        // Released is final (a released hold cannot be cancelled), so there is nothing left to remember.
        if (current.state == TransferHoldState.RELEASED || current.state == TransferHoldState.RELEASED_EARLY) {
            forgetHold(current.id)
        }
        if (current.state == TransferHoldState.HELD) {
            throw VarnirException(
                VarnirErrorCode.WITHDRAWAL_HELD,
                "Transfer $umid is held until ${current.until}: it is the first payment to this recipient, and " +
                    "new-recipient protection holds it for 24 hours. Nothing has gone out yet. The owner can cancel it " +
                    "or speed it up with the emailed code (cancelHeldTransfer / speedUpTransfer on hold ${current.id}).",
                holdId = current.id,
                holdUntil = current.until,
            )
        }
        if (current.state == TransferHoldState.CANCELLED) {
            throw VarnirException(
                VarnirErrorCode.CONTRACT_REJECTED,
                "Transfer $umid was held and then cancelled (hold ${current.id}); the full amount went back to the sender's balance.",
            )
        }
        // released / released-early: it now goes through the normal queue.
    }

    val deadline = System.currentTimeMillis() + timeoutMs

    while (System.currentTimeMillis() < deadline) {
        val receipt = getTransfer(umid)
        if (receipt != null) {
            val success = receipt.asJsonObject.get("success")
            if (success != null && success.isJsonPrimitive && success.asJsonPrimitive.isBoolean && !success.asBoolean) {
                val gasFee = Json.str(Json.obj(receipt, "confirmed"), "gasFee")
                throw VarnirException(
                    VarnirErrorCode.CONTRACT_REJECTED,
                    "Transfer $umid failed on-chain and was refunded" + (if (gasFee != null) " (gas fee $gasFee charged)" else "") + ".",
                )
            }
            return receipt
        }
        try {
            Thread.sleep(intervalMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            break
        }
    }

    throw VarnirException(
        VarnirErrorCode.NOT_FOUND,
        "transaction $umid had not appeared after ${timeoutMs}ms. That is a timeout " +
            "on the READ, not evidence the transaction failed - the ledger may still " +
            "be indexing it.",
    )
}

/** [waitForTransfer] for a send's own result: a [SendResult.hold] it reported is refused at once while held. */
@JvmOverloads
fun VarnirClient.waitForTransfer(sent: SendResult, timeoutMs: Long = 120_000, intervalMs: Long = 2_000): JsonElement =
    waitForTransfer(sent.umid, timeoutMs, intervalMs, sent.hold)

/**
 * An identity's recent transactions: the value movements it took part in (l2
 * transfers, each leg of a swap, withdrawals, deposits), from the same D1
 * activity feed the explorer renders, served through the gateway's
 * `/transactions` route.
 *
 * The identity defaults to THIS client's own - a plain call reads your own
 * history. It is a filter, not a credential: the feed is public.
 *
 * `limit` is capped at 100 server-side regardless of what is passed.
 */
@JvmOverloads
fun VarnirClient.listTransactions(from: Int = 0, limit: Int = 25, identity: String? = null): List<JsonElement> {
    // `identity` is nullable rather than defaulting to the receiver so the
    // default expression does not depend on `this` (extension-receiver
    // defaults are murkier than member-function ones); this is the same
    // default - the client's own identity.
    val response = transport.gatewayGet(
        config.gateways,
        "/transactions?identity=${encodeSegment(identity ?: this.identity)}&from=$from&limit=$limit",
    )

    // A non-array response would be a gateway bug - not a "nothing indexed"
    // case, which the feed reports as an empty list. Report it as empty
    // rather than leaking an object-shaped result to a list-typed caller.
    return if (response.isJsonArray) response.asJsonArray.toList() else emptyList()
}
