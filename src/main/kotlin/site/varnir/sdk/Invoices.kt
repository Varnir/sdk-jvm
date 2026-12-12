package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Invoices on the ledger: the pure helpers (`Varnir.Invoices`).
 *
 * Ported from the TypeScript SDK's `src/invoices.ts` through the Python SDK (`varnir/invoices.py`); the shared
 * vectors (`invoices.json`, generated from that file) pin every answer here, so every port can be checked
 * against the same bytes.
 *
 * The ledger (`Varnir.Invoices`) is the authority. These mirror it so a client can build the unsigned `create` /
 * `cancel`, name the invoice's id and see a clash before anything is signed.
 *
 * What the ledger holds for an invoice is exactly `network`, `token`, `amount` and `expires` (plus the wallet it
 * is paid to and its creator). The name, description, reference and webhook URL are NOT on the ledger: they are
 * the scanner's display copy (`POST /api/invoices` with `ledgerInvoiceId`).
 *
 * **Key order is the contract** (see [Transactions]): the order below is the TypeScript builder's, `$namespace`
 * first, `$expire` last.
 */
/** One fee's terms for one asset, as a tenancy invoice snapshots them. */
data class InvoiceFeeTerms(val bps: Int, val min: String, val flat: String)

/** A tenancy invoice's two fees: the service fee (never 0) and the optional invoice deposit fee. */
data class InvoiceFees(val service: InvoiceFeeTerms, val deposit: InvoiceFeeTerms?)

/**
 * The tag of a tenancy invoice ([Invoices.createTx]): the creator's tenancy, its fee config version, the creator's
 * shard and the terms that apply. [memberSigned]: the shard is an unsigned `$o.tenant` (the member signs alone).
 */
data class InvoiceTenant @JvmOverloads constructor(
    val id: String,
    val version: Int,
    val shardId: String,
    val fees: InvoiceFees,
    val memberSigned: Boolean = false,
)

object Invoices {

    private const val DAY_MS: Long = 24 * 60 * 60 * 1000

    /**
     * How long an invoice stays open when the caller names no expiry. The ledger allows at most 30 days
     * (`INVOICE_EXPIRY_MAX_MS`, on the CONSENSUS clock), so the default leaves an hour for this machine's clock
     * to be ahead.
     */
    const val DEFAULT_TTL_MS: Long = 30 * DAY_MS - 60 * 60 * 1000

    private val HEX = Regex("(0x)?[0-9A-Fa-f]+")

    /** The contracts' `canonicalNetwork`: lower case, the Tron spellings folded. */
    private fun canonicalNetwork(network: String): String {
        val n = network.lowercase()
        return when (n) {
            "trx-nile" -> "niles"
            "trx-shasta" -> "shasta"
            else -> n
        }
    }

    /** A token as invoices key it: a hex address in lower case (the `0x` kept), anything else as given. */
    @JvmStatic
    fun tokenKey(token: String?): String {
        val t = if (token.isNullOrEmpty()) NATIVE_TOKEN_KEY else token
        return if (HEX.matches(t)) t.lowercase() else t
    }

    /**
     * `Varnir.Invoices` indexKey: `"<canonical network>:<token>:<amount>"`, a hex token lower case without its
     * `0x`.
     */
    @JvmStatic
    fun indexKey(network: String, token: String?, amount: String): String {
        var t = tokenKey(token)
        if (HEX.matches(t) && t.startsWith("0x")) t = t.substring(2)
        return "${canonicalNetwork(network)}:$t:$amount"
    }

    /** The ledger id of the invoice a `create` makes: `sha256(umid + "invoice")`, hex. */
    @JvmStatic
    fun idOf(umid: String): String =
        MessageDigest.getInstance("SHA-256").digest((umid + "invoice").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * One open entry of a wallet's invoice index: unexpired, or reserved by a held ledger payment
     * ([reserved] is that `l2.hold` id).
     */
    data class OpenEntry(val key: String, val invoiceId: String, val expires: BigInteger, val reserved: String? = null)

    /**
     * Varnir.Invoices openIndexOf's keep rule for one index entry: unexpired, or reserved by a held ledger
     * payment. Returns the entry's invoice id and expiry when kept.
     */
    private fun openEntry(entry: JsonElement?, now: Long): Pair<String, BigInteger>? {
        if (entry == null || !entry.isJsonObject) return null
        val o = entry.asJsonObject
        val invoiceId = stringOf(o.get("invoiceId")) ?: return null
        val expires = integerOf(o.get("expires")) ?: return null
        return if (expires > BigInteger.valueOf(now) || o.has("reserved")) invoiceId to expires else null
    }

    /** A JSON number with no fractional part, else null (a Python `int`: not a string, not a boolean, not a float). */
    internal fun integerOf(element: JsonElement?): BigInteger? {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isNumber) return null
        val decimal = try { element.asBigDecimal } catch (_: NumberFormatException) { return null }
        return try { decimal.toBigIntegerExact() } catch (_: ArithmeticException) { null }
    }

    private fun stringOf(element: JsonElement?): String? =
        if (element != null && element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null

    private fun indexOf(wallet: JsonElement?): GsonObject? {
        if (wallet == null || !wallet.isJsonObject) return null
        val index = wallet.asJsonObject.get("openInvoices")
        return if (index != null && index.isJsonObject) index.asJsonObject else null
    }

    /**
     * The wallet's open invoices, sorted by key: unexpired entries, and entries a held ledger payment reserves
     * (`reserved: <l2.hold id>`, payinvoice) also past their expiry.
     */
    @JvmStatic
    fun openInvoicesOf(wallet: JsonElement?, now: Long): List<OpenEntry> {
        val index = indexOf(wallet) ?: return emptyList()
        val out = mutableListOf<OpenEntry>()
        for (key in index.keySet().sorted()) {
            val entry = index.get(key)
            val (invoiceId, expires) = openEntry(entry, now) ?: continue
            out.add(OpenEntry(key, invoiceId, expires, stringOf(entry.asJsonObject.get("reserved"))))
        }
        return out
    }

    /**
     * Null when [amount] is free on the wallet for this asset, else the next free amount: the amount plus one
     * smallest unit, then plus two, ...: the one the ledger's clash refusal names. Expired entries do not count,
     * unless a held ledger payment reserves them: a reserved entry stays taken past its expiry, as
     * Varnir.Invoices openIndexOf keeps it.
     */
    @JvmStatic
    fun nextFreeAmount(wallet: JsonElement?, network: String, token: String?, amount: String, now: Long): String? {
        val index = indexOf(wallet) ?: GsonObject()

        fun taken(a: String): Boolean = openEntry(index.get(indexKey(network, token, a)), now) != null

        if (!taken(amount)) return null
        var next = BigInteger(amount).add(BigInteger.ONE)
        while (taken(next.toString())) next = next.add(BigInteger.ONE)
        return next.toString()
    }

    /** The next free amount a `INVOICE_AMOUNT_TAKEN <n>` refusal names, else null. */
    @JvmStatic
    fun parseAmountTaken(message: String?): String? = Errors.parseInvoiceAmountTaken(message)

    /**
     * The unsigned `Varnir.Invoices` `create`: a hub invoice, or a tenancy one with the tag the creator signs.
     *
     * `$namespace, $contract, $entry, $i{owner{$stream, invoice{network, token, amount, expires}[, tenant]}},
     * $o{wallet{$stream}}, $expire`. [expires] is the invoice's own expiry (ms); `$expire` is the transaction's
     * (three minutes, or [fixedExpireAt]). [network] is the ledger code (`TRX-NILE`), [amount] raw units.
     *
     * [tenant]: a tenancy invoice, `owner.tenant = {id, version, maxFee: "0", invoiceFee}`. Its shard is a signed
     * input (`$i.tenant`, signed by the tenancy's key: its gateway) unless [InvoiceTenant.memberSigned]: then an
     * unsigned output (`$o.tenant`), which the ledger takes only from a tenancy whose current invoice fee rule has
     * `memberSigned: true`. [VarnirClient.createInvoice] then appends `$r.tenant` (the master), after `$expire`.
     */
    @JvmStatic
    @JvmOverloads
    fun createTx(
        contract: String,
        creator: String,
        wallet: String,
        network: String,
        token: String,
        amount: String,
        expires: Long,
        namespace: String = "varnir",
        fixedExpireAt: Long? = null,
        tenant: InvoiceTenant? = null,
    ): JsonObject {
        val invoice = JsonObject()
            .put("network", network)
            .put("token", token)
            .put("amount", amount)
            .put("expires", expires)
        val owner = JsonObject().put("\$stream", creator).put("invoice", invoice)
        val inputs = JsonObject().put("owner", owner)
        val outputs = JsonObject().put("wallet", JsonObject().put("\$stream", wallet))
        if (tenant != null) {
            owner.put(
                "tenant",
                JsonObject().put("id", tenant.id).put("version", tenant.version).put("maxFee", "0")
                    .put("invoiceFee", feesJson(tenant.fees)),
            )
            val shard = JsonObject().put("\$stream", tenant.shardId)
            if (tenant.memberSigned) outputs.put("tenant", shard) else inputs.put("tenant", shard)
        }
        val tx = JsonObject()
            .put("\$namespace", namespace)
            .put("\$contract", contractRef(contract))
            .put("\$entry", "create")
            .put("\$i", inputs)
            .put("\$o", outputs)
        return Transactions.stampExpiry(tx, fixedExpireAt)
    }

    private fun termsJson(t: InvoiceFeeTerms) = JsonObject().put("bps", t.bps).put("min", t.min).put("flat", t.flat)

    private fun feesJson(fees: InvoiceFees): JsonObject {
        val out = JsonObject().put("service", termsJson(fees.service))
        return if (fees.deposit != null) out.put("deposit", termsJson(fees.deposit)) else out.putNull("deposit")
    }

    // -- tenancy invoice terms (Varnir.Invoices tenancyTerms) -----------------------------------------------------

    private val FEE_DIGITS = Regex("[0-9]{1,30}")

    private fun GsonObject?.field(name: String): JsonElement? = this?.get(name)

    private fun JsonElement?.objOrNull(): GsonObject? = if (this != null && isJsonObject) asJsonObject else null

    /** The digits of a JSON value as the contract's `/^[0-9]{1,30}$/.test(v)` reads it (a number is its text). */
    private fun JsonElement?.feeDigits(): String? {
        if (this == null || !isJsonPrimitive) return null
        val p = asJsonPrimitive
        val text = if (p.isString || p.isNumber) p.asString else return null
        return text.takeIf { FEE_DIGITS.matches(it) }
    }

    private fun malformed(): Nothing = throw IllegalArgumentException("the tenancy's invoice fee is malformed")

    private fun clamp(part: JsonElement?, cap: JsonElement?, assetKey: String): InvoiceFeeTerms? {
        val p = part.objOrNull() ?: malformed()
        val bps = integerOf(p.get("bps"))
        val assets = p.get("assets").objOrNull()
        if (bps == null || bps < BigInteger.ZERO || bps > BigInteger.valueOf(300) || assets == null) malformed()
        val row = assets.get(assetKey)
        if (row == null || row.isJsonNull) return null
        val r = row.objOrNull() ?: malformed()
        val min = r.get("min").feeDigits() ?: malformed()
        val flat = r.get("flat").feeDigits() ?: malformed()
        val c = cap.objOrNull()
        val capRow = c.field("assets").objOrNull()?.get(assetKey).objOrNull()
        fun capOf(f: String) = capRow?.get(f).feeDigits()?.let { BigInteger(it) } ?: BigInteger.ZERO
        val capBps = integerOf(c.field("bps")) ?: BigInteger.ZERO
        return InvoiceFeeTerms(
            bps.min(capBps).toInt(),
            BigInteger(min).min(capOf("min")).toString(),
            BigInteger(flat).min(capOf("flat")).toString(),
        )
    }

    /**
     * The fees a tenancy invoice snapshots now (`Varnir.Invoices` tenancyTerms): the tenancy's `invoiceFee` at fee
     * config [version] (the master's current or previous config) for `network:token` ([network] the wallet's ledger
     * code), clamped to Varnir's `invoiceFeeCeiling` (default 1.2% service, 1% deposit, no asset caps).
     *
     * @throws IllegalArgumentException with the ledger's reason, when the tenancy has no invoice fee, does not
     *   invoice this asset, or would charge a service fee minimum of 0.
     */
    @JvmStatic
    fun invoiceTermsFor(master: JsonElement?, version: Int, network: String, token: String?): InvoiceFees {
        val m = master.objOrNull() ?: throw IllegalArgumentException("the tenancy could not be read")
        val wanted = BigInteger.valueOf(version.toLong())
        val current = m.get("feeConfig").objOrNull()
        val previous = m.get("previousFeeConfig").objOrNull()
        val fc = when {
            current != null && integerOf(current.get("version")) == wanted -> current
            previous != null && integerOf(previous.get("version")) == wanted -> previous
            else -> null
        }
        val rule = fc.field("invoiceFee").objOrNull()
        if (rule == null || rule.get("service").objOrNull() == null) {
            throw IllegalArgumentException("this tenancy has set no invoice fee: its members cannot create invoices until it does")
        }
        val ceilingField = m.get("invoiceFeeCeiling")
        val ceiling: GsonObject? = if (ceilingField == null || ceilingField.isJsonNull) DEFAULT_CEILING else ceilingField.objOrNull()
        val assetKey = "$network:${tokenKey(token)}"
        val service = clamp(rule.get("service"), ceiling.field("service"), assetKey)
            ?: throw IllegalArgumentException("this tenancy does not invoice $assetKey")
        if (service.min == "0") {
            throw IllegalArgumentException(
                "Varnir's ceiling for this tenancy allows no service fee minimum on $assetKey: no invoice in it until Varnir lists it",
            )
        }
        val depositRule = rule.get("deposit")
        var deposit = if (depositRule == null || depositRule.isJsonNull) null else clamp(depositRule, ceiling.field("deposit"), assetKey)
        if (deposit != null && deposit.bps == 0 && deposit.min == "0" && deposit.flat == "0") deposit = null
        return InvoiceFees(service, deposit)
    }

    /** Varnir.Invoices' default ceilings when Varnir has set none: 1.2% service, 1% deposit, no asset caps. */
    private val DEFAULT_CEILING: GsonObject
        get() = com.google.gson.JsonParser.parseString(
            """{"service":{"bps":120,"assets":{}},"deposit":{"bps":100,"assets":{}}}""",
        ).asJsonObject

    // -- the entry's umid -----------------------------------------------------------------------------------------

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * The umids a signed entry can have on the ledger (Activeledger `TransactionId.of`, the minigate's umid.ts):
     * at network build 51103 or more sha256 of the serialised `$tx` alone ([txJson], the signed bytes), below it
     * sha256 of the whole entry as sent ([entryJson], `$sigs` included). Both are tried: the client does not know
     * the nodes' build. Pass the exact bytes that were signed and sent, never a re-serialisation.
     */
    @JvmStatic
    fun entryUmidCandidates(txJson: String, entryJson: String): List<String> = listOf(sha256Hex(txJson), sha256Hex(entryJson))

    // -- the deposit minimum --------------------------------------------------------------------------------------

    /**
     * Rough US$1 of each native coin, in whole units, by the registry's `nativeSymbol`
     * (@varnir/network-codes deposit-minimum.ts NATIVE_DEPOSIT_MINIMUMS).
     */
    private val NATIVE_DEPOSIT_MINIMUMS = mapOf("ETH" to "0.0003", "BNB" to "0.0015", "TRX" to "3", "POL" to "4")

    /** Testnet native minimums, in whole units, by canonical code (TESTNET_NATIVE_DEPOSIT_MINIMUMS). */
    private val TESTNET_NATIVE_DEPOSIT_MINIMUMS = mapOf(
        "sep" to "0.00001", "base-sepolia" to "0.00001", "arb-sepolia" to "0.00001", "tbnb" to "0.0001",
        "niles" to "0.1", "shasta" to "0.1", "polygon-amoy" to "0.01",
    )

    /** Dollar stablecoins, by upper-case registry symbol: one whole unit at the token's own decimals. */
    private val DEPOSIT_MINIMUM_STABLECOINS = setOf("USDT", "TETHER", "USDC", "VUSDC")

    private val WHOLE = Regex("\\d+(\\.\\d+)?")

    /** A whole-unit decimal as raw smallest units, exactly; null when malformed or finer than [decimals]. */
    private fun wholeToRaw(whole: String, decimals: Int): BigInteger? {
        if (!WHOLE.matches(whole) || decimals < 0) return null
        val int = whole.substringBefore('.')
        val frac = if ('.' in whole) whole.substringAfter('.') else ""
        if (frac.length > decimals) return null
        return BigInteger(int + frac.padEnd(decimals, '0'))
    }

    /**
     * Why an invoice of [amountRaw] cannot be paid on this chain, or null. An invoice is paid by ONE deposit of the
     * exact amount, and l1-relay and minigate drop a deposit below its asset's deposit minimum (@varnir/network-codes
     * deposit-minimum.ts, owner ruling 2026-11-10), so the ledger would hold an invoice nobody can pay; the ledger's
     * `create` does not check it. These are the published defaults: a gateway override (`DEPOSIT_MINIMUMS`) is
     * server config this client cannot see. Bitcoin, Solana and a token with no known value have no minimum.
     *
     * [ledgerCode] and [label] are the chain's; [tokenKey] `#native` or the registry address; [symbol] the
     * registry's for a token, the chain's native symbol for native.
     */
    @JvmStatic
    fun ledgerInvoiceMinimumProblem(
        ledgerCode: String,
        label: String,
        tokenKey: String,
        symbol: String,
        decimals: Int,
        amountRaw: String,
    ): String? {
        val facts = Networks.registryEntry(ledgerCode) ?: return null
        val family = facts.get("family")?.asString
        if (family != "evm" && family != "tron") return null
        val whole: String?
        val scale: Int
        if (tokenKey == NATIVE_TOKEN_KEY) {
            scale = facts.get("nativeDecimals").asInt
            val testnet = if (facts.get("environment")?.asString == "testnet") {
                TESTNET_NATIVE_DEPOSIT_MINIMUMS[facts.get("canonical").asString]
            } else {
                null
            }
            whole = testnet ?: NATIVE_DEPOSIT_MINIMUMS[facts.get("nativeSymbol").asString.uppercase()]
        } else {
            scale = decimals
            whole = if (symbol.trim().uppercase() in DEPOSIT_MINIMUM_STABLECOINS) "1" else null
        }
        val raw = whole?.let { wholeToRaw(it, scale) } ?: return null
        if (BigInteger(amountRaw) >= raw) return null
        return "The minimum payment on $label is $whole $symbol. Smaller deposits are not registered, so this invoice " +
            "could never be paid. Nothing was signed."
    }

    /** The unsigned `cancel`: the creator closes its open invoice and frees the amount. */
    @JvmStatic
    @JvmOverloads
    fun cancelTx(
        contract: String,
        creator: String,
        invoice: String,
        wallet: String,
        namespace: String = "varnir",
        fixedExpireAt: Long? = null,
    ): JsonObject {
        val tx = JsonObject()
            .put("\$namespace", namespace)
            .put("\$contract", contractRef(contract))
            .put("\$entry", "cancel")
            .put("\$i", JsonObject().put("owner", JsonObject().put("\$stream", creator)))
            .put("\$o", JsonObject().put("invoice", JsonObject().put("\$stream", invoice)).put("wallet", JsonObject().put("\$stream", wallet)))
        return Transactions.stampExpiry(tx, fixedExpireAt)
    }
    /**
     * The unsigned `payinvoice` (Varnir.CryptoTransfer), signed by the payer: the invoice's exact amount, network and
     * token, `ref` = the invoice id, and the invoice, its wallet and its creator as outputs. An untagged payer (not a
     * tenancy member). A tenancy invoice also names the creator's shard of its tenancy as `$o.invoiceTenant` (last, so
     * a hub invoice's bytes are unchanged); a member payer signs [memberPayTx] instead. Key order is the TypeScript
     * builder's (`buildPayInvoice`): the signed bytes.
     */
    @JvmStatic
    @JvmOverloads
    fun payTx(
        contract: String,
        payer: String,
        invoice: String,
        wallet: String,
        creator: String,
        network: String,
        token: String,
        amount: String,
        namespace: String = "varnir",
        fixedExpireAt: Long? = null,
        invoiceTenant: String? = null,
    ): JsonObject {
        val owner = JsonObject()
            .put("\$stream", payer)
            .put("network", network)
            .put("token", token)
            .put("amount", amount)
            .put("invoiceId", invoice)
            .put("ref", invoice)
        val tx = JsonObject()
            .put("\$namespace", namespace)
            .put("\$contract", contractRef(contract))
            .put("\$entry", "payinvoice")
            .put("\$i", JsonObject().put("owner", owner))
            .put(
                "\$o",
                JsonObject()
                    .put("invoice", JsonObject().put("\$stream", invoice))
                    .put("wallet", JsonObject().put("\$stream", wallet))
                    .put("to", JsonObject().put("\$stream", creator))
                    .also { if (invoiceTenant != null) it.put("invoiceTenant", JsonObject().put("\$stream", invoiceTenant)) },
            )
        return Transactions.stampExpiry(tx, fixedExpireAt)
    }

    /**
     * The `payinvoice` a tenancy MEMBER signs (the TypeScript `buildMemberPayInvoice`): its tagged transfer
     * ([TenantTag.buildMembershipTransfer]: the tag with maxFee, its own shard as `$o.tenant`, `$r` as needed) to the
     * invoice's creator with `invoiceId` and `ref` on `$i.owner`, `$entry: payinvoice`, and the invoice, its wallet and
     * (a tenancy invoice) the creator's shard as `$o.invoiceTenant`. The payer is debited the amount plus `quote.fee`.
     */
    @JvmStatic
    @JvmOverloads
    fun memberPayTx(
        contract: String,
        payer: String,
        invoice: String,
        wallet: String,
        creator: String,
        network: String,
        token: String,
        amount: String,
        tenantId: String,
        master: GsonObject?,
        payerState: GsonObject?,
        expire: Long,
        parent: GsonObject? = null,
        namespace: String = "varnir",
        now: Long = System.currentTimeMillis(),
        invoiceTenant: String? = null,
    ): MembershipTransfer {
        val built = TenantTag.buildMembershipTransfer(
            MembershipTransferInput(
                cryptoTransferId = contract,
                namespace = namespace,
                from = payer,
                to = creator,
                network = network,
                token = token,
                amount = amount,
                tenantId = tenantId,
                master = master,
                parent = parent,
                senderState = payerState,
                expire = expire,
                now = now,
                ownerExtra = linkedMapOf("invoiceId" to invoice, "ref" to invoice),
                entry = "payinvoice",
                outputStreams = linkedMapOf<String, String>("invoice" to invoice, "wallet" to wallet)
                    .also { if (invoiceTenant != null) it["invoiceTenant"] = invoiceTenant },
            ),
        )
        return built
    }

    private val PAY_HEX64 = Regex("[0-9a-f]{64}")
    private val PAY_AMOUNT = Regex("[1-9][0-9]*")
    private val PAY_DIGITS = Regex("[0-9]+")

    private fun payString(doc: GsonObject, name: String): String? {
        val v = doc.get(name)
        return if (v != null && v.isJsonPrimitive && v.asJsonPrimitive.isString) v.asString else null
    }

    /**
     * Pay-an-invoice checks that depend only on the invoice document (`pay-invoice.json`, checks 1 to 7), in order,
     * the first hit wins. [now] is in ms. With [tenancy] false (the default) a tenancy invoice (any `tenantId` but null
     * or absent) is refused; with it true (`pay-invoice-tenancy.json`) it is paid, and [PayInvoiceFields.kind] says how.
     */
    @JvmStatic
    @JvmOverloads
    fun payInvoiceDocProblem(invoiceId: String, payer: String, doc: GsonObject, now: Long, tenancy: Boolean = false): PayInvoiceDocCheck {
        fun refuse(code: VarnirErrorCode, message: String) = PayInvoiceDocCheck(PayInvoiceRefusal(code, message), null)
        if (payString(doc, "kind") != "varnir.invoice") return refuse(VarnirErrorCode.NOT_FOUND, "$invoiceId is not an invoice.")
        if (payString(doc, "creator") == payer) {
            return refuse(VarnirErrorCode.VALIDATION, "an invoice cannot be paid by its own creator.")
        }
        if (payString(doc, "state") != "open") {
            return refuse(VarnirErrorCode.ALREADY_SETTLED, "this invoice is ${Json.text(doc.get("state"))}, not open.")
        }
        val expires = doc.get("expires")
        if (expires == null || !expires.isJsonPrimitive || !expires.asJsonPrimitive.isNumber ||
            expires.asBigDecimal <= java.math.BigDecimal.valueOf(now)
        ) {
            return refuse(VarnirErrorCode.ALREADY_SETTLED, "this invoice has expired.")
        }
        val tenant = doc.get("tenantId")
        val kind = if (tenant == null || tenant.isJsonNull) PayInvoiceKind.HUB else InvoiceTenancy.tenancyOf(doc)
        if (kind != PayInvoiceKind.HUB && !tenancy) {
            return refuse(
                VarnirErrorCode.VALIDATION,
                "this invoice belongs to a tenancy: paying it from a balance is not supported yet, pay its address on L1. " +
                    "Nothing was signed.",
            )
        }
        val wallet = payString(doc, "wallet")
        val creator = payString(doc, "creator")
        if (wallet == null || !PAY_HEX64.matches(wallet) || creator == null || !PAY_HEX64.matches(creator)) {
            return refuse(VarnirErrorCode.VALIDATION, "the invoice names no wallet or creator.")
        }
        val network = payString(doc, "network")
        val token = payString(doc, "token")
        val amount = payString(doc, "amount")
        if (network == null || token == null || amount == null || !PAY_AMOUNT.matches(amount)) {
            return refuse(VarnirErrorCode.VALIDATION, "the invoice has no readable asset or amount.")
        }
        val isTenancy = kind == PayInvoiceKind.TENANCY
        return PayInvoiceDocCheck(
            null,
            PayInvoiceFields(
                wallet, creator, network, token, amount, payString(doc, "key"), kind,
                if (isTenancy) payString(doc, "tenantId") else null,
                if (isTenancy) doc.get("fees").asJsonObject else null,
            ),
        )
    }

    /**
     * The wallet-index and balance checks of paying an invoice (checks 8 to 10), after [payInvoiceDocProblem]: a
     * refusal or null. [walletDoc] and [payerDoc] are null when unreadable. [payerFee] is the payer's own tenancy fee
     * `t` (a member's tag), taken on top of the amount: the balance must cover both.
     */
    @JvmStatic
    @JvmOverloads
    fun payInvoiceFundsProblem(
        invoiceId: String,
        fields: PayInvoiceFields,
        walletDoc: GsonObject?,
        payerDoc: GsonObject?,
        payerFee: String = "0",
    ): PayInvoiceRefusal? {
        val index = walletDoc?.get("openInvoices")?.takeIf { it.isJsonObject }?.asJsonObject
        val entry = if (index != null && fields.key != null) index.get(fields.key)?.takeIf { it.isJsonObject }?.asJsonObject else null
        if (entry == null || payString(entry, "invoiceId") != invoiceId) {
            return PayInvoiceRefusal(VarnirErrorCode.ALREADY_SETTLED, "the merchant's wallet no longer lists this invoice as open.")
        }
        if (entry.has("reserved")) {
            return PayInvoiceRefusal(
                VarnirErrorCode.VALIDATION,
                "a payment of this invoice is already held; it is paid or returned when that hold ends.",
            )
        }
        val net = payerDoc?.get("layer2")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get(fields.network)?.takeIf { it.isJsonObject }?.asJsonObject
        val tok = net?.get(fields.token)?.takeIf { it.isJsonObject }?.asJsonObject
        val text = if (tok == null) "0" else payString(tok, "balance")
        val balance = if (text != null && PAY_DIGITS.matches(text)) BigInteger(text) else BigInteger.ZERO
        if (balance < BigInteger(fields.amount)) {
            return PayInvoiceRefusal(
                VarnirErrorCode.INSUFFICIENT_BALANCE,
                "the balance is below the invoice amount (a payment is never split between the balance and L1). " +
                    "Nothing was signed.",
            )
        }
        if (balance < BigInteger(fields.amount) + BigInteger(payerFee)) {
            return PayInvoiceRefusal(
                VarnirErrorCode.INSUFFICIENT_BALANCE,
                "the balance is below the invoice amount plus this identity's tenancy fee of $payerFee (a payment is " +
                    "never split between the balance and L1). Nothing was signed.",
            )
        }
        return null
    }

    // -- tenancy payers (decisions 2026-11-29 Q1, Q2, Q4; pay-invoice-tenancy.json) ---------------------------------

    private val MAX_SAFE_INT: BigInteger = BigInteger.valueOf(9_007_199_254_740_991L)

    private fun safeInt(v: JsonElement?): BigInteger? = integerOf(v)?.takeIf { it.abs() <= MAX_SAFE_INT }

    /**
     * The payer's membership record (`tm`), or null. No lease (2026-11-30): any record counts, as the ledger counts
     * it; `tm.expires` is not read. [at] is kept for callers.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun liveRecord(payerDoc: GsonObject?, at: Long): GsonObject? =
        payerDoc?.get("tm")?.takeIf { it.isJsonObject }?.asJsonObject

    private fun suspendedMessage(tenantId: String) =
        "This identity's tenancy $tenantId is suspended, so a payment tagged with it is refused (revoked or " +
            "suspended): leave the tenancy, or pay the invoice's address on L1. Nothing was signed."

    /** The text of the refusal for a suspended tenancy (shared with the client). */
    internal fun payInvoiceSuspendedMessage(tenantId: String): String = suspendedMessage(tenantId)

    /**
     * Whether the payer pays as a tenancy member, from the payer's own document (decisions Q1, Q2): a member's payment
     * always carries its tenancy's tag. [at] is the latest time the payment can reach the ledger: max(now, `$expire`).
     *
     * [named] (the caller's `tenantId`) is taken as given. No `tm`, or a lease that ends by [at], pays untagged. A
     * record whose hash is the invoice's own tenancy's is tagged automatically. Any other record naming its tenancy
     * (`tm.m`) asks for that master first ([PayInvoicePayer.lookup]); pass it as [recordMaster] with
     * [recordMasterGiven] true (null when the nodes agree it is absent). Then: absent or revoked pays untagged, a
     * suspended tenancy is CONTRACT_REJECTED, a record that does not match is VALIDATION, and a live membership must
     * be named by the caller (VALIDATION).
     */
    @JvmStatic
    @JvmOverloads
    fun payInvoicePayerTenancy(
        invoice: GsonObject,
        payer: String,
        payerDoc: GsonObject?,
        at: Long,
        named: String? = null,
        recordMasterGiven: Boolean = false,
        recordMaster: GsonObject? = null,
    ): PayInvoicePayer {
        if (named != null) return PayInvoicePayer(tenantId = named, named = true)
        val tm = liveRecord(payerDoc, at) ?: return PayInvoicePayer()
        val own = payString(invoice, "tenantId")?.takeIf { PAY_HEX64.matches(it) }
        if (own != null && payString(tm, "h") == TenantTag.tenantMemberHash(GsonObject().also { it.addProperty("tenantId", own) }, payer)) {
            return PayInvoicePayer(tenantId = own)
        }
        val m = membershipMasterOf(tm)
        fun refuse(code: VarnirErrorCode, message: String) = PayInvoicePayer(error = PayInvoiceRefusal(code, message))
        if (m == null) {
            return refuse(
                VarnirErrorCode.VALIDATION,
                "This identity belongs to a tenancy that its membership record does not name, and a member's payment " +
                    "carries its tenancy's tag: pass tenant: {id} naming that tenancy. Nothing was signed.",
            )
        }
        if (!recordMasterGiven) return PayInvoicePayer(lookup = m)
        val rm = recordMaster
        if (rm == null || payString(rm, "kind") != "varnir.tenant" || payString(rm, "tenantId") != m) return PayInvoicePayer()
        if (payString(tm, "h") != TenantTag.tenantMemberHash(rm, payer)) {
            return refuse(
                VarnirErrorCode.VALIDATION,
                if (m == own) {
                    "This identity's membership record names this invoice's tenancy but does not match it (it may be out " +
                        "of date): join the tenancy again, or pay the invoice's address on L1. Nothing was signed."
                } else {
                    "This identity's membership record names tenancy $m but does not match it (it may be out of date): " +
                        "join the tenancy again, or pay the invoice's address on L1. Nothing was signed."
                },
            )
        }
        val revokedBefore = safeInt(rm.get("revokedBefore")) ?: BigInteger.ZERO
        val issued = safeInt(tm.get("issued"))
        if (issued == null || issued <= revokedBefore) return PayInvoicePayer()
        if (truthyJson(rm.get("suspended"))) return refuse(VarnirErrorCode.CONTRACT_REJECTED, suspendedMessage(m))
        val parentId = payString(rm, "parentId")
        return refuse(
            VarnirErrorCode.VALIDATION,
            "This identity belongs to tenancy $m${if (parentId != null) " (a sub-tenancy of $parentId)" else ""}, not the " +
                "invoice's, and a member's payment carries its own tenancy's tag: pass tenant: {id: '$m'} to pay as its " +
                "member. Nothing was signed.",
        )
    }

    private fun truthyJson(v: JsonElement?): Boolean {
        if (v == null || v.isJsonNull) return false
        if (!v.isJsonPrimitive) return true
        val p = v.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isString -> p.asString.isNotEmpty()
            else -> p.asBigDecimal.signum() != 0
        }
    }

    /**
     * The refusal for a caller that cannot name a tenancy or show a member's fee (`payInvoice(asMember = REFUSE)`), or
     * null: a payer with a live membership record at [at]. Read from the payer's own document only.
     */
    @JvmStatic
    fun payInvoiceMemberHereProblem(payerDoc: GsonObject?, at: Long): PayInvoiceRefusal? {
        val tm = liveRecord(payerDoc, at) ?: return null
        val m = membershipMasterOf(tm)
        return PayInvoiceRefusal(
            VarnirErrorCode.VALIDATION,
            "This identity belongs to ${if (m != null) "tenancy $m" else "a tenancy"}; paying invoices from the balance " +
                "as a tenancy member is not available here yet. Pay the invoice's address on L1. Nothing was signed.",
        )
    }

    /**
     * The key and approval refusals of paying an invoice (decision Q4), or null: a payment that names a tenancy (a
     * tenancy invoice, or a member payer's tag) is never raised for a co-signer's or the treasury's approval, so it is
     * refused before signing when it would be. An untagged payment of a hub invoice is not checked. [key] null: the
     * retryable NODE_UNREACHABLE. A key with a spending policy cannot send a tagged payment at all.
     *
     * [tagFreeOn] (M-B, the held-fee decision for policy members): with tag-free tenancy fees on, the
     * ledger takes a member's TAGGED payment from a key with a spending policy (the policy measures amount plus fee) and
     * raises one that needs approval with the payer's tenancy fee held in escrow on the proposal, so neither is refused
     * here. Off (the default, and whenever the switch could not be read), both are refused as before. An untagged
     * payment of a tenancy invoice is refused either way.
     */
    @JvmStatic
    @JvmOverloads
    fun payInvoiceApprovalProblem(
        payerDoc: GsonObject?,
        key: PayInvoiceKey?,
        network: String,
        token: String,
        amount: String,
        tagged: Boolean,
        tenancyInvoice: Boolean,
        tagFreeOn: Boolean = false,
    ): PayInvoiceRefusal? {
        if (!tagged && !tenancyInvoice) return null
        if (key == null) {
            return PayInvoiceRefusal(
                VarnirErrorCode.NODE_UNREACHABLE,
                "this client's key was not found among the identity's ledger keys, so whether the payment needs " +
                    "approval is unknown. Nothing was signed. Try again.",
            )
        }
        val restrictions = payerDoc?.get("restrictions")?.takeIf { it.isJsonObject }?.asJsonObject
        val entry = if (key.hash != null) restrictions?.get(key.hash)?.takeIf { it.isJsonObject }?.asJsonObject else null
        val policy = entry?.get("policy")?.takeIf { it.isJsonObject }?.asJsonObject ?: key.policy
        val held = tagged && tagFreeOn
        if (tagged && policy != null && !held) {
            return PayInvoiceRefusal(
                VarnirErrorCode.VALIDATION,
                "a key with a spending policy cannot send a payment tagged with its tenancy (the ledger refuses it): " +
                    "pay with the identity's owner key, or pay the invoice's address on L1. Nothing was signed.",
            )
        }
        if (!held && orderNeedsApproval(payerDoc, key.stake, policy, network, token, amount)) {
            return PayInvoiceRefusal(
                VarnirErrorCode.VALIDATION,
                "this payment needs a co-signer's or the treasury's approval, and a payment that names a tenancy " +
                    "(${if (tenancyInvoice) "a tenancy invoice" else "the payer's tenancy tag"}) cannot be raised for " +
                    "approval: pay with the identity's owner key, or pay the invoice's address on L1. Nothing was signed.",
            )
        }
        return null
    }

    /**
     * About the most a payment of [gross] (raw units) pays the invoice's tenancy as its service fee, on the invoice's
     * own snapshot terms ([fees]; null for a hub invoice: "0"): bps of the gross rounded down, at least the minimum,
     * plus the flat part, and at most half the gross (the TypeScript `invoiceQuote`).
     */
    @JvmStatic
    fun invoiceServiceFee(fees: GsonObject?, gross: String): String {
        if (fees == null) return "0"
        val a = BigInteger(gross)
        val t = fees.get("service")?.takeIf { it.isJsonObject }?.asJsonObject
        val bps = integerOf(t?.get("bps"))
        val min = t?.get("min").feeDigits()
        val flat = t?.get("flat").feeDigits()
        val fee = if (t == null || bps == null || min == null || flat == null) {
            BigInteger.ZERO
        } else {
            var base = a.multiply(bps).divide(BigInteger.valueOf(10000))
            if (base < BigInteger(min)) base = BigInteger(min)
            base.add(BigInteger(flat))
        }
        return fee.min(a.divide(BigInteger.TWO)).toString()
    }
}

/** A refusal before anything is signed: the SDK error [code] and its [message]. */
data class PayInvoiceRefusal(val code: VarnirErrorCode, val message: String)

/** What a payment is built from, read off the invoice document. [key] is the wallet-index key when it is a string. */
data class PayInvoiceFields(
    val wallet: String,
    val creator: String,
    val network: String,
    val token: String,
    val amount: String,
    val key: String?,
    /** How the invoice is paid: hub, tenancy (names the creator's shard) or malformed (a tenancy invoice paid fee-free). */
    val kind: PayInvoiceKind = PayInvoiceKind.HUB,
    /** The invoice's tenancy and the fee terms it snapshotted ([PayInvoiceKind.TENANCY] only). */
    val tenantId: String? = null,
    val fees: GsonObject? = null,
)

/** The result of [Invoices.payInvoiceDocProblem]: exactly one of [refusal] and [fields]. */
data class PayInvoiceDocCheck(val refusal: PayInvoiceRefusal?, val fields: PayInvoiceFields?)

/**
 * What [Invoices.payInvoicePayerTenancy] decided: an [error], a [lookup] (the tenancy master to read and ask again
 * with), or the answer: [tenantId] (null for an untagged payer) and whether the caller [named] it.
 */
data class PayInvoicePayer(
    val tenantId: String? = null,
    val named: Boolean = false,
    val lookup: String? = null,
    val error: PayInvoiceRefusal? = null,
)

/** The signing key a payment is judged by: its [stake], [hash] (what `restrictions` are keyed by) and listed [policy]. */
data class PayInvoiceKey(val stake: Int, val hash: String?, val policy: GsonObject?)
