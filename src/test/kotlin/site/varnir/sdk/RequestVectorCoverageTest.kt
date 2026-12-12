package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.activeledger.sdk.json.JsonObject as LedgerObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every method `requests.json` records must be DRIVEN here, or named in
 * [UNPORTED] with a reason. A recorded method that is neither fails, and so
 * does a STALE entry (named in [UNPORTED] but driven, or no longer recorded):
 * an unported method must not pass in silence, and a gap must be visible in the
 * source rather than absent from it.
 *
 * `requests.json` is generated FROM the reference client by stubbing `fetch`:
 * the stub REFUSES every request except a few it answers on purpose (the
 * by-address lookup, the held-transfer and order-proposal reads, the scripted
 * reads below), so a method's record is its requests up to the first refusal,
 * with identical requests deduplicated. This test replays that: each method
 * runs against a [ScriptedTransport] whose gateways and nodes are dead except
 * for the same answers, every request is recorded, identical ones are
 * deduplicated, and the sequence is compared - verb, base, path, body (field
 * order included, with the run-varying fields placeholdered the way the
 * generator does) and header names.
 */
class RequestVectorCoverageTest {

    /**
     * Recorded methods this port does not drive, each with its reason. Empty:
     * every recorded method is driven. (The other ports' equivalents list the
     * methods they have not ported yet; nothing here is waiting.)
     */
    private val UNPORTED: Map<String, String> = emptyMap()

    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"
    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val publicKey = "0x02a1633cafcc01ebfb6d78e39f687a1f0995c62fc95f51ead10a02ee0be551b5dc"
    private val apiPrivateKey = "0x" + "11".repeat(32)
    private val gateway = "https://gateway.test"
    private val api = "https://api.test"
    private val externalAddress = "TLyqzVGLV1srkB7dToTAEqgDSfPtXRJZYH"
    private val varnirAddress = "TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7"
    private val varnirWallet = "WALLETSTREAM1"
    private val chain = "niles"
    private val expire = 1800000000000L
    private val checkId = "0123456789abcdef0123456789abcdef"
    private val speedMethod = "send.toExternalAddress.speed"
    private val speedUmid = "c0ffee".padEnd(64, '0')
    private val tenantsContract = "d".repeat(64)
    private val tenantMaster = "e".repeat(64)
    private val holdCode = "abcd-efgh-jkmn-pqrs"

    private val ownWire: String = Keys.onWirePublicKey(Signing.publicKeyForPrivateKey(privateKey))
    private val ownerMeta = """{"authorities":[{"public":"$ownWire","type":"secp256k1","stake":100,"label":"owner"}]}"""
    private val treasuryMeta = """{"authorities":[{"public":"$ownWire","type":"secp256k1","stake":80,"label":"treasury"}]}"""
    private val meta = "/console/stream/$identity%3Astream"
    private val state = "/console/stream/$identity"

    private val holdUntil = "2099-01-01T00:00:00.000Z"
    private val holdL1Doc = """{"toAddress":"$externalAddress","wallet":"$varnirWallet","hold":{"id":"HOLDL1","kind":"l1","reason":"new-address","state":"held","until":"$holdUntil","failedAttempts":1}}"""
    private val holdL2Doc = """{"to":"$other","hold":{"id":"HOLDL2","kind":"l2","reason":"new-address","state":"held","until":"$holdUntil","failedAttempts":0}}"""

    private val heldTransferDoc = """{"requiresTreasury":true,"umid":"UMIDRAISE","entry":"transfer",""" +
        """"request":{"${'$'}stream":"$identity","network":"TRX-NILE","token":"#native","amount":"1500000"},""" +
        """"recipient":{"stream":"$other","wallet":"$varnirWallet","toAddress":"$varnirAddress"},""" +
        """"proposedBy":"${"f".repeat(64)}","expiresAt":"2099-01-01T00:00:00.000Z"}"""

    private val orderProposalDoc = """{"kind":"swap-order","umid":"UMIDPROPOSE","identity":"$identity","order":{"maker":"$identity",""" +
        """"give":{"network":"TRX-NILE","token":"#native","amount":"1500000"},"want":{"network":"TRX-NILE","token":"#native","amount":"1500000"},""" +
        """"expire":1800000000000,"salt":"aa"},"sig":"SIG","orderHash":"ORDERHASH","proposedBy":"${"f".repeat(64)}",""" +
        """"at":"2026-10-02T12:00:00.000Z","expiresAt":"2099-01-01T00:00:00.000Z","confirmations":{}}"""

    /** The reads the generator answers on purpose, per method (its SCRIPTED_READS and the two special cases). */
    private val scriptedReads: Map<String, Map<String, String>> = mapOf(
        "speedUpTransfer.l1" to mapOf(meta to ownerMeta, state to """{"restrictions":{}}""", "/console/stream/HOLDL1" to holdL1Doc),
        "speedUpTransfer.l2" to mapOf(meta to ownerMeta, state to """{"restrictions":{}}""", "/console/stream/HOLDL2" to holdL2Doc),
        "cancelHeldTransfer" to mapOf("/console/stream/HOLDL1" to holdL1Doc),
        "setWithdrawalHold.off" to mapOf(meta to ownerMeta, state to """{"restrictions":{}}"""),
        "confirmTransfer.heldTransfer" to mapOf("/console/stream/PROPXFER" to heldTransferDoc, meta to treasuryMeta, state to """{"restrictions":{}}"""),
        "approveOrder" to mapOf("/console/stream/PROPORDER" to orderProposalDoc, meta to treasuryMeta, state to """{"restrictions":{}}"""),
        "voidOrderProposal" to mapOf("/console/stream/PROPORDER" to orderProposalDoc, meta to treasuryMeta, state to """{"restrictions":{}}"""),
    )

    // -- the recorded vectors -------------------------------------------------

    private val vectors: JsonObject = javaClass.classLoader.getResourceAsStream("requests.json")
        ?.reader()?.readText()?.let { Gson().fromJson(it, JsonObject::class.java) }
        ?: error("requests.json missing - it is copied from the Python SDK at build time")

    private class Entry(
        val method: String,
        val verb: String,
        val base: String,
        val path: String,
        val body: String?,
        val headers: List<String>,
        val apiKeyHeader: String?,
    ) {
        /** Equal requests are one record, as the generator deduplicates them. */
        fun key() = listOf(method, verb, base, path, body, headers, apiKeyHeader).toString()
        override fun toString() = "$verb $base $path${if (body != null) " $body" else ""} ${headers}"
    }

    private fun placeholder(text: String) = text.replace(identity, "{identity}").replace(other, "{other}")

    /** The generator's `normalise`: the fields that change every run become placeholders; key order is kept. */
    private fun normalise(value: JsonElement, key: String? = null): JsonElement = when {
        key == "\$sigs" && value.isJsonObject -> JsonObject().apply { value.asJsonObject.keySet().forEach { addProperty(it, "{sig}") } }
        key == "\$expire" || key == "expire" || key == "expireMs" -> com.google.gson.JsonPrimitive("{expire}")
        key == "salt" -> com.google.gson.JsonPrimitive("{salt}")
        key == "sig" -> com.google.gson.JsonPrimitive("{sig}")
        key == "orderHash" -> com.google.gson.JsonPrimitive("{orderHash}")
        value.isJsonObject -> JsonObject().apply { value.asJsonObject.entrySet().forEach { (k, v) -> add(k, normalise(v, k)) } }
        value.isJsonArray -> JsonArray().apply { value.asJsonArray.forEach { add(normalise(it)) } }
        else -> value
    }

    private val compact = com.google.gson.GsonBuilder().disableHtmlEscaping().create()

    private fun bodyString(body: String?): String? {
        if (body == null) return null
        val parsed = try {
            JsonParser.parseString(placeholder(body))
        } catch (_: Exception) {
            return placeholder(body)
        }
        return compact.toJson(normalise(parsed))
    }

    private fun recorded(): Map<String, List<Entry>> {
        val out = LinkedHashMap<String, MutableList<Entry>>()
        for (element in vectors.getAsJsonArray("requests")) {
            val r = element.asJsonObject
            out.getOrPut(r.get("method").asString) { mutableListOf() }.add(
                Entry(
                    r.get("method").asString,
                    r.get("verb").asString,
                    r.get("base").asString,
                    r.get("path").asString,
                    r.get("body")?.let { compact.toJson(normalise(it)) },
                    r.getAsJsonArray("headers")?.map { it.asString }?.sorted() ?: emptyList(),
                    r.get("apiKeyHeader")?.asString,
                ),
            )
        }
        return out
    }

    // -- driving --------------------------------------------------------------

    private inner class Run(val method: String) {
        val config: NetworkConfig = VarnirNetworks.get()
            .pointedAt(ledgerNodes = listOf("https://ledger.test"), gateways = listOf(gateway), apiBaseUrl = api)
        val transport: ScriptedTransport

        init {
            val reads = (scriptedReads[method] ?: emptyMap()).mapValues { listOf(Reply(200, it.value)) }.toMutableMap()
            transport = ScriptedTransport(
                apiBase = api,
                reads = reads,
                ledgerHandler = { body ->
                    if (method == speedMethod && body.contains("\$tx")) {
                        """{"${'$'}umid":"$speedUmid","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[],"updated":[]}}"""
                    } else {
                        null
                    }
                },
                // send()'s one lookup: a Varnir wallet's address is 200 (owned by `other`), anything else 404.
                gatewayOverride = { path ->
                    when {
                        path.startsWith("/wallets/by-address/") && path.endsWith("/$varnirAddress") ->
                            Reply(200, """{"id":"$varnirWallet","owner":"$other"}""")
                        path.startsWith("/wallets/by-address/") -> Reply(404, """{"error":"not found"}""")
                        else -> null
                    }
                },
            )
        }

        fun client(key: String? = privateKey, config: NetworkConfig = this.config): VarnirClient {
            val c = VarnirClient(identity = identity, config = config, privateKey = key, transport = transport)
            c.withdrawalSpeedRetryDelayMs = 0
            c.createdStreamRetryDelaysMs = listOf(0)
            c.walletCheckRetryDelayMs = 0
            return c
        }

        fun entries(): List<Entry> {
            val seenEntries = transport.seen.map {
                Entry(
                    method,
                    it.verb,
                    // The generator tells the bases apart by path prefix; a ledger submit is a gateway-path POST there.
                    if (it.base == "api") "api" else "gateway",
                    placeholder(it.path),
                    bodyString(it.body),
                    it.headerNames.sorted(),
                    it.apiKeyHeader,
                )
            }
            val seen = HashSet<String>()
            return seenEntries.filter { seen.add(it.key()) }
        }
    }

    private fun leg() = OrderLeg(chain, "1.5")

    /** Calls [block], swallowing what it throws: the recorder's stub always refuses once it has written the request down. */
    private inline fun <T> recordedCall(block: () -> T): T? = try {
        block()
    } catch (_: Throwable) {
        null
    }

    /** One driver per recorded method. `signed` is shared: createOrder makes the order postOrder, fillOrder and matchOrders work from. */
    private fun drivers(): Map<String, (Run) -> Unit> {
        var signed: SignedOrder? = null
        var swap: SwapTx? = null
        val ids = listOf("AA".repeat(32), "bb".repeat(32), "aa".repeat(32))
        val apiPublic = Signing.publicKeyForPrivateKey(apiPrivateKey)
        val ownPublic = Signing.publicKeyForPrivateKey(privateKey)
        return mapOf<String, (Run) -> Unit>(
            "getIdentityStream" to { r -> r.client().getIdentityStream() },
            "identityExists" to { r -> r.client().identityExists() },
            "listTokens" to { r -> r.client().listTokens() },
            "getToken" to { r -> r.client().getToken("TRX-NILE", "0xabc") },
            "listTransactions" to { r -> r.client().listTransactions() },
            "getTransfer" to { r -> r.client().getTransfer("UMID123") },
            "getTransferProposal" to { r -> r.client().getTransferProposal("PROP123") },
            "listPendingApprovals" to { r -> r.client().listPendingApprovals() },
            "listLedgerKeys" to { r -> r.client().listLedgerKeys() },
            "getOrderBook" to { r -> r.client().getOrderBook() },
            "getDeposit" to { r -> r.client().getDeposit(chain, "TXHASH123") },
            "getBalances" to { r -> r.client().getBalances() },
            "listWallets" to { r -> r.client().listWallets() },
            "getWallet" to { r -> r.client().getWallet(chain) },
            "getWalletL1Balances" to { r -> r.client().getWalletL1Balances(chain) },
            "listInvoices" to { r -> r.client().listInvoices() },
            "getInvoice" to { r -> r.client().getInvoice("INV123") },
            "getWebhookSettings" to { r -> r.client().getWebhookSettings() },
            "send.toIdentity" to { r -> r.client().send(chain, "1.5", other) },
            "send.toExternalAddress" to { r -> r.client().send(chain, "1.5", externalAddress) },
            "send.toVarnirAddress" to { r -> r.client().send(chain, "1.5", varnirAddress) },
            "send.settlementL1" to { r -> r.client().send(chain, "1.5", varnirAddress, settlement = Settlement.L1) },
            "transferOnLedger" to { r -> r.client().transferOnLedger(chain, "1.5", other) },
            "send.toIdentity.ref" to { r -> r.client().send(chain, "1.5", other, ref = "inv-42") },
            "send.toIdentity.repeat" to { r -> r.client().send(chain, "1.5", other, ref = "inv-42", repeat = true) },
            "send.toExternalAddress.ref" to { r -> r.client().send(chain, "1.5", externalAddress, ref = "inv-42") },
            "send.toExternalAddress.speed" to { r -> r.client().send(chain, "1.5", externalAddress, speed = PayoutSpeed.INSTANT) },
            "transferOnLedger.ref" to { r -> r.client().transferOnLedger(chain, "1.5", other, ref = "inv-42") },
            "addKey" to { r -> r.client().addKey(AddKeyOptions(publicKey, KeyRole.PROPOSER)) },
            "removeKey" to { r -> r.client().removeKey(publicKey) },
            "setApprovalThreshold" to { r -> r.client().setApprovalThreshold("1000000") },
            "confirmTransfer" to { r -> r.client().confirmTransfer("PROP123") },
            "confirmTransfer.heldTransfer" to { r -> r.client().confirmTransfer("PROPXFER") },
            "voidTransfer" to { r -> r.client().voidTransfer("PROP123") },
            "createWallet" to { r -> r.client().createWallet(chain) },
            "createOrder" to { r -> signed = r.client().createOrder(leg(), leg(), expire) },
            "postOrder" to { r -> r.client().postOrder(signed!!) },
            "fillOrder" to { r -> r.client().fillOrder(counterOf(signed!!)) },
            "matchOrders" to { r -> r.client().matchOrders(signed!!, counterOf(signed!!)) },
            "marketOrder" to { r -> r.client().marketOrder(leg(), "TRX-NILE") },
            "cancelOrder" to { r -> r.client().cancelOrder("HASH1") },
            "pruneOrder" to { r -> r.client().pruneOrder("HASH1") },
            "getOrderProposal" to { r -> r.client().getOrderProposal("PROPORDER") },
            "listPendingOrderApprovals" to { r -> r.client().listPendingOrderApprovals() },
            "proposeOrder" to { r -> r.client().proposeOrder(leg(), leg(), expire) },
            "approveOrder" to { r -> r.client().approveOrder("PROPORDER") },
            "voidOrderProposal" to { r -> r.client().voidOrderProposal("PROPORDER") },
            "releaseOrderHold" to { r -> r.client().releaseOrderHold("HASH1") },
            "placeOrder" to { r -> r.client().placeOrder(leg(), leg(), expire) },
            "buildSwap" to { r ->
                swap = r.client().buildSwap(SwapLeg(identity, chain, "1.5"), SwapLeg(other, chain, "1.5"))
            },
            "submitSwap" to { r ->
                val c = r.client()
                c.submitSwap(c.signSwap(swap!!))
            },
            "createInvoice" to { r -> r.client().createScannerInvoice(listOf(externalAddress), "Invoice 1", "1.5") },
            "setWebhookUrl" to { r -> r.client().setWebhookUrl("https://example.test/hook") },
            "deleteWebhookUrl" to { r -> r.client().deleteWebhookUrl() },
            "getTransferHold" to { r -> r.client().getTransferHold("HOLDL1") },
            "getWithdrawalHoldSetting" to { r -> r.client().getWithdrawalHoldSetting() },
            "speedUpTransfer.l1" to { r -> r.client().speedUpTransfer("HOLDL1", holdCode) },
            "speedUpTransfer.l2" to { r -> r.client().speedUpTransfer("HOLDL2", holdCode) },
            "cancelHeldTransfer" to { r -> r.client().cancelHeldTransfer("HOLDL1") },
            "setWithdrawalHold.on" to { r -> r.client().setWithdrawalHold(true) },
            "setWithdrawalHold.off" to { r -> r.client().setWithdrawalHold(false) },
            "learnKnownAddresses" to { r -> r.client().learnKnownAddresses(ids, listOf("cc".repeat(32))) },
            "learnKnownAddresses.signOnly" to { r -> r.client().learnKnownAddresses(listOf("bb".repeat(32))) },
            "quoteWalletCheck" to { r -> r.client().quoteWalletCheck() },
            "quoteWalletCheck.deep" to { r ->
                r.client().quoteWalletCheck(QuoteWalletCheckOptions(WalletCheckDepth.DEEP, WalletCheckSize.MEDIUM, multisig = true, premium = true))
            },
            "listWalletChecks" to { r -> r.client().listWalletChecks() },
            "listWalletChecks.cursor" to { r -> r.client().listWalletChecks(5, "1700000000000.$checkId") },
            "getWalletCheck" to { r -> r.client().getWalletCheck(checkId) },
            "shareWalletCheck" to { r -> r.client().shareWalletCheck(checkId) },
            "revokeWalletCheckShare" to { r -> r.client().revokeWalletCheckShare(checkId) },
            "checkWallet" to { r -> r.client().checkWallet(CheckWalletOptions(externalAddress)) },
            "leaveTenant" to { r -> r.client(config = r.config.copy(contracts = r.config.contracts + ("tenants" to tenantsContract))).leaveTenant() },
            "leaveTenant.tenantId" to { r ->
                r.client(config = r.config.copy(contracts = r.config.contracts + ("tenants" to tenantsContract))).leaveTenant(tenantMaster)
            },
            "addKey.offledger" to { r ->
                r.client().addKey(AddKeyOptions(publicKey, KeyRole.OFFLEDGER, scopes = listOf("invoices:create", "webhooks:manage")))
            },
            "addKey.offledger.noScopes" to { r -> r.client().addKey(AddKeyOptions(publicKey, KeyRole.OFFLEDGER)) },
            "addKey.proposer.policy" to { r ->
                val rule = AssetRule(perTxMax = "1000000", periodCap = "9000000", windowMs = 86400000, coSignOver = null)
                val policy = SpendPolicy(
                    mapOf("TRX-NILE:#native" to rule),
                    coSignOver = "5000000",
                    recipients = listOf(other),
                    assetsAllowlisted = true,
                )
                r.client().addKey(AddKeyOptions(publicKey, KeyRole.PROPOSER, policy = policy))
            },
            "addKey.verifier" to { r -> r.client().addKey(AddKeyOptions(publicKey, KeyRole.VERIFIER)) },
            "addKey.dual.perAsset" to { r ->
                r.client().addKey(AddKeyOptions(publicKey, KeyRole.DUAL, approvalThresholds = mapOf("TRX-NILE.#native" to "0")))
            },
            "addKey.readonly.scopes" to { r ->
                r.client().addKey(AddKeyOptions(publicKey, KeyRole.READONLY, scopes = listOf("webhooks:manage"), type = "secp256k1"))
            },
            "useApiKey.setWebhookUrl" to { r ->
                r.transport.apiKeyLabels = mapOf(apiPublic to "{apiKey}", ownPublic to "{ownKey}")
                val c = r.client()
                c.useApiKey(KeyPairHex(apiPrivateKey, apiPublic))
                c.setWebhookUrl("https://example.test/hook")
            },
            "useApiKey.quoteWalletCheck" to { r ->
                r.transport.apiKeyLabels = mapOf(apiPublic to "{apiKey}", ownPublic to "{ownKey}")
                val c = r.client()
                c.useApiKey(KeyPairHex(apiPrivateKey, apiPublic))
                c.quoteWalletCheck()
            },
            "useOwnKey.setWebhookUrl" to { r ->
                r.transport.apiKeyLabels = mapOf(apiPublic to "{apiKey}", ownPublic to "{ownKey}")
                val c = r.client()
                c.useApiKey(KeyPairHex(apiPrivateKey, apiPublic))
                c.useOwnKey()
                c.setWebhookUrl("https://example.test/hook")
            },
        )
    }

    /** The same order from another maker: a maker cannot fill its OWN order, so the fill has to be of someone else's. */
    private fun counterOf(order: SignedOrder): SignedOrder {
        val copy = LedgerObject()
        for (key in order.order.keys) {
            if (key == "maker") copy.put(key, other) else copy.put(key, order.order.get(key)!!)
        }
        return SignedOrder(copy, order.sig, order.orderHash)
    }

    @Test
    fun `every recorded request is issued exactly as the reference issued it`() {
        val recorded = recorded()
        val drivers = drivers()
        val failures = mutableListOf<String>()

        for ((method, want) in recorded) {
            if (method !in drivers) {
                val reason = UNPORTED[method]
                if (reason == null) {
                    failures.add(
                        "requests.json records '$method' but nothing here drives it. Port it, or name it in UNPORTED " +
                            "with a reason - an unported method must not pass in silence.",
                    )
                }
                continue
            }
            if (method in UNPORTED) {
                failures.add("'$method' is named in UNPORTED ('${UNPORTED[method]}') but is driven here: remove the stale entry.")
                continue
            }
            val run = Run(method)
            recordedCall { drivers.getValue(method)(run) }
            val got = run.entries()
            val gotText = got.joinToString("\n  ")
            val wantText = want.joinToString("\n  ")
            if (got.size != want.size) {
                failures.add("$method: issued ${got.size} requests, the vector records ${want.size}:\n got\n  $gotText\n want\n  $wantText")
                continue
            }
            for ((i, w) in want.withIndex()) {
                val g = got[i]
                if (g.verb != w.verb || g.base != w.base || g.path != w.path) {
                    failures.add("$method request $i: sent ${g.verb} ${g.path} (${g.base}), the reference sends ${w.verb} ${w.path} (${w.base})")
                } else if (g.body != w.body) {
                    failures.add("$method request $i (${w.verb} ${w.path}) body differs:\n got  ${g.body}\n want ${w.body}")
                } else if (g.headers != w.headers) {
                    failures.add("$method request $i (${w.verb} ${w.path}) headers are ${g.headers}, the reference sends ${w.headers}")
                } else if (w.apiKeyHeader != null && g.apiKeyHeader != w.apiKeyHeader) {
                    failures.add("$method request $i signs with ${g.apiKeyHeader}, the reference signs with ${w.apiKeyHeader}")
                }
            }
        }

        // A driver for a method the file no longer records pins nothing; an UNPORTED entry for one is stale.
        for (method in drivers.keys) {
            if (method !in recorded) failures.add("a driver exists for '$method', which requests.json does not record: regenerate the vectors or drop the driver.")
        }
        for (method in UNPORTED.keys) {
            if (method !in recorded) failures.add("UNPORTED names '$method', which requests.json does not record: remove the stale entry.")
        }

        if (failures.isNotEmpty()) fail("${failures.size} problems:\n" + failures.joinToString("\n---\n"))
        assertTrue(recorded.isNotEmpty(), "a suite checking zero requests is worse than none")
        assertEquals(recorded.keys.size, drivers.keys.size + UNPORTED.keys.size)
    }
}
