package site.varnir.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject as GsonObject
import io.activeledger.sdk.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Transaction bytes must match TypeScript exactly.
 *
 * Key ORDER is the contract: the signature is over the serialised bytes, so a
 * reordered field is a transaction the ledger refuses with 1220 "Signature
 * Incorrect" - pointing at the key rather than at the field order that caused
 * it.
 *
 * Serialisation goes through Activeledger's own CanonicalJson, so what is
 * compared is genuinely end to end: upstream's serialiser, this port's field
 * order, TypeScript's expected bytes.
 */
class TransactionsTest {

    private val shapes: Map<String, String> = run {
        val stream = javaClass.classLoader.getResourceAsStream("core.json")
            ?: error("core.json missing - copied from the Python SDK at build time")
        Gson().fromJson(stream.reader(), GsonObject::class.java)
            .getAsJsonArray("txShapes")
            .associate {
                it.asJsonObject.get("name").asString to it.asJsonObject.get("canonical").asString
            }
    }

    private val fixedExpire = 1800000000000L
    private val ns = "varnir"
    private val id = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"

    @Test
    fun `onboard matches and omits entry`() {
        val tx = Transactions.onboard("0xabc", "secp256k1", "onboardcontract", ns, fixedExpire)
        assertEquals(shapes["onboard"], Transactions.canonical(tx))
        // Absent, not null and not "". Sending `$entry: null` is a different tx.
        assertTrue("\$entry" !in tx.keys)
    }

    @Test
    fun `send with a destination matches`() {
        val tx = Transactions.send(
            id, "TRX-NILE", "#native", "1000000", "TSC9KBw",
            "transfercontract", ns, fixedExpire,
        )
        assertEquals(shapes["send-with-to"], Transactions.canonical(tx))
    }

    @Test
    fun `send without a destination omits to entirely`() {
        // Emitting `"to": null` here produces a transaction that disagrees with
        // every other implementation about what the same payment is.
        val tx = Transactions.send(
            id, "TRX-NILE", "#native", "1000000", null,
            "transfercontract", ns, fixedExpire,
        )
        assertEquals(shapes["send-without-to"], Transactions.canonical(tx))
    }

    @Test
    fun `transfer on ledger is a different shape, not a variation`() {
        val tx = Transactions.transferOnLedger(
            id, "TRX-NILE", "#native", "1000000", "deadbeef",
            "transfercontract", ns, fixedExpire,
        )
        assertEquals(shapes["transfer-on-ledger"], Transactions.canonical(tx))
        assertTrue("\$r" !in tx.keys)
    }

    @Test
    fun `transfer on ledger with a wallet and toAddress matches - toAddress last in owner, wallet after stream in to`() {
        // send()'s address-routed ledger credit: `toAddress` goes LAST inside
        // `$i.owner` (after `amount`); `wallet` goes inside `$o.to` right
        // after `$stream`. Field order here is the contract - a port that
        // reorders either produces a transaction the ledger signs
        // differently.
        val tx = Transactions.transferOnLedger(
            id, "TRX-NILE", "#native", "1000000", "deadbeef",
            "transfercontract", ns, fixedExpire, wallet = "W", toAddress = "0xresolvable",
        )
        assertEquals(shapes["transfer-on-ledger-with-wallet"], Transactions.canonical(tx))
    }

    @Test
    fun `key change matches and omits entry`() {
        val roleInput = JsonObject().put(
            "add",
            JsonObject().put("public", "0xabc").put("type", "secp256k1"),
        )
        val tx = Transactions.keyChange(id, roleInput, "keyscontract", ns, fixedExpire)
        assertEquals(shapes["key-change"], Transactions.canonical(tx))
        assertTrue("\$entry" !in tx.keys)
    }

    @Test
    fun `expire is always the last key`() {
        // Assigned last in the reference, so it appends. Never written inline.
        val txs = listOf(
            Transactions.onboard("0xabc", "secp256k1", "c", ns),
            Transactions.send(id, "n", "t", "1", null, "c", ns),
            Transactions.keyChange(id, JsonObject().put("add", JsonObject()), "c", ns),
        )
        for (tx in txs) assertEquals("\$expire", tx.keys.last())
    }

    @Test
    fun `a fixed expiry reproduces identical bytes`() {
        // This IS the idempotency contract: same bytes, same umid, deduped by
        // the ledger instead of sent twice.
        val a = Transactions.send(id, "n", "t", "1", null, "c", ns, fixedExpire)
        val b = Transactions.send(id, "n", "t", "1", null, "c", ns, fixedExpire)
        assertEquals(Transactions.canonical(a), Transactions.canonical(b))
    }

    @Test
    fun `sigs are keyed by stream id, not by the i key`() {
        // Keying `$sigs` "owner" fails with "Input Signature Incorrect".
        val env = Transactions.envelope(JsonObject().put("\$contract", "c"), id, "sigbytes")
        assertEquals("sigbytes", env.getObject("\$sigs").getString(id))
        assertTrue("\$selfsign" !in env.keys)

        val onboardEnv = Transactions.envelope(
            JsonObject().put("\$contract", "c"), "otk", "sig", selfSign = true,
        )
        assertTrue("\$selfsign" in onboardEnv.keys)
    }

    @Test
    fun `envelope orders sigs before tx, matching TypeScript`() {
        // $sigs before $tx everywhere the TypeScript reference builds an
        // envelope ({$sigs, $tx} object literals, consistently). Envelope
        // order is not part of what gets signed (only $tx's bytes are), but a
        // byte-level request vector still pins it.
        //
        // NOTE: $selfsign is deliberately NOT asserted here. TS writes it
        // FIRST ({$selfsign, $sigs, $tx}, onboard's own literal); this port's
        // envelope() writes it LAST. That mismatch is pre-existing, out of
        // scope for this fix, and left unchanged.
        val env = Transactions.envelope(JsonObject().put("\$contract", "c"), id, "sigbytes")
        val keys = env.keys.toList()
        assertTrue(
            keys.indexOf("\$sigs") < keys.indexOf("\$tx"),
            "expected \$sigs before \$tx, got $keys",
        )
    }
}
