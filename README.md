<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/readme-header-dark.png">
  <img alt="Varnir" src="assets/readme-header-light.png">
</picture>

# `varnir-sdk` — the Varnir SDK for Kotlin and Java

The JVM sibling of [`@varnir/chain-client`][ts], [`varnir` for Python][py],
[`Varnir.Sdk` for .NET][net], [the Go SDK][go], [the PHP SDK][php],
[the Rust SDK][rust], [the Dart SDK][dart] and [the Swift SDK][swift]. All nine implement [the SDK core contract][core], so an
amount, a network code, a transaction's bytes and an error code mean the same
thing in every language.

## Why it exists

A business that builds Varnir payments and settlement into its own product does
it through an SDK: send across chains (settling on the ledger when the
recipient is on Varnir, over the chain when not), raise invoices, and verify
webhook deliveries, with every transaction signed by a key that stays in the
caller's own process. That integration is how customers on the paid plans
(Hobbyist, Trader) use Varnir, and what it moves is metered in plan credits
([credits](https://docs.varnir.site/commercial/credits)). This
port exists so a Kotlin or Java backend can do it natively, held to the same bytes as
the TypeScript reference by the shared golden vectors.

## It does not reimplement cryptography

Canonical JSON, transaction submission and **all signing** — post-quantum and
classical secp256k1 — come from [Activeledger's own JVM SDK][aljvm], exactly as
`@varnir/chain-client` depends on `@activeledger/sdk-node`.

The classical half was ours until upstream shipped secp256k1 with RFC 6979 and
low-S normalisation. It now delegates, so there is **one** byte-exact signer in
this system rather than two that can drift apart, and our golden vectors are
the gate that proved the swap was safe. Deriving a public key from a private
one is all that remains here: upstream's `fromKeys` takes both halves and
offers no derivation, and a point multiply carries no nonce, no malleability
and no encoding choice.

Signatures are over the **exact bytes** of a serialised transaction, so a
second implementation of byte-exact signing is a second thing that can
disagree — and a disagreement there is a payment the ledger rejects with `1220
Signature Incorrect`, a message that says nothing about serialisation.

## Install

`varnir-sdk` is not on Maven Central yet. From
another Gradle build, include this one from a checkout of the repository; the
coordinate is `site.varnir:varnir-sdk` (`group` in `build.gradle.kts`,
`rootProject.name` in `settings.gradle.kts`):

```kotlin
// settings.gradle.kts
includeBuild("path/to/sdk-jvm")

// build.gradle.kts
dependencies { implementation("site.varnir:varnir-sdk:0.10.0") }
```

Your build also needs the `ivy` repository for the Activeledger SDK shown
under [The Activeledger dependency](#the-activeledger-dependency).

## Bitcoin addresses

Check a Bitcoin address before paying it. Networks are `btc`, `btc-testnet4` and `btc-regtest`; anything else, an address for the other network, a bad checksum or a witness version we do not pay is refused with `VALIDATION`. Bech32 comes back lower-case. Amounts need nothing new: Bitcoin is 8 decimal places, so `"0.0001"` is `"10000"` satoshis, and `send()` returns the ledger `umid` as on every chain (core contract section 5.1). `send()` itself refuses a destination that is not valid for the requested network (EVM with its EIP-55 checksum, Tron, Bitcoin) with `VALIDATION`, before the Varnir-known lookup and before anything is signed (section 5.2). The cases are generated from the TypeScript reference.

```kotlin
Bitcoin.isValid("btc-testnet4", "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx")  // true
Bitcoin.normalise("btc-testnet4", "TB1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KXPJZSX")  // lower-case
Networks.networkFamily("btc-testnet4")  // "bitcoin", even while the network is disabled
```

## Build and test

```bash
./gradlew build     # compile and test
./gradlew test      # tests only
```

No Gradle installation needed — the wrapper is committed. The build uses
**Kotlin JVM toolchain 17** (`jvmToolchain(17)`), so Gradle needs a JDK 17 it
can find or provision.

The tests read the shared golden vectors, generated from the TypeScript
reference client, so this SDK is pinned to the same bytes, amounts and error
codes as every other Varnir SDK.

### The Activeledger dependency

`SDK-JVM` is on Maven Central as `io.github.activeledger:activeledger` (1.0.0
and later; the GitHub-release artifact was called `activeledger-sdk`), so
`mavenCentral()` is the only repository needed.

## Use it

```kotlin
import site.varnir.sdk.*

val raw = Amounts.toRaw("1.5", 6)            // "1500000"
val code = Networks.toLedgerCode("niles")    // "TRX-NILE"

val tx = Transactions.send(
    identity = myIdentity,
    network = code,
    token = "#native",
    amount = raw,
    to = "TSC9KBw...",
    contract = cryptoTransferContract,
    namespace = "varnir",
)
val message = Transactions.canonical(tx)     // sign THESE bytes
val signature = Signing.signPayload(message, privateKeyHex)
val envelope = Transactions.envelope(tx, sigKey = myIdentity, signature = signature)
```

From Java, every entry point is `@JvmStatic`:

```java
String raw = Amounts.toRaw("1.5", 6);
String code = Networks.toLedgerCode("niles");
```

A client that sends:

```kotlin
// secp256k1: the identity is derived from the key. For a post-quantum key,
// use VarnirClient(identity, privateKey = key) instead.
val client = VarnirClient.forPrivateKey(privateKeyHex)   // testnet by default

val result = client.send(chain = "niles", amount = "1.5", to = "TSC9KBw...", speed = PayoutSpeed.INSTANT)
if (result.held) {
    // Over the key's co-sign threshold: a proposal, and NO money has moved.
}
```

## The repeat-payment guard: `ref` and `repeat`

`VarnirClient.send` and `transferOnLedger` both take an optional `ref` and
`repeat`. The contract refuses an identical payment (same sender, asset, raw
amount, recipient and `ref`) sent again within 10 minutes:

```kotlin
try {
    client.send(chain = "niles", amount = "1.5", to = other, ref = "invoice-42")
} catch (err: VarnirException) {
    if (err.code == VarnirErrorCode.REPEAT_PAYMENT) {
        println("already sent as ${err.priorUmid} at ${err.priorAt}")
    }
}
```

* `ref` distinguishes an otherwise-identical payment — two sends that differ
  only in `ref` are not a repeat. Any key may set it. Outside 1-256
  characters it throws `VarnirErrorCode.VALIDATION` **before any request is
  made** — no network call, no signature.
* `repeat = true` deliberately resends an identical payment made in the last
  10 minutes. Only the stake-100 **owner** key may set it; any other key gets
  `VarnirErrorCode.NOT_OWNER` (`"Repeat override needs the owner key"`).
* On the wire, `ref` then `repeat` are appended to `$i.owner` after every
  other field, and `repeat` is written only when `true` — a caller that sets
  neither signs exactly the same bytes as before.

## Committed but not confirmed: `OUTCOME_UNKNOWN`

`send` can throw after the transaction already committed: if the stream it
created can't be read back in time (read-after-write lag, more likely under
Activeledger v5's P2P commit), the SDK doesn't know whether it moved money or
is held for co-sign. **Never resend** on this error — confirm first:

```kotlin
try {
    client.send(chain = "niles", amount = "1.5", to = other, ref = "invoice-42")
} catch (err: VarnirException) {
    if (err.code == VarnirErrorCode.OUTCOME_UNKNOWN) {
        println("commit unknown: ${err.committedUmid}")
        // err.message names the created stream to check with getTransferProposal,
        // or look err.committedUmid up in the transaction history.
    }
}
```

An interrupted thread during the read-back also surfaces as
`VarnirErrorCode.OUTCOME_UNKNOWN` rather than a bare `InterruptedException` —
the transaction already committed, and treating it as a timeout to retry
would pay twice. See [the error taxonomy](https://docs.varnir.site/sdk/core-contract#6-error-taxonomy).

## When to call again: `retryable`

`retryable` on an error means the same call may be made again without checking
anything. It is true on `NODE_UNREACHABLE` from a read, or before anything was
sent. It is false when a write was submitted and nobody answered: a node may
have committed it, and calling again signs a new transaction, which can pay
twice. Check your balance or the ledger first. Three writes stay `true`,
because repeating them is safe: `onboard`, `leaveTenant`, and
`createInvoice` with a retry token (`fixedExpireAt`). An error raised after the
call claimed a wallet is never retryable and names it in `walletId`: use that
wallet, do not claim another.

## Payout speed on an L1 withdrawal: `speed`

`send` takes an optional `speed: PayoutSpeed?` — `ECONOMY` (out within 24
hours, the default), `STANDARD` (within an hour) or `INSTANT` (straight away,
on its own). `PAYOUT_SPEEDS` lists them slowest first; `PayoutSpeed.fromWire`
parses the wire value (`"economy"` etc.) and throws `VarnirErrorCode.VALIDATION`
for anything else, so a bad value never reaches `send`.

```kotlin
val result = client.send(chain = "niles", amount = "1.5", to = "TSC9KBw...", speed = PayoutSpeed.INSTANT)
println("${result.speed} recorded=${result.speedRecorded}")
```

* **Payout speeds are not built on the network yet.** Every withdrawal still
  goes out immediately and is charged at the Standard rate; the choice is only
  recorded for when batching ships.
* Only an L1 withdrawal that went out carries `result.speed` (the given speed,
  or `ECONOMY`). A ledger settlement and a held proposal carry none.
* An **explicit** speed is then posted, best-effort, to
  `POST /api/withdrawals/speed`, signed by the identity's own onboarding key
  (never an attached `useApiKey` key — the route refuses those). One retry
  after ~2 s on a 503 or a network error, 10 s per attempt, and it never
  throws: `result.speedRecorded` is `true` on a 2xx, else `false`. `false`
  never means the send failed. An omitted speed sends nothing extra and leaves
  `speedRecorded` null.
* The speed is never signed into the `$tx`: same bytes, same umid.

## Invoices on the ledger

`createInvoice` makes the invoice on the ledger (`Varnir.Invoices`), signed with your own owner key and sent to
the ledger nodes by the SDK. The scanner holds no key and creates nothing: it keeps a display copy (name,
description, reference, webhook URL), sends webhooks and serves the pay page. The ledger holds only the wallet,
`network`, `token`, `amount` and the expiry, and the ledger alone decides which payment pays it.

```kotlin
val invoice = client.createInvoice(
    name = "Order 1042",
    amount = "25",                 // a human decimal, scaled at the token's decimals
    chain = "niles",
    currency = "USDT",             // "native", a token address, or its symbol
    reference = "order-1042",
    callbackUrl = "https://shop.example/hook",   // webhooks
)
println(invoice.url)                       // the pay page
println("${invoice.address} ${invoice.amount}")  // where the payer pays, and what

client.cancelInvoice(invoice.id)           // frees the amount at once
```

A token may be named by its symbol or its contract address. On a Tron network the address may also be in Tron's base58 form (`T...`): it is decoded (base58check, version byte `0x41`) to the hex form the token registry uses, and a bad checksum is refused. On any other chain a `T...` address is refused with `VALIDATION` before anything is signed.

* **One wallet, reused.** An invoice is paid to one wallet in one asset. The SDK reuses a wallet you already own
  on `chain` (the first that is not full), so one address carries invoice after invoice. It claims a wallet only
  when you have none or all are full; `newWallet = true` always claims a fresh address (counts towards your
  plan's wallet allowance). `walletId =` names a wallet yourself.
* **Same amount twice.** The ledger refuses a second open invoice for the same amount and asset on a wallet. By
  default the SDK declines it (never adjusted) and throws, with the next free amount on
  `exception.nextFreeAmount`. `onAmountTaken = "next_free"` opts in to using that amount: it sets
  `invoice.amountAdjusted`, and **the payer must pay `invoice.amount`**, which differs from what you asked.
* **Expiry.** `expiresIn` (seconds) or `expiresAt` (ms); at most 30 days. A wallet holds at most 20 open
  invoices by default, and 30 days is the default longest expiry (the contract owner may set 1 to 50 and up to
  90 days).
* **Retrying after a lost reply.** `fixedExpireAt` (ms, a few minutes ahead, at most 30 minutes) is the retry
  token and it is the invoice's expiry (`expiresAt` is refused with it). Pass it from the start on any call that
  may need a retry, and make it **unique per logical request** (add random milliseconds; a bare timestamp is not
  enough). If a call fails with `NODE_UNREACHABLE` or `OUTCOME_UNKNOWN` the invoice may exist. Call again with the
  same arguments and mode (the same `chain` or `walletId`; `newWallet = true` is refused with a token) and the
  same `fixedExpireAt`: the SDK scans all open entries of your candidate wallets for your own invoice with that
  expiry and returns it (registered again, last write wins) instead of creating another. A hit at an amount
  that cannot be this request's (lower, or any other in `refuse` mode) is another request that reused the
  token: `VALIDATION`. A different `walletId`, `expiresIn`, mode or amount is a new request. A call with a token
  never claims a wallet: with none usable it throws `VALIDATION` ("claim one with `createWallet()` and pass
  `walletId`"; a failure after a claim carries `exception.walletId`). **The same token never makes a second
  invoice for an identical rebuilt create** (same token, wallet and amount; classical keys at any build, every key at Activeledger build 51103 or more); below 51103 with a post-quantum key, or when the retry picks another wallet or amount, a second invoice is possible (not yet proven live): when the first invoice is no longer in the open index, the rebuilt create is
  the same `$tx` and the ledger refuses it as "Transaction Exists". The SDK then reads the invoice that entry
  made, by its umid (sha256 of the signed `$tx` bytes, or of the whole entry as sent on networks below build
  51103): open, it is returned and registered; paid, cancelled or expired, it is `ALREADY_SETTLED` with
  `exception.invoiceId` (a new invoice for a new order needs a new token); anything else is `OUTCOME_UNKNOWN`.
  Without a token, "Transaction Exists" is `OUTCOME_UNKNOWN`, never `CONTRACT_REJECTED`. **Known limit:** a node that timed out can still commit
  the first transaction until the token has passed. The recipe: wait until `fixedExpireAt` has passed by
  25 minutes (a node's contract run timeout plus 5 minutes, plus a minute for clock skew), call with the same
  token, then check `listInvoices`, and create again with a new token only if no invoice for that order exists. A token in the past runs the lookup only (nothing is signed) and returns the invoice
  found; a miss is `OUTCOME_UNKNOWN` naming the time to wait until, and only after that time `NOT_FOUND`
  (no OPEN invoice exists under the token; it may have been paid, cancelled or expired, so check `listInvoices` and your payments, and only if no invoice for that order exists create again with a new token). Without a token there is no lookup: a refusal that follows
  a node that timed out, or a submit that **no node answered**, is `OUTCOME_UNKNOWN` (not a retryable
  `NODE_UNREACHABLE`: do not retry blindly, a repeat can be a second invoice one amount up in `next_free` mode;
  check `listInvoices()` and the wallet's open entries, and pass `fixedExpireAt` from the start if you may retry).
* **Token invoices read the registry from the ledger.** A token's address and decimals are signed into the
  invoice, so they come from the token registry read from the ledger nodes with agreement (never the gateway's
  token endpoints). An unreadable registry is a retryable `NODE_UNREACHABLE` (nothing signed); a disabled token or
  an ambiguous symbol is refused.
* **Reads need agreement off the known testnet.** Invoice reads use `nodeReadQuorum` (default 1) only when the
  config's `invoices` contract is the known testnet's or you pass `allowSingleNodeInvoiceReads = true` (a private
  dev/test ledger); otherwise at least 2 nodes must agree whatever `nodeReadQuorum` says, and a config with fewer
  ledger nodes is refused with `VALIDATION` naming the number. The config's name is never the signal.
* **Display copy.** If the scanner refuses it (a reference already in use) the invoice still exists and is
  payable: you get it back with `invoice.registered == false` and `invoice.registrationError`; fix it and call
  `registerInvoice(invoice.id, name = ..., reference = ...)`. Never create it again.
* **Cancel.** `cancelInvoice(invoice.id)` builds, signs and sends the ledger `cancel`; the amount is free again
  at once.
* **Pay from a balance** (not yet proven live; the ledger switch is off). `client.payInvoice(invoiceId)` pays an open invoice, hub or tenancy, from your own balance (`payinvoice` on Varnir.CryptoTransfer): refused before signing for `NOT_FOUND`, `ALREADY_SETTLED`, `VALIDATION` (own or held invoice) and `INSUFFICIENT_BALANCE`; a lost reply is `ALREADY_SETTLED` if the invoice reads paid by you, else `OUTCOME_UNKNOWN`. A tenancy invoice names the creator's shard (`NODE_UNREACHABLE`, retryable, when that shard cannot be worked out or the tenancy cannot price the payment now). A tenancy member always pays tagged: automatically for the invoice's own tenancy, otherwise `payInvoice(id, tenantId = ...)` (`VALIDATION` without it); a live-signing tenancy is `TENANT_NEEDS_GATEWAY`, and a payment that would need a co-signer's or the treasury's approval, or a policy key paying tagged, is `VALIDATION`. `asMember = PayInvoiceAsMember.REFUSE` is for a surface that cannot name a tenancy. The result adds `serviceFee`, `payerFee` and `shardIds`. `send` never routes to it.
* **Keys.** Only your own owner key (stake 100) may create or cancel an invoice on the ledger; a scoped
  `offledger` key with `invoices:create` cannot.
* **Deposit minimum** (not yet proven live). An invoice is paid by one deposit of the exact amount, and a deposit
  below its asset's minimum is never registered, so `createInvoice` refuses an amount below it with `VALIDATION`
  ("The minimum payment on Tron Nile is 0.1 TRX. ... Nothing was signed.") before a wallet is listed or claimed and before anything is signed (a named wallet id and the token registry are read first). The figures are the published defaults of `@varnir/network-codes` (`deposit-minimum.ts`): about US$1 of
  each native coin, a small fixed amount on a testnet network, one whole unit of a dollar stablecoin (USDT,
  Tether, USDC, VUSDC, by symbol, at the token's own decimals). Any other token, and non-EVM/Tron networks, are
  not gated. A gateway's own override is server config the SDK cannot see.
* **Tenancy members: member-signed invoices** (not yet proven live). A member of a tenancy in membership signing
  whose invoice fee rule has `memberSigned: true` signs a tenancy invoice itself: the tag with the fee terms
  that apply now (`Invoices.invoiceTermsFor`), its shard named as an unsigned `$o.tenant`, `$r.tenant`, sent to
  the tenancy's family node; the ledger checks the terms and the membership again, and `invoice.tenant` names
  the tenancy, the shard and the fees. A wallet carrying that tenancy's own deposit fee may take it (another
  tenancy's may not). Without a token the tenancy is read before any wallet is claimed; with a token only after
  the retry scan missed, so a first call's invoice is found whatever the rule says now. Any other member (the
  tenancy does not allow member-signed invoices, or signs every transaction itself) gets `VALIDATION` before
  anything is signed: every invoice is member-signed, there is no gateway path. A revoked membership is `TENANT_NOT_MEMBER` (there is no membership lease), a
  sub-tenancy (no invoice fees yet) or an asset the tenancy does not invoice `VALIDATION`.
* **"Nothing was signed"** appears only while it is true: once this call has signed a create that was refused,
  its later errors say "Every create this call signed was refused, so nothing was committed." instead.
* **With no `invoices` contract configured,** `createInvoice` throws `VALIDATION` and names the missing
  contract. `listInvoices`, `getInvoice` and the webhook helpers are unchanged.

**Breaking change.** `createInvoice(walletIds, ...)` and `createInvoice(NewInvoiceWallets, ...)` are now
`createScannerInvoice(...)`; the old `createInvoice` signatures remain only as compile-time errors
(`DeprecationLevel.ERROR`) pointing there, and throw `VALIDATION` if reached from compiled code.

### The scanner-only fallback

`createScannerInvoice(walletIds, name, amount, ...)` or
`createScannerInvoice(NewInvoiceWallets(listOf("sep", "niles")), name, amount, ...)` is the old
`POST /api/invoices` path (a row in the scanner's database, nothing on the ledger; scope-gated on
`invoices:create`). Use it only where the scanner has not switched invoices onto the ledger: a config with no
`invoices` contract. A scanner that has switched (testnet, from 2026-11-26)
answers it `INVOICE_ON_LEDGER`. It is explicit rather than an automatic fallback so a deployment never drifts
back to scanner-decided payments unnoticed. With `NewInvoiceWallets` the invoice gets brand-new wallets of its
own, one per chain, claimed and assigned to you first (a `native` invoice takes one chain; two or more need a
token such as USDT), returned on `invoice.wallets`.

## Tenant-tagged transfers: `transferOnLedger(tenant = ...)`

An identity that joined a tenant can send a tagged transfer on its own: the
SDK reads the tenant straight from the public ledger nodes, builds the same
transaction the tenant gateway's `/v1/prepare` would, signs it and sends it to
the nodes. No tenant gateway is involved (this is the tenant's `membership`
signing mode; a `live` tenant refuses with `TENANT_NEEDS_GATEWAY`).

```kotlin
val result = client.transferOnLedger(
    "sep", "25", recipientIdentity, tenant = TenantRef(tenantMasterId),
)
result.tenant?.quote  // fee, total and, for a sub-tenant, base and overlay
```

The tenant fee is charged on top of the amount, in the same asset.

The reads (the tenant master, a sub-tenant's parent, and this identity's own
stream for its `tm` record) use `POST /a/stream` on each URL in
`config.ledgerNodes`. By default (`nodeReadQuorum` 1) the nodes are asked one
at a time in the configured order and the first usable answer is believed as
sent; a node that gives no answer (unreachable, timeout, non-2xx, oversized or
malformed body, locked stream) falls through to the next, and if none answers
the transfer fails with `TENANT_READ_FAILED`. The reply is unsigned, but the
ledger re-checks everything the transfer depends on and refuses a fee above the
signed `maxFee`, so a wrong read costs a refusal, never funds. Set
`nodeReadQuorum = 2` (or more) for strict mode: every node is asked at once and
the state is accepted only when that many nodes return the same one. The value
must be a whole number of at least 1. `nodeReadGatewayFallback` (default
`false`) lets a read that got no usable answer be tried once through the gateways'
`/console/stream`; with the default, no gateway is contacted on this path. Both
are `VarnirClient` constructor and factory arguments.

Refusals are client-side, before anything is signed: `TENANT_NOT_MEMBER` (no
membership lease: only a missing or revoked record), `TENANT_NEEDS_GATEWAY`, `TENANT_READ_FAILED` (never
a verdict on membership: retry), `NOT_FOUND`, `CONTRACT_REJECTED` (suspended)
and `VALIDATION`. The transfer enters at the tenant family's node (rendezvous
hashing over node positions, `EntryNode`), with a lock refusal resent a few times.

## Verifying webhooks

`Webhooks` checks a delivery with only the webhook secret — no client, no key.
Pass the **raw** body exactly as received, before parsing any JSON, and reject
the delivery when it returns `false`:

```kotlin
val ok = Webhooks.verifyWebhookRequest(secret, rawBody, headers) // rawBody: ByteArray or String
if (!ok) return 401
```

`headers` is any `Map<String, *>` whose values are a `String` or a
single-element list/array (`java.net.http.HttpHeaders.map()`, Spring's
`HttpHeaders`); `X-Varnir-Timestamp` / `X-Varnir-Signature` are looked up
case-insensitively. `verifyWebhookSignature(secret, body, timestamp,
signature, toleranceSeconds = 300, nowMillis = ...)` takes the two values
directly. It returns `false`, never throws, on a missing or non-`v1=`
signature, a timestamp that is not whole unix seconds or is more than
`WEBHOOK_TOLERANCE_SECONDS` (300) either side of the clock, or a mismatch. The
HMAC-SHA256 is the JDK's `javax.crypto.Mac`, compared in constant time.

## What is here

| | |
|---|---|
| Amounts | `toRaw` / `fromRaw`, string arithmetic only |
| Networks | aliases, ledger codes, the registry key |
| Errors | the full stable code taxonomy, with classification, including `REPEAT_PAYMENT` |
| Signing | classical secp256k1, byte-identical to the reference |
| Transactions | all five `$tx` shapes, byte-identical to the reference |
| Client | reads, balances (with `reserved` / `available` / `held`), money (including tenant-tagged transfers and the new-recipient hold), keys, treasury, wallets, commerce, orders (including order proposals), swaps |
| Wallet check | `checkWallet`, `quoteWalletCheck`, `listWalletChecks`, `getWalletCheck`, `shareWalletCheck`, `revokeWalletCheckShare` |
| Social recovery (guardian identities) | owner: `setupRecovery`, `updateRecovery`, `revertRecoveryUpdate`, `disableRecovery`, `cancelRecovery`; guardian: `acknowledgeGuardian`, `approveRecovery`; payer: `getRecoveryBond`, `bondRecovery`, `releaseRecoveryBond`; new key: `SocialRecovery.startRecovery`, `finalizeRecovery`, `expireRecovery`; reads: `getRecoveryConfig`, `getRecovery`; pure: `SocialRecovery.recoveryIds`, `effectiveConfig`, `epochOf`, `bondSplit`, `recoveryRefusal` and the input builders |
| Pure helpers | `signMessage` / `verifyMessage`, `findLookalike`, `payoutStatus`, `PlanLimits.parsePlanLimit` / `advancedOfferedOn`, `marketsAccessMessage`, `membershipMasterOf`, `orderNeedsApproval`, the hold parsers |
| Node reads | `NodeRead.readStreams`: `POST /a/stream` on every ledger node, one node by default (nodes in order), `nodeReadQuorum >= 2` for strict agreement |
| Transport | gateway failover, and the commit-decides submission rule |

The surface follows `@varnir/chain-client`, the reference. Everything in its
parity-wave-1 port list is here; what is not is listed at the end of this
section.

**The order book is read from `GET /book/orders` first**, falling back to
`/orders` when the answer is not a list (an older gateway has no
`/book/orders`). That one read serves `getOrderBook`, `marketOrder` and the
advisory reserved/available guard, which `send`, `transferOnLedger`,
`createOrder` and `buildSwap` make before they sign: a debit that would strand
the identity's own open resting orders is refused with
`INSUFFICIENT_BALANCE`. The guard is advisory and best-effort (the contract
stays the authority), so an unreadable book lets the operation proceed and logs;
pass `strictReservedGuard = true` to the client to make it a hard
`NODE_UNREACHABLE` instead.

**Order proposals** (treasury trading): `placeOrder` posts an order that needs
no second key and raises one that does (`PlacedOrderStatus.AWAITING_APPROVAL`);
`proposeOrder`, `getOrderProposal`, `listPendingOrderApprovals`,
`approveOrder`, `voidOrderProposal` and `releaseOrderHold` are the rest, and
`orderNeedsApproval` is the pure rule `placeOrder` applies.

**New-recipient withdrawal holds.** A first payment to a new recipient can be
held for 24 hours. `SendResult.hold` (from `send` and `transferOnLedger`)
carries a `TransferHold`; `getTransferHold`, `speedUpTransfer(holdId, code)`,
`cancelHeldTransfer`, `getWithdrawalHoldSetting`, `setWithdrawalHold` and
`learnKnownAddresses` act on it, and `waitForTransfer` refuses a held payment at
once with `WITHDRAWAL_HELD` (carrying `holdId` and `holdUntil`) instead of
polling for up to 24 hours. A client remembers the holds its own sends
reported, so `waitForTransfer(umid)` given only the umid refuses too.
`speedUpTransfer` and turning the protection off need the identity's owner key.
The hold is off by default on the network: it is a kill switch in
`Varnir.CryptoTransfer`
([the new-recipient hold](https://docs.varnir.site/sdk/backends#payout-speed-and-the-new-recipient-hold)).

**Wallet check** reads a TRON wallet's history from this host (TronGrid, keyless
and paced; the scanner's signed proxy when TronGrid rate-limits), pays with a
`Varnir.Plans` credit hold signed by the identity's **own** key (never an
attached API key), and returns the backend's report with its Safety Score. It
is idempotent by `ref`: every error after the quote carries
`WalletCheckException.ref`, and `checkWallet(CheckWalletOptions(address, ref =
e.ref))` resumes that check without charging twice. Errors are
`WalletCheckException` (codes `CHECK_NOT_ENABLED`, `INSUFFICIENT_CREDITS`,
`QUOTE_EXPIRED`, `HOLD_REJECTED`, `UPLOAD_REJECTED`, `RATE_LIMITED`,
`CHECK_UNAVAILABLE`, each with `retry` guidance), `PriceTooHighException` and
`ChargePendingException`. The Safety Score is an internal indicator, not a
regulated risk rating or financial advice; show `result.disclaimer` with it.
Needs the network config's `plans` and `plansConfig` ids (the testnet config
carries them).

**Social recovery** (Varnir.Recovery, scheme `identity-v1`) needs
`contracts["recovery"]` (the testnet config carries it). Guardians are Varnir
identities that sign with their own owner keys; there are no emailed codes.
The owner sets up 3 to 10 guardians and a threshold; each guardian
acknowledges with `acknowledgeGuardian`, and `SocialRecovery.isProtected`
says when enough have. To recover, a payer identity holds a bond
(`bondRecovery`, 10,000 to 100,000 credits; the amount in force is
`getRecoveryBond`), then `SocialRecovery.startRecovery(newKey, target, payer)`
returns a NEW client whose identity is the record. Guardians check the new
key's fingerprint and `approveRecovery`; once the threshold is met the owner has
48 hours to `cancelRecovery`, after which the record's client calls
`finalizeRecovery`. `revertRecoveryUpdate()` is the reference's
`updateRecovery({revert: true})`. Every recovery read (`getRecoveryConfig`,
`getRecovery`, the reads before an acknowledge or approve, and the
bond) comes from 2 agreeing ledger nodes, never a gateway; a read that fails
or disagrees throws a retryable `NODE_UNREACHABLE`, never null.
`allowSingleNodeRecoveryReads = true` is only for a one-node dev ledger.

**`leaveTenant(tenantId = null)`** ends a membership. It needs the
`Varnir.Tenants` contract id, which the testnet config does not carry: put it in
the config (`config.copy(contracts = config.contracts + ("tenants" to id))`). A
rejection saying there is no membership to leave is `alreadyLeft = true`, not an
error. Joining a tenant is not here: this SDK only sends as a member.

**Not here:** joining a tenant; the reference's per-error subclasses of
`WalletCheckException` (the `code` says which); `AbortSignal` cancellation of a
wallet check (use `CheckWalletOptions.isCancelled` or interrupt the thread).

**Post-quantum identities work**, Falcon-512 and ML-DSA-65, including key
generation, and so do **recovery phrases** — all three key types, via
`Recovery.deriveKeyPairFromPhrase`, or `Recovery.derivePrivateKeyFromPhrase`
for the classical pair on its own. This SDK implements none of the derivation:
`KeyPair.fromPhrase` does the whole job, phrase validation included, so there
is no KDF here to drift from the others.

Upstream's derivation is **two constructions, not one**, and the distinction
saves an afternoon: post-quantum keys use `HKDF-SHA512` with the info string
`activeledger-seed-v1:<type>`, while secp256k1 uses the ordinary BIP-32 master
scalar, `HMAC-SHA512("Bitcoin seed", bip39Seed)[0..32]` — no HKDF, nothing
`activeledger-seed-v1` about it. secp phrases predate the post-quantum ones.
The classical path is gated on the key Activeledger's **Go** SDK derives.

**It does not recover a scanner identity created before the switch.** Varnir
used to carry two derivations of its own — `HKDF-SHA256` with info
`varnir/pq-keygen/v1:<type>`, and the BIP-44 child at `m/44'/1'/0'/0/0` — and
the same words give a different key under each. Nothing throws. Both are
deleted, with no legacy reader kept anywhere: a words-only backup issued before
the switch opens a different identity now, and anyone holding a private key is
unaffected.

### Where methods run

`listTransactions` is served by any gateway and does **not** need the
centralized scanner: the gateway answers from the scanner's D1 activity feed
when it can reach it, and from its own rolling ~7-day cache otherwise.
Balances, transfers, deposits and the order book are gateway answers too.
Only the scanner's API origin is a hard dependency — invoices, webhooks and
`listWallets` are signed `X-Varnir-*` calls to it, with no gateway
fallback. The full picture is
[docs.varnir.site/sdk/backends](https://docs.varnir.site/sdk/backends).

## Three things to get right

**There is no `Double` overload on `Amounts`, deliberately.** A `Double` cannot
hold 18 decimal places; at wei scale the rounding error is whole tokens. An API
that accepts one invites a caller to lose precision before this code is
reached.

**`$expire` is appended last, `$entry` is omitted entirely for onboard and
key-change, and an unsupplied optional field is absent rather than null.**
`{"to": null}` and an omitted `to` are different bytes, so a peer emitting one
disagrees with a peer emitting the other about what the same payment is.

**`$sigs` is keyed by the stream id being signed for**, never by the `$i`
object key — keying it `"owner"` fails with "Input Signature Incorrect".
Onboard is the one exception, using the literal `"otk"` because no identity
exists yet to key by.

## Related docs

- [SDK core contract][core]: the language-agnostic spec every port implements
- [Kotlin/Java guide](https://docs.varnir.site/sdk/kotlin): the public guide for this SDK
- [SDK overview and backends](https://docs.varnir.site/sdk/backends)
- [`CHANGELOG.md`](CHANGELOG.md)

## Licence

Licensed under the MIT licence; see [`LICENSE`](LICENSE).

[ts]: https://www.npmjs.com/package/@varnir/chain-client
[py]: https://docs.varnir.site/sdk/python
[core]: https://docs.varnir.site/sdk/core-contract
[net]: https://docs.varnir.site/sdk/dotnet
[aljvm]: https://github.com/activeledger/SDK-JVM
[go]: https://docs.varnir.site/sdk/go
[php]: https://docs.varnir.site/sdk/php
[rust]: https://docs.varnir.site/sdk/rust
[dart]: https://docs.varnir.site/sdk/dart
[swift]: https://docs.varnir.site/sdk/swift

## Tenancy members: the shard and the optional fee cap

When this identity's own membership record names a tenancy that is live, not
stopped, signs in `membership` mode and still counts it a member (the ledger's
own rule), `transferOnLedger` and `send` name that tenancy's one valid shard for it, so the ledger
can take the tenancy's fee in the same transaction. Anyone else (no record, a
record without the tenancy id, a revoked membership, a stopped or `live`
tenancy) sends exactly as before. A tenancy you name yourself (`tenant = TenantRef(...)`) works
as before.

The fee cap `maxTenantFee` is **optional and highly recommended**: pass the fee you
showed the user, in the asset's smallest unit.

- No cap: the send processes, unless the fee is above 3% of the amount or the
  tenancy raised its fee a few minutes ago (then it is refused until a cap is
  signed).
- Fee at or below the cap: the send processes.
- Fee above the cap: the send fails. A cap below the fee the SDK quotes is
  refused before anything is signed.

While the ledger's tag-free fee switch is off, a send the SDK tagged on its own
that the ledger refuses only for that reason is sent once more untagged, as
before (never after a transport failure, when the first send may have
committed), and the client then sends untagged for a few minutes without
reading the tenancy (in memory only; a change in the membership record ends
it). A tenancy whose fee config the SDK cannot use is sent untagged too: the
ledger decides.
