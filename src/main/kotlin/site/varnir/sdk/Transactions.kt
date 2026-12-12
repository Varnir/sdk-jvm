package site.varnir.sdk

import io.activeledger.sdk.json.CanonicalJson
import io.activeledger.sdk.json.JsonObject

/**
 * Building the `$tx` objects the ledger signs.
 *
 * See the SDK core contract, sections 1.4, 2.8 and 3.
 *
 * **Key order is the contract, not a style choice.** The signature is over the
 * serialised bytes, and upstream's [JsonObject] is backed by a LinkedHashMap,
 * so the order these functions `put` keys in IS the order that gets signed.
 * Moving one line produces a transaction the ledger refuses with 1220
 * "Signature Incorrect" - a message that says nothing about field order and
 * sends you looking at your key.
 *
 * Three rules a port gets wrong precisely by being reasonable:
 *
 * 1. **`$expire` is always appended LAST.** In the reference it is assigned
 *    onto an already-built object, which in JavaScript appends. Never put it
 *    in the middle.
 * 2. **`onboard` and key-change omit `$entry` ENTIRELY** - not null, not "".
 *    The key is absent.
 * 3. **An optional field that was not supplied is absent**, never
 *    present-and-null. `{"to": null}` and an omitted `to` serialise
 *    differently, so two peers disagreeing about which to send disagree about
 *    the bytes for what should be the identical transaction.
 */
object Transactions {

    /** Three minutes, matching minigate's `Chain.getExpire`. */
    const val LEDGER_TX_TTL_MS: Long = 3 * 60 * 1000

    /**
     * Append `$expire`, last, and return the same object.
     *
     * It does two jobs: it makes the umid deterministic so the ledger dedupes
     * network-wide instead of running the transaction twice, and it stops a
     * captured transaction being replayed later.
     *
     * [fixedExpireAt] **is** the idempotency mechanism. Re-running a failed
     * call with the same value rebuilds identical bytes and so an identical
     * umid, which the ledger dedupes. Re-running without it takes a fresh
     * clock, producing a new umid - a different transaction, which for a
     * payment means sending it twice. See core contract section 7.
     */
    @JvmStatic
    @JvmOverloads
    fun stampExpiry(tx: JsonObject, fixedExpireAt: Long? = null): JsonObject =
        tx.put("\$expire", fixedExpireAt ?: (System.currentTimeMillis() + LEDGER_TX_TTL_MS))

    /** `$contract, $namespace, $i{otk{publicKey,type}}, $expire`. Self-signed, no `$entry`. */
    @JvmStatic
    @JvmOverloads
    fun onboard(
        publicKey: String,
        keyType: String,
        contract: String,
        namespace: String,
        fixedExpireAt: Long? = null,
    ): JsonObject = JsonObject()
        .put("\$contract", contract)
        .put("\$namespace", namespace)
        .put("\$i", JsonObject().put("otk", JsonObject().put("publicKey", publicKey).put("type", keyType)))
        .let { stampExpiry(it, fixedExpireAt) }

    /**
     * `$contract, $namespace, $entry, $i{owner{$stream,network,token,amount[,to]}}, $r{}, $expire`.
     *
     * [to] is **omitted entirely** when null - an L1 withdrawal names a
     * destination, an L2 credit does not, and the two must not serialise the
     * same.
     */
    @JvmStatic
    @JvmOverloads
    fun send(
        identity: String,
        network: String,
        token: String,
        amount: String,
        to: String?,
        contract: String,
        namespace: String,
        fixedExpireAt: Long? = null,
        ref: String? = null,
        repeat: Boolean = false,
    ): JsonObject {
        val owner = JsonObject()
            .put("\$stream", identity)
            .put("network", network)
            .put("token", token)
            .put("amount", amount)
        if (to != null) owner.put("to", to)
        if (ref != null) owner.put("ref", ref)
        if (repeat) owner.put("repeat", true)

        return JsonObject()
            .put("\$contract", contract)
            .put("\$namespace", namespace)
            .put("\$entry", "sign")
            .put("\$i", JsonObject().put("owner", owner))
            .put("\$r", JsonObject())
            .let { stampExpiry(it, fixedExpireAt) }
    }

    /**
     * `$contract, $namespace, $entry, $i{owner{...[,toAddress]}}, $o{to{$stream[,wallet]}}, $expire`.
     *
     * A different shape from [send], not a variation of it: no `$r`, and the
     * destination is an OUTPUT stream rather than a field on owner.
     *
     * [toAddress], when given, is written LAST inside `$i.owner` (after
     * `amount`) - the L1 address this transfer stands in for when it was
     * raised on behalf of an address-routed [VarnirClient.send]. Audit/display
     * only: the contract still credits [toIdentity]/[wallet], never this
     * string.
     *
     * [wallet], when given, is written inside `$o.to` right after `$stream` -
     * the recipient's own wallet stream id, when [toIdentity] was resolved
     * from an L1 address rather than named directly. The contract checks it
     * against that wallet's own on-ledger owner and refuses the credit if
     * they no longer match (e.g. the wallet's owner was since recovered to a
     * successor identity).
     *
     * Both are OMITTED, not written null, when not supplied - the same rule
     * every optional field in this file follows.
     */
    @JvmStatic
    @JvmOverloads
    fun transferOnLedger(
        identity: String,
        network: String,
        token: String,
        amount: String,
        toIdentity: String,
        contract: String,
        namespace: String,
        fixedExpireAt: Long? = null,
        wallet: String? = null,
        toAddress: String? = null,
        ref: String? = null,
        repeat: Boolean = false,
    ): JsonObject {
        val owner = JsonObject()
            .put("\$stream", identity)
            .put("network", network)
            .put("token", token)
            .put("amount", amount)
        if (toAddress != null) owner.put("toAddress", toAddress)
        if (ref != null) owner.put("ref", ref)
        if (repeat) owner.put("repeat", true)

        val to = JsonObject().put("\$stream", toIdentity)
        if (wallet != null) to.put("wallet", wallet)

        return JsonObject()
            .put("\$contract", contract)
            .put("\$namespace", namespace)
            .put("\$entry", "transfer")
            .put("\$i", JsonObject().put("owner", owner))
            .put("\$o", JsonObject().put("to", to))
            .let { stampExpiry(it, fixedExpireAt) }
    }

    /**
     * `$contract, $namespace, $i{owner{$stream, ...roleInput}}, $expire`.
     *
     * **No `$entry`**, same as onboard. [roleInput] is applied after `$stream`,
     * so its own key order is part of the signed bytes too.
     */
    @JvmStatic
    @JvmOverloads
    fun keyChange(
        identity: String,
        roleInput: JsonObject,
        contract: String,
        namespace: String,
        fixedExpireAt: Long? = null,
    ): JsonObject {
        val owner = JsonObject().put("\$stream", identity)
        for (key in roleInput.keys) owner.put(key, roleInput[key]!!)

        return JsonObject()
            .put("\$contract", contract)
            .put("\$namespace", namespace)
            .put("\$i", JsonObject().put("owner", owner))
            .let { stampExpiry(it, fixedExpireAt) }
    }

    /**
     * Wrap a signed `$tx` for submission.
     *
     * `$sigs` is keyed by **the ledger stream id being signed for**, never by
     * the `$i` object key. Keying it `"owner"` fails with "Input Signature
     * Incorrect". The one exception is onboard, which has no identity yet and
     * uses the literal `"otk"` - matching the `$i` key it set.
     *
     * `$sigs` is written BEFORE `$tx` - matching every envelope object literal
     * in the TypeScript reference (`{$sigs, $tx}`), consistently, everywhere
     * it builds one. The envelope's own key order is not part of what gets
     * signed (only `$tx`'s bytes are), so this cannot change verification -
     * but a byte-level request vector still pins it.
     */
    @JvmStatic
    @JvmOverloads
    fun envelope(tx: JsonObject, sigKey: String, signature: String, selfSign: Boolean = false): JsonObject {
        val out = JsonObject()
            .put("\$sigs", JsonObject().put(sigKey, signature))
            .put("\$tx", tx)
        if (selfSign) out.put("\$selfsign", true)
        return out
    }

    /** The exact bytes to sign and to send. Serialise once; never re-serialise. */
    @JvmStatic
    fun canonical(value: JsonObject): String = CanonicalJson.stringify(value)
}
