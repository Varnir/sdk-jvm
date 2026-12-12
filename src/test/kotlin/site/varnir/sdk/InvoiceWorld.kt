package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.time.Duration

internal typealias Doc = MutableMap<String, Any?>

/** A wallet as the gateway lists it: `{network, id, address, key_method}`. */
internal data class ListedWallet(val id: String, val network: String, val address: String, val keyMethod: String)

/** One scanner POST the world saw. */
internal class ApiPost(val method: String, val path: String, val headers: Set<String>, val body: JsonObject)

/**
 * A faithful fake of the world a ledger invoice talks to, at the SDK's transport seams: the ledger nodes
 * (`sendOnce`, `postStream`), the gateways (`gatewayExchange`) and the scanner (`apiExchange`). Signing, the node
 * walk, the commit rule and the quorum read are the real code.
 *
 * What makes it faithful (the plan's section 6b): every claim hands out a NEW wallet id; a switch keeps a claimed
 * wallet out of the wallet list (the index is asynchronous); the contract's own `INVOICE_AMOUNT_TAKEN <n>` and
 * `INVOICE_WALLET_FULL` are enforced on commit; every read serialises the stream afresh (a fresh copy, so a held
 * reference never sees later commits); and a commit is applied only when the fake ledger commits. A transaction's
 * umid is sha256 of its `$tx` bytes as sent (Activeledger at build 51103 or more), and a `$tx` already committed is
 * refused with "Transaction Exists", as the nodes do: an identical rebuilt create makes no second invoice.
 */
internal class InvoiceWorld(private val identity: String, val config: NetworkConfig = VarnirNetworks.get()) : Transport() {

    private val gson: Gson = GsonBuilder().serializeNulls().create()
    private val nodes get() = config.ledgerNodes

    /** The Invoices-contract envelopes that were submitted, parsed, one per call. */
    val sent = mutableListOf<JsonObject>()

    /** The same envelopes as the exact bytes that went to the node. */
    val sentBodies = mutableListOf<String>()

    /** The umids the fake ledger committed, in order. */
    val committed = mutableListOf<String>()

    /** One ledger refusal per submit, then commit. */
    val refusals = ArrayDeque<String>()

    /** Stream id to its state document. Mutate it as the ledger would. */
    val streams = LinkedHashMap<String, Doc>()

    /** The wallets the gateway lists. */
    val listed = mutableListOf<ListedWallet>()

    /** The chain of every wallet claimed from the pool, in order. */
    val claimed = mutableListOf<String>()

    val api = mutableListOf<ApiPost>()
    val apiRefusals = ArrayDeque<String>()
    var apiResponse: String = """{"id":"x","url":"/pay/x"}"""

    /** Commit the create (recorded in the wallet and as an invoice stream) and then lose the reply on every node. */
    var loseReply = 0

    /** The refusal comes after an earlier node's transport failure (`afterTransportFailure`). */
    var refusalsAfterTransportFailure = false

    /** A committed create whose reply carries no `$umid`. */
    var noUmid = false

    /** Every stream id asked of a node, in order. */
    val reads: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())

    /**
     * Commit the create, then refuse it with this message (another node's answer to our own committed
     * transaction); [commitThenAfter] marks the refusal as following a transport failure.
     */
    var commitThen: String? = null
    var commitThenAfter = false

    /** Streams that cannot be read from now on. */
    val unreadable = mutableSetOf<String>()

    /** A claimed wallet is not in the wallet list yet (the wallet index is asynchronous). */
    var listLag = false

    /** Only these nodes answer a stream read (null: all of them). */
    var readableNodes: Set<String>? = null

    /** The gateways serve `/console/stream/<id>` from [streams] (what a gateway fallback would read). */
    var gatewayServesStreams = false

    /** The next claimed wallet reads as absent from the nodes this many times after AssignOwner commits. */
    var claimLagReads = 0

    /** The owner the next AssignOwner leaves on the claimed wallet's document (null: the identity). */
    var claimOwner: String? = null
    private val lagging = HashMap<String, Int>()

    var claimIds = listOf("c3".repeat(32), "c4".repeat(32), "c5".repeat(32))

    /** The token registry as the ledger nodes serve it: ledger network to address to `{symbol, decimals}`. */
    var tokens: Map<String, Map<String, Map<String, Any?>>> = emptyMap()

    /** What the gateway's token endpoints serve instead of [tokens] (null: the same), for a lying or stale gateway. */
    var gatewayTokens: Map<String, Map<String, Map<String, Any?>>>? = null

    /** The registry stream is unreadable from the nodes. */
    var registryUnreadable = false

    /** The next claimed wallet's document shows no owner for this many reads after AssignOwner commits. */
    var claimOwnerLagReads = 0
    private val unowned = HashMap<String, Int>()

    /** Runs at the start of every submit to the Invoices contract, before the world decides its answer. */
    var beforeCall: ((JsonObject) -> Unit)? = null

    private var assigns = 0
    private var claimCursor = 0
    private var plan: Plan = Plan.Drop

    private sealed class Plan {
        object Drop : Plan()
        class Reply(val json: String, val afterTransportFailure: Boolean = false, val reject: Boolean = false) : Plan()
    }

    // -- helpers for building the world -------------------------------------------------------------------------

    fun walletDoc(wid: String, extra: Map<String, Any?> = emptyMap()): Doc =
        linkedMapOf<String, Any?>("owner" to identity, "network" to "niles", "address" to "addr-${wid.take(2)}").also { it.putAll(extra) }

    @Suppress("UNCHECKED_CAST")
    fun openIndex(wid: String): MutableMap<String, Any?> =
        streams.getValue(wid).getOrPut("openInvoices") { LinkedHashMap<String, Any?>() } as MutableMap<String, Any?>

    fun jsonOf(value: Any?): String = gson.toJson(value)

    private fun rejection(message: String) =
        """{"${'$'}summary":{"total":4,"vote":0,"commit":0,"errors":[${gson.toJson(message)}]}}"""

    private fun committed(umid: String?) =
        if (umid == null) """{"${'$'}summary":{"vote":3,"commit":1}}"""
        else """{"${'$'}umid":"$umid","${'$'}summary":{"vote":3,"commit":1},"${'$'}streams":{"new":[]}}"""

    // -- the ledger ---------------------------------------------------------------------------------------------

    /** The node each send entered at, in order. */
    val firstNodes = mutableListOf<String>()

    private var lastBody: String? = null
    private val visited = mutableSetOf<String>()

    override fun sendOnce(baseUrl: String, path: String, body: String): String {
        // A new send starts at whichever node its walk picks first (a tenancy write enters at its family's node):
        // a new body, or a node this body already reached, is a new send.
        val first = body != lastBody || baseUrl in visited
        if (first) {
            firstNodes.add(baseUrl)
            plan = begin(body)
            lastBody = body
            visited.clear()
        }
        visited.add(baseUrl)
        return when (val p = plan) {
            is Plan.Drop -> throw IOException("simulated: no node answered")
            is Plan.Reply -> {
                if (p.afterTransportFailure && first) throw IOException("simulated: the first node failed")
                p.json
            }
        }
    }

    private fun begin(body: String): Plan {
        val envelope = JsonParser.parseString(body).asJsonObject
        val tx = envelope.getAsJsonObject("\$tx")
        val contract = tx.get("\$contract").asString
        if (contract.startsWith(config.contract("assignOwner"))) {
            val wid = tx.getAsJsonObject("\$o").getAsJsonObject("wallet").get("\$stream").asString
            // A pool wallet may exist unowned before the claim: the assignment is what sets the owner.
            streams.getOrPut(wid) { walletDoc(wid) }["owner"] = claimOwner ?: identity
            if (claimOwnerLagReads > 0) unowned[wid] = claimOwnerLagReads
            if (claimLagReads > 0) lagging[wid] = claimLagReads
            if (!listLag) listed.add(ListedWallet(wid, "TRX-NILE", "addr-${wid.take(2)}", "standard"))
            return Plan.Reply(committed("assign-${++assigns}"))
        }
        sent.add(envelope)
        sentBodies.add(body)
        beforeCall?.invoke(tx)
        if (refusals.isNotEmpty()) return Plan.Reply(rejection(refusals.removeFirst()), refusalsAfterTransportFailure, true)
        // The umid is the hash of the `$tx` bytes exactly as sent (the envelope is `{"$sigs":...,"$tx":...}`).
        val txBytes = body.substring(body.indexOf("\"\$tx\":") + 6, body.length - 1)
        val umid = java.security.MessageDigest.getInstance("SHA-256").digest(txBytes.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (umid in committed) return Plan.Reply(rejection("Transaction Exists : $umid"), false, true)
        enforce(tx)?.let { return Plan.Reply(rejection(it), false, true) }
        committed.add(umid)
        commit(tx, umid)
        commitThen?.let { message ->
            commitThen = null
            return Plan.Reply(rejection(message), commitThenAfter, true)
        }
        if (loseReply > 0) {
            loseReply--
            return Plan.Drop
        }
        return Plan.Reply(committed(if (noUmid) null else umid))
    }

    /** What the ledger does with a committed create: the wallet's open entry and the invoice stream. */
    private fun commit(tx: JsonObject, umid: String) {
        if (tx.get("\$entry").asString == "payinvoice") {
            val iid = tx.getAsJsonObject("\$o").getAsJsonObject("invoice").get("\$stream").asString
            streams[iid]?.let { it["state"] = "paid"; it["paidBy"] = identity }
            return
        }
        if (tx.get("\$entry").asString != "create") return
        val wid = tx.getAsJsonObject("\$o").getAsJsonObject("wallet").get("\$stream").asString
        val inv = tx.getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("invoice")
        val iid = Invoices.idOf(umid)
        streams.getOrPut(wid) { walletDoc(wid) }
        openIndex(wid)[Invoices.indexKey(inv.get("network").asString, inv.get("token").asString, inv.get("amount").asString)] =
            linkedMapOf("invoiceId" to iid, "expires" to inv.get("expires").asLong)
        streams[iid] = linkedMapOf(
            "kind" to "varnir.invoice", "state" to "open", "creator" to identity, "wallet" to wid, "umid" to umid,
            "network" to inv.get("network").asString, "token" to inv.get("token").asString,
            "amount" to inv.get("amount").asString, "expires" to inv.get("expires").asLong,
        )
    }

    /** The contract's own refusals, so a test cannot sign what the ledger would refuse. */
    private fun enforce(tx: JsonObject): String? {
        if (tx.get("\$entry").asString != "create") return null
        val wid = tx.getAsJsonObject("\$o").getAsJsonObject("wallet").get("\$stream").asString
        val inv = tx.getAsJsonObject("\$i").getAsJsonObject("owner").getAsJsonObject("invoice")
        if (streams[wid]?.get("owner") != identity) return "Invoices - the wallet is not owned by the creator"
        val now = System.currentTimeMillis()
        @Suppress("UNCHECKED_CAST")
        val open = ((streams[wid]?.get("openInvoices") as? Map<String, Map<String, Any?>>) ?: emptyMap())
            .filterValues { (it["expires"] as Long) > now }
        val network = inv.get("network").asString
        val token = inv.get("token").asString
        val amount = inv.get("amount").asString
        if (Invoices.indexKey(network, token, amount) in open) {
            var next = java.math.BigInteger(amount).add(java.math.BigInteger.ONE)
            while (Invoices.indexKey(network, token, next.toString()) in open) next = next.add(java.math.BigInteger.ONE)
            return "Invoices - INVOICE_AMOUNT_TAKEN $next: an open invoice on this wallet already asks for $amount"
        }
        if (open.size >= 20) return "Invoices - INVOICE_WALLET_FULL: this wallet already has 20 open invoices"
        return null
    }

    // -- the ledger nodes' stream reads -------------------------------------------------------------------------

    override fun postStream(baseUrl: String, body: String, timeout: Duration): Pair<Int, String> {
        val wanted = JsonParser.parseString(body).asJsonObject.getAsJsonArray("\$streams").map { it.asString }
        val ids = wanted.filter { !it.endsWith(":stream") }
        reads.addAll(ids)
        if (ids.any { it in unreadable } || (registryUnreadable && config.tokenRegistryStream in ids)) {
            throw IOException("simulated: unreadable")
        }
        if (readableNodes?.contains(baseUrl) == false) throw IOException("simulated: node down")
        val out = mutableListOf<Any?>()
        for (id in ids) {
            val doc = if (id == config.tokenRegistryStream) linkedMapOf<String, Any?>("tokens" to tokens) else (streams[id] ?: continue)
            synchronized(lagging) {
                val left = lagging[id] ?: 0
                if (left > 0) { lagging[id] = left - 1; null } else doc
            } ?: continue
            val shown = synchronized(unowned) {
                val left = unowned[id] ?: 0
                if (left > 0) { unowned[id] = left - 1; true } else false
            }
            out.add(linkedMapOf<String, Any?>("_id" to id, "_rev" to "1-a").also { it.putAll(doc); if (shown) it.remove("owner") })
            out.add(linkedMapOf("_id" to "$id:stream", "_rev" to "1-m", "umid" to "u-$id"))
        }
        // Serialised afresh on every read: a copy nobody else holds.
        return 200 to gson.toJson(out)
    }

    // -- the gateways -------------------------------------------------------------------------------------------

    /** The stream id a gateway path names (`:stream` arrives percent-encoded). */
    private fun decodedStream(suffix: String): String =
        java.net.URLDecoder.decode(suffix.removePrefix("/console/stream/"), Charsets.UTF_8)

    override fun gatewayExchange(baseUrl: String, suffix: String, body: String?): Pair<Int, String> {
        when {
            suffix == "/users/$identity/wallets" ->
                return 200 to gson.toJson(
                    listed.map { linkedMapOf("network" to it.network, "id" to it.id, "address" to it.address, "key_method" to it.keyMethod) },
                )
            suffix.startsWith("/pregen-pool/claim/") -> {
                val chain = suffix.removePrefix("/pregen-pool/claim/").substringBefore('/')
                val id = claimIds[claimCursor++]
                claimed.add(chain)
                return 200 to gson.toJson(linkedMapOf("id" to id, "address" to "addr-${id.take(2)}", "key_method" to "standard"))
            }
            gatewayServesStreams && suffix.startsWith("/console/stream/") && streams.containsKey(decodedStream(suffix)) ->
                return 200 to gson.toJson(streams.getValue(decodedStream(suffix)))
            suffix == "/console/stream/${config.tokenRegistryStream}" ->
                return 200 to gson.toJson(linkedMapOf("tokens" to (gatewayTokens ?: tokens)))
        }
        return 200 to "{}"
    }

    // -- the scanner --------------------------------------------------------------------------------------------

    override fun apiExchange(method: String, url: String, headers: Map<String, String>, body: String?, timeout: Duration): ApiAnswer {
        if (apiRefusals.isNotEmpty()) return ApiAnswer(400, """{"error":${gson.toJson(apiRefusals.removeFirst())}}""")
        api.add(ApiPost(method, url.removePrefix(config.apiBaseUrl.trimEnd('/')), headers.keys.toSet(), JsonParser.parseString(body!!).asJsonObject))
        return ApiAnswer(200, apiResponse)
    }
}
