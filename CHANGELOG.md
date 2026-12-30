# Changelog

## Unreleased

### Fixed: `addKey` refuses the identity's own owner key (2026-12-30)

Adding a key that is already attached replaces it on the ledger, so adding the owner's own key, in any role, would have
left the identity with no owner and nothing able to re-key it. It is now a `VALIDATION` error for every role, not only
when `expire` is set, and nothing is sent.

### Fixed: a write that nobody answered no longer says it is safe to call again (2026-12-29)

`NODE_UNREACHABLE` had `retryable` true for reads and writes alike. After a write, a node may have committed it and lost the reply,
and calling again signs a new transaction, so an app that trusted the flag could pay twice. The code is the same, but
`retryable` is now false when a transaction, an order or a scanner invoice was sent and nobody answered. **If you retry on
`retryable`, check your balance or the ledger before you send a write again.**

- Still true: reads, failures before anything was sent, `onboard`, `leaveTenant`, and `createInvoice` with a retry token
  (`fixedExpireAt`). Repeating those is safe.
- An error raised after the call claimed a wallet is never retryable, and `walletId` names the wallet. Use it: the same call
  again claims another. This now covers `createScannerInvoice` with new wallets.
- `createInvoice` and `createScannerInvoice`: an interrupt after the claim is now a `VarnirException` with code `OUTCOME_UNKNOWN`; the `InterruptedException` is its `cause`, and the interrupt flag is set again. So the error can name the wallet.
- `postOrder`: when none accepts and any gateway does not answer, the error is `NODE_UNREACHABLE`, `retryable` false, because that
  gateway may have booked the order. It was `PLAN_LIMIT` or `TREASURY_GATED` if another gateway answered that. A 5xx with a JSON body no longer
  counts as an accepted order.
  - The message says that the order may be resting and to check your open orders first. The refusal of another gateway, `PLAN_LIMIT` or `TREASURY_GATED`, is its `cause`.
- `placeOrder`: when one gateway asks for approval and another does not answer, the same signed order is raised for approval, as when all of
  them ask. If the proposal is refused, you get the `postOrder` error, because the order may still be resting.
- `fillOrder`: when the ledger accepts the fill but returns no transaction id, the error is `OUTCOME_UNKNOWN`. It was
  `CONTRACT_REJECTED`.

### Fixed: `marketOrder` could fill a second order after a lost reply (2026-12-29)

If a node took the fill and its reply was lost, the next node can refuse the same fill as already filled. `marketOrder`
read that as someone else's fill and filled the next order too, so the buyer could pay twice. It now stops with that
`LedgerRejectionException`, `afterTransportFailure` set to `true`. **Check your balance or the ledger before you try again.** A clean "already
filled" still moves on to the next order.

An empty reply from a node is no answer now, so the next node is asked. It was read as an undecided answer.

### Fixed: answers that do not say a transaction failed are now an unknown outcome (2026-12-29)

`Transport.sendToAnyNode`, and every client method that sends through it, now gives a `LedgerRejectionException` with
`afterTransportFailure` set to true for these answers. They looked like clean refusals, so an app could send a payment twice.

- `Result not confirmed, check <umid> before sending this transaction again`, which a coming Activeledger release adds as the
  last error. Every error is read now, not only the first.
- `Transaction Expired`: a node can answer it after an attempt that committed.
- `Transaction Exists` and `Could not check whether <umid> was already accepted`: the same bytes were accepted before, or the
  node could not tell.
- No commits and no errors, or a reply with no `$summary` (an HTTP 500 `{error}`).

`umid` is the transaction to look up when the answer names one, and `errors` is every error the node gave. When an
answer is undecided, the message is the undecided error, and the code follows it. The SDK never sends the transaction again
after such an answer. **Check the ledger before you do:** not finding the umid does not prove that nothing committed.

An answer with no commits and no errors was a plain `VarnirException`. A reply that is JSON but not an object is an answer now:
it was read as no answer, and the same bytes went to the next node.

New properties on `LedgerRejectionException`: `umid` and `errors`.

### Removed (breaking): a guardian's withdraw is no longer offered (2026-12-07)

`withdrawRecoveryApproval` and the `SocialRecovery.withdrawInput` builder are removed from the public surface (port of the chain-client change). Varnir.Recovery keeps its
`withdraw` entry unchanged; the SDK just does not offer it. The owner's cancel stays the way to stop a recovery.

### Changed (breaking): invoice creation never sends a tenancy member to a gateway (2026-12-06)

Breaking for a caller that matched on the code: on invoice CREATION, `TENANT_NEEDS_GATEWAY` becomes `VALIDATION` (refused
before signing: a tenancy that does not allow member-signed invoices) or `CONTRACT_REJECTED` (the ledger's own refusal). A ledger
refusal that only says the identity "belongs to a tenancy" (a hub create the ledger counts as a member's) is a generic
`CONTRACT_REJECTED`: "The ledger counts this identity as a tenancy member, so it refused the invoice: try again."

Port of the chain-client change. Every invoice is created on the ledger and signed by the member alone; the tenancy
gateway's `/v1/prepare-invoice` and `/v1/submit-invoice` are gone, so no invoice error points at them any more.

- A member whose tenancy does not allow member-signed invoices (no `memberSigned`, `live` signing, or an older
  membership record that names no tenancy) is `VALIDATION` before anything is signed, not `TENANT_NEEDS_GATEWAY`: "this
  tenancy does not allow member-signed invoices".
- The ledger's own refusal of a member's create for that reason ("this tenancy approves each invoice" or "needs a live tenancy key's signature") is `CONTRACT_REJECTED`, in the same words.
- `TENANT_NEEDS_GATEWAY` is unchanged for a `live` tenancy's transfers, withdrawals and invoice payments.

### Changed: social recovery with guardian identities (breaking)

Port of the chain-client guardian-key recovery client (chain-client's `src/recovery.ts`, live contract
Varnir.Recovery 1.0.178), pinned byte for byte by the shared vectors
`recovery-guardian.json` (`RecoveryGuardianVectorTest`).

- New: `acknowledgeGuardian`, `approveRecovery`, `withdrawRecoveryApproval`, `getRecoveryBond`, `bondRecovery`,
  `releaseRecoveryBond`, and the pure `SocialRecovery` helpers (input builders, `txBody`, `effectiveConfig`,
  `acknowledgedGuardians`, `isProtected`, `epochOf`, `bondSplit`, `recoveryRefusal`, constants).
- Changed: `setupRecovery` / `updateRecovery` take guardian identity ids and a threshold; `startRecovery` names the
  `payer` whose bond it takes. Every recovery transaction goes straight to the ledger nodes, and every recovery read
  needs 2 agreeing nodes (never a gateway); an unreadable or disagreeing read throws a retryable `NODE_UNREACHABLE`
  instead of returning null. New constructor flag `allowSingleNodeRecoveryReads` (dev ledgers only).
- Removed, with no compatibility shim: the emailed-code scheme - `submitRecoveryCodes`, `resendRecoveryCode`,
  `RecoveryGuardian(id, email)`, `PendingRecoveryChange`, the `ownerEmail` argument of `setupRecovery`, and the
  gateway-routed recovery calls.

## 0.10.0 - 2026-12-04

Version 0.10.0 in `build.gradle.kts`. A GitHub-only release: tag `sdk-jvm-v0.10.0`; nothing is on Maven Central. It covers everything since 0.9.0. The tag-free tenancy fee switch (`tenantFeeFromIdentity`) is OFF on testnet on 2026-12-04, so the tag-free withdrawal (W2), the fee bounds that use it and M-B on invoice payments change what this SDK signs only once it is switched ON; with it OFF a member's payment ends as before (a self-added tag the ledger refuses as switched off is sent once more untagged; an M-B payment is refused before signing). None of it is proven live yet.

### Changed: member invoice payments from policy keys and over approval thresholds (M-B, 2026-12-04)

Port of the chain-client change, as the Python port did it. Not yet proven live; the tag-free switch is OFF on testnet.

- `payInvoice`: a tenancy member's TAGGED payment from a key with a spending policy, or one that needs co-sign or
  treasury approval, is no longer refused before signing once tag-free tenancy fees are on (`readTagFreeFeesOn`, read
  fresh just before signing; any failure reads OFF). The ledger enforces the policy and raises the approval with the
  payer's tenancy fee in escrow (`proposal.tenantFee`). Switch OFF: refused exactly as before. An untagged payment of a
  tenancy invoice that needs approval is still refused. The owner key's direct payment never reads the switch.
- `Invoices.payInvoiceApprovalProblem(..., tagFreeOn = false)`: new trailing parameter, as chain-client's `o.tagFreeOn`
  (`@JvmOverloads`: the Java signature without it stays).
- New `VarnirClient.readTagFreeFeesOn(fresh = false)` and `TagFreeSwitch` (`readFromNodes`, `clearCache`), ported from
  chain-client `tag-free-switch.ts`: ON only when more than half of the distinct configured ledger nodes serve
  `<CryptoTransfer id>:data` with `tenantFeeFromIdentity.enabled` exactly `true`; cached 2 minutes (a read no node
  answered, 30 s); never throws.
- `TransferProposal.invoice` (`ProposalInvoice(id, wallet)`) and `TransferProposal.tenantFee` (`ProposalTenantFee`):
  what an invoice-payment proposal pays, and the tenancy fee a raise holds in escrow, as the ledger stored them.
- `confirmTransfer` confirms an invoice-payment proposal: `$o` is `approved`, `to`, `tenant` (the escrow shard, while
  held), `invoice`, `wallet` and, for a tenancy invoice, `invoiceTenant` (the creator's shard, from the agreed node read
  at the confirm). One that records no invoice or recipient is refused before signing (VALIDATION).
- Reads the shared vectors `pay-invoice-mb.json` (`PayInvoiceMbVectorTest`); `pay-invoice-tenancy.json` is unchanged.

### Added: tag-free withdrawal (W2) and the tenancy fee quote (2026-12-03)

- An L1 withdrawal by a member of a tenancy (the same `identityTenancy` rule a ledger transfer tags by) names its shard
  unsigned in `$o.tenant` with the fee bound `$i.owner.tenant = {version[, parentVersion][, maxFee]}`: no `id`, no
  `$r.tenant`, `$r.parent` for a sub-tenancy (`TenantTag.buildMemberWithdrawal`, ported from chain-client
  `buildMemberWithdrawal`). It enters at the tenant family's node, the advisory balance check
  counts amount + fee, and `SendResult.tenant` reports the shard and quote. The same switch-off rules as a transfer:
  refused because tag-free fees are off, it is sent once more plain and remembered for 5 minutes (the memory applies
  with a cap too: the capped withdrawal names no id); a remembered plain withdrawal refused "name its shard" clears the
  memory and is rebuilt with the shard once, in the same call. A non-member's cap is ignored on L1.
- `send(maxTenantFee = ...)` now also reaches the L1 path (`settlement = L1`, the `AUTO` fallback and the
  recovered-owner fallback) and caps the tenancy's `withdrawal` fee there (below the quote: VALIDATION, nothing signed).
- `VarnirClient.quoteTenantFee(amountRaw)` returns a `TenantFeeQuote` (`tenantId`, `shardId`, `transfer`,
  `withdrawal`, each a `MemberFee`) or null for a hub sender; reads only, so a read client may call it. New pure
  function `TenantTag.quoteMemberFee`.
- The own-tenancy read (`ownTenancy`) takes `useMemory` and `kind` (its TENANT_READ_FAILED message names a
  `transfer`, `withdrawal` or `send`).
- Vectors: `requests.json` and `results.json` regenerated; the four L1 withdrawal vectors gain the own-stream read
  (`POST /a/stream`) before the order-book read. The explicit-speed request test leaves that read out when it picks the
  ledger POST.

### Added: tag-free tenancy fees, client side (2026-11-30)

- An on-ledger transfer with no named tenancy now reads this identity's own stream and, for a member of a live tenancy
  in `membership` signing (the ledger's `tenantOfIdentity` rule: `tm.m`, the hash, not revoked, not stopped, a sub's
  parent not stopped), names its one valid shard.
  Anyone else sends exactly as before. With the optional, highly recommended fee cap (`maxTenantFee`) the transfer is the
  tagged form with the cap as `maxFee` (and `$r.tenant` while the shard copies are not all current, M3); a cap below
  the quoted fee is refused before signing. With no cap it is the tag-free form (`{version[, parentVersion]}`, no id,
  no bound; the ledger refuses a fee above 3% of the amount). A self-added tag the ledger refuses only because tag-free fees are off
  (a shard named without an id, a co-sign raise, a spending-policy key, a shard out of credits) is sent once more
  untagged. New pure functions mirror the reference: `TenantTag.membershipTenancyId`, `identityTenancy`, `isSwitchOffTagRefusal`, `proposalEscrowShard`, `feeBoundShape`.
- R2: confirming a co-sign proposal whose tenancy fee is held in escrow (`tenantFee.state` "held") names that shard as
  `$o.tenant`; the proposal carries it (`TransferProposal.tenantFeeShard`).
- Vectors: `tenant-tag.json` gains `identityTenancy` (28), `switchOffRefusals` (8), `escrowShards` (7) and
  `feeShapes` (13).
- Review follow-ups: a switch-off refusal that arrives after a transport failure is never retried untagged (the first
  send may have committed); after a switch-off retry the client sends untagged for 5 minutes without reading the
  tenancy (in memory, per client, never persisted; a change in the membership record ends it; an untagged send under that memory refused "name its shard", the switch now on, clears it and is sent once more, tagged, in the same call, and when that fresh read finds no usable tenancy the refusal is thrown with no second send, in every port alike; a send with a fee cap skips the memory, since the capped form names the tenancy id and the ledger accepts it with the switch off); a tenancy whose fee
  config the builder cannot use is sent untagged (the ledger decides) instead of blocking the send. `requests.json` and
  `results.json` are regenerated with the own-stream node read (`POST /a/stream`), which every harness now answers.

### Changed: no membership lease (2026-11-30)

- A tenancy membership has no lease any more (testnet contracts 1.0.168). The client no longer reads `tm.expires`: a member is judged on the record's hash and the
  tenancy's `revokedBefore` only, for a tagged transfer, a member-signed invoice, and paying an invoice as a member.
  A record past `expires` is still a member (it used to be refused with `TENANT_MEMBERSHIP_EXPIRED` or paid untagged).
  `TENANT_MEMBERSHIP_EXPIRED` is kept but no longer raised. The shared `tenant-tag.json` and
  `pay-invoice-tenancy.json` vectors gained the lease-less cases. The client assumes the lease-less ledger contracts that testnet runs.

### Added: `payInvoice` pays tenancy invoices and tenancy members (stage B; not yet proven live)

- `payInvoice(invoiceId, fixedExpireAt, tenantId, asMember)` pays a tenancy invoice (naming the creator's shard as `$o.invoiceTenant`, worked out as the contract proves it) and pays as a tenancy member (decisions 2026-11-29): a member always pays tagged, automatically for the invoice's own tenancy, otherwise with `tenantId` (`VALIDATION` without it). Refused before anything is signed: a live-signing tenancy (`TENANT_NEEDS_GATEWAY`), a suspended tenancy (`CONTRACT_REJECTED`), a payment that would need a co-signer's or the treasury's approval or a policy key paying tagged (`VALIDATION`), and a tenancy that cannot price the payment now or a creator shard that cannot be worked out (`NODE_UNREACHABLE`, retryable). A revoked or lapsed membership pays untagged. `asMember = PayInvoiceAsMember.REFUSE` is for a surface that cannot name a tenancy. `VarnirInvoicePayment` adds `serviceFee`, `payerFee` and `shardIds`. A tenancy member paying a HUB invoice is now refused unless it names its tenancy (it used to be signed untagged).
- New pure helpers `Invoices.memberPayTx`, `InvoiceTenancy.tenancyOf` / `creatorShard` / `unpriceable`, `Invoices.payInvoicePayerTenancy`, `payInvoiceMemberHereProblem`, `payInvoiceApprovalProblem`, `invoiceServiceFee`; `Invoices.payTx` takes `invoiceTenant`, `Invoices.payInvoiceDocProblem` takes `tenancy = true` (without it a tenancy invoice is still refused), `Invoices.payInvoiceFundsProblem` takes `payerFee`. Pinned by the shared `pay-invoice-tenancy.json` vectors (5 builds, 9 docChecks, 4 funds, 18 payerTenancy, 4 memberHere, 18 approvals, 8 creatorShard, 12 unpriceable; copied in by the build, `PayInvoiceTenancyVectorTest`); the hub vectors `pay-invoice.json` (3 builds, 41 checks) still pass. Ported from `@varnir/chain-client` (). Not yet proven live.

### Added: `payInvoice(invoiceId)` (not yet proven live)

- Pays an open hub ledger invoice from the identity's balance: one `payinvoice` transaction on `Varnir.CryptoTransfer`, no L1 transfer. Reads the invoice, the merchant wallet and the payer's balance from agreed ledger nodes and refuses before signing (`NOT_FOUND`, `ALREADY_SETTLED`, `VALIDATION` for an own, held or tenancy invoice, `INSUFFICIENT_BALANCE`); a lost reply re-reads the invoice (`ALREADY_SETTLED` if paid by this identity, else `OUTCOME_UNKNOWN`). `VarnirInvoicePayment` reports a new-recipient hold (`held`, `holdId`, `holdUntil`) or a co-sign `proposal`. New pure helpers `Invoices.payTx`, `Invoices.payInvoiceDocProblem`, `Invoices.payInvoiceFundsProblem`, pinned by the shared `pay-invoice.json` vectors (3 builds, 41 checks; copied in by the build, `PayInvoiceVectorTest`). The ledger switch `payInvoice.enabled` is off, so the ledger refuses it today. `send()` is unchanged and never routes here. Ported from `@varnir/chain-client`.

### Changed: open-invoice helpers keep a reserved entry

- `Invoices.openInvoicesOf` / `Invoices.nextFreeAmount` keep a wallet index entry that carries `reserved` (a held `payinvoice` payment) past its expiry, and an entry without a string `invoiceId` is not taken, as `Varnir.Invoices` `openIndexOf` and `@varnir/chain-client` do. A listed entry names its hold. Five new shared `nextFree` vectors pin the rule.

### Changed: the cancel of a held invoice payment names its wallet

- `cancelHeldTransfer` names the invoice's wallet as `$o.wallet` when the hold is a held ledger payment of an invoice (`Varnir.CryptoTransfer` `payinvoice`: the hold stream's `invoice.wallet`), which the contract requires so the invoice's reservation is cleared; any other hold's cancel is unchanged. New helper `WithdrawalHolds.heldInvoiceWallet`. Ported from `@varnir/chain-client`. Speed-up of such a hold is refused (next entry). Paying an invoice from a balance is not live (contract switch off). Not yet proven live.
- `speedUpTransfer` of a held ledger payment of an invoice (`Varnir.CryptoTransfer` `payinvoice`: the hold stream records `invoice`) is refused with `VALIDATION` before anything is signed or any code attempt is spent: its release needs the invoice's streams (`$o.wallet`, `$o.invoice`, and `$o.invoiceTenant` for a tenancy invoice), which this call does not name. Wait for the hold to end, or cancel it with `cancelHeldTransfer`. Any other hold's speed-up is unchanged. Not yet proven live.

### Added: ledger-invoice follow-ups (plan 6b; not yet proven live)

- **Transaction Exists on a create.** A retry whose rebuilt create the ledger already holds ("Transaction Exists", clean or after a node failed to answer) is never `CONTRACT_REJECTED`: with `fixedExpireAt` the SDK reads the wallet afresh and runs the retry lookup, then reads the invoice of the entry's two umids (`Invoices.entryUmidCandidates`: sha256 of the signed `$tx` bytes and of the whole entry as sent). Ours and open: returned and registered. Ours and paid, cancelled or expired: `ALREADY_SETTLED` with the new `VarnirException.invoiceId`. Anything else, or no token: `OUTCOME_UNKNOWN`. The same token therefore never makes a second invoice for an identical rebuilt create (same token, wallet and amount; classical keys at any build, every key at Activeledger build 51103 or more); below 51103 with a post-quantum key, or when the retry picks another wallet or amount, a second invoice is possible (the old "a paid first invoice makes a new one" behaviour is gone). Not yet proven live.
- **Member-signed tenancy invoices.** A member of a tenancy that allows them (`invoiceFee.memberSigned: true`, membership signing) signs a tenancy invoice itself: `Invoices.createTx(tenant = InvoiceTenant(..., memberSigned = true))` names the shard as `$o.tenant`, `createInvoice` appends `$r.tenant` and sends to the tenancy's family node, and `VarnirInvoice.tenant` (`VarnirInvoiceTenant`) carries the tenancy, shard and fees. `Invoices.invoiceTermsFor` ports Varnir.Invoices tenancyTerms. Other members get `TENANT_NEEDS_GATEWAY` before signing (the gateway path is not in the SDK). The tenancy is read before any claim without a token, and only after the retry scan missed with one. A wallet carrying the member's own tenancy's deposit fee is usable. Not yet proven live.
- **Deposit minimum.** `createInvoice` refuses an amount below the asset's published deposit minimum (`Invoices.ledgerInvoiceMinimumProblem`, the defaults of `@varnir/network-codes` deposit-minimum.ts) with `VALIDATION` before a wallet is listed or claimed and before anything is signed (a named wallet id and the token registry are read first). Not yet proven live.
- **Wording.** "Nothing was signed" is said only while true; after a signed, refused create the errors say "Every create this call signed was refused, so nothing was committed."
- The shared `invoices-followups.json` vectors (entry umids, tenancy terms, member-signed creates, deposit minimums) are copied in by the build and pinned by `InvoiceFollowupVectorTest`. The invoice test fake now derives the umid from the `$tx` bytes and refuses a duplicate with "Transaction Exists", as the nodes do.

### Fixed: invoice hardening pass (plan 6b)

- The past-token lookup no longer says "nothing was committed, a new token is safe": the lookup sees only OPEN invoices, so a miss may be an invoice since paid, cancelled or expired. `NOT_FOUND` now says no OPEN invoice exists and to check `listInvoices` (and payments) before creating another with a new `fixedExpireAt`; the before-window `OUTCOME_UNKNOWN` message is reworded the same way.

- A token invoice's address and decimals now come from the token registry stream read from the ledger nodes with the agreed invoice read (never the gateway's `listTokens`/`getToken`, which a lying or stale gateway could have used to sign wrong decimals or another token's address). Unreadable registry: retryable `NODE_UNREACHABLE`, nothing signed; `enabled: false` tokens and decimals outside 0-36 are refused; several enabled matches for a symbol is ambiguous. `VarnirToken` gains `enabled`.
- A no-token `createInvoice` whose submit no node answers is now `OUTCOME_UNKNOWN` (check `listInvoices()`; do not retry blindly; pass `fixedExpireAt` from the start), no longer a retryable `NODE_UNREACHABLE` that a repeat in `next_free` mode would turn into a duplicate.
- The quorum-1 allowance for invoice reads is explicit: the config's invoices contract is the known testnet's, or the new `allowSingleNodeInvoiceReads` client option is set; otherwise `max(nodeReadQuorum, 2)`. It no longer keys off `config.name`. Fewer configured ledger nodes than that is `VALIDATION` up front naming the number; the unreadable-wallet message carries the read's own reason.
- A retry token already in the past with a short `expiresIn` runs the lookup-only path instead of failing `VALIDATION`.
- A retry scan whose listed wallet the nodes agree does not exist is `OUTCOME_UNKNOWN` (it may be the first call's fresh claim); it was skipped before.

### Fixed: invoice reads and claims (follow-up review of the ledger invoices)

- An unreadable LISTED wallet no longer causes a claim: a failed read is a retryable `NODE_UNREACHABLE` with nothing signed or claimed; a wallet the agreed nodes say does not exist is unusable, and a wallet is claimed only when every candidate was read and found unusable.
- A named wallet (`walletId`) or an invoice to cancel that cannot be read is never `NOT_FOUND`: only an absence the nodes agree on is. Otherwise `OUTCOME_UNKNOWN` with `fixedExpireAt` (named wallet) or a retryable `NODE_UNREACHABLE`.
- Every invoice read that decides where a payer pays (wallet owner/address/network, the retry lookups, the clash recompute, cancel) uses the agreed node read with the gateway fallback OFF and, off the testnet, at least `max(nodeReadQuorum, 2)` agreeing nodes.
- A freshly claimed wallet is read again with backoff (0.25, 0.5, 1, 2, 4 s) until the ledger shows this identity as its owner; a wrong owner is refused at once; after the budget `OUTCOME_UNKNOWN` carrying `walletId`.
- A clean amount-taken refusal that a fresh read shows free follows the node's number only when it is a sane adjustment (above the current amount, at most 50 above the asked one, at most 30 digits), else `CONTRACT_REJECTED` "try again".
- `createInvoice` / `cancelInvoice` refuse with `VALIDATION` when the config has no ledger nodes.

### Changed (breaking): invoices are created on the ledger

- `createInvoice` now builds, signs and sends a `Varnir.Invoices` `create` locally (own owner key, nodes direct, like `send`), then registers the display copy with the scanner (`POST /api/invoices` with `ledgerInvoiceId`). Signature: `createInvoice(name, amount, chain = null, walletId = null, currency = "native", newWallet = false, keyMethod = "standard", expiresAt = null, expiresIn = null, onAmountTaken = "refuse", description = null, reference = null, callbackUrl = null, fixedExpireAt = null)`. It reuses a wallet the account already owns, declines an amount already open on the wallet and names the next free one (`VarnirException.nextFreeAmount`; `onAmountTaken = "next_free"` opts in to using it, with `amountAdjusted`), and returns the invoice with `address`, `chain`, `token`, `amount`, `rawAmount`, `walletId`, `expiresAt`, `umid` and `registered`/`registrationError`. A tenancy member gets `TENANT_NEEDS_GATEWAY`; a network whose config has no `invoices` contract gets `VALIDATION` naming it. `fixedExpireAt` is the retry token and the invoice's expiry; `VarnirException.walletId` names a wallet a failed call claimed. The retry rules are those of the shared plan, the same as the Python reference.
- Added `cancelInvoice(invoiceId)` (`Varnir.Invoices` `cancel`), `registerInvoice(invoiceId, name, ...)`, `VarnirInvoiceCancel`, `VarnirInvoiceRegistration`, and the pure helpers in `Invoices` (`createTx`, `cancelTx`, `idOf`, `indexKey`, `nextFreeAmount`, `parseAmountTaken`), pinned byte for byte by the new shared `invoices.json` vectors (copied in by the build, as the others). The testnet config now lists the `invoices` contract.
- **Renamed:** the old scanner-only path (`createInvoice(walletIds, ...)` / `createInvoice(NewInvoiceWallets, ...)`) is now `createScannerInvoice`, for a network whose scanner has not switched invoices onto the ledger. Its request vector is unchanged. The old signatures stay as `DeprecationLevel.ERROR` stubs that point there.
- The pay-to address, owner and chain of the invoice's wallet are read from the agreed ledger document before anything is signed (a gateway listing only names the id; a listing that disagrees is skipped). On an amount-taken refusal the SDK ignores the number the node names and recomputes the next free amount from a fresh read (at most 50 above the asked amount, at most 30 digits). `VarnirException.nextFreeAmount` is set only where the SDK computed it, never parsed from a message. An unknown chain is `VALIDATION`.
- Only the identity's own owner key (stake 100) can create or cancel an invoice on the ledger: a scoped `offledger` key with `invoices:create` cannot.

### Added: the tenant deposit fee

- `TenantTag.quoteDepositFee`, `TenantTag.depositFeeCharged` and `TenantTag.parseDepositFeeRule`: the tenant deposit fee on one credited amount (max(floor(amount x bps / 10000), min), plus the activation on a wallet's first credited deposit, never more than half the amount), what the ledger charges (the lower of the wallet's `depositFeeRule` snapshot and the tenant's current rule clamped to Varnir's ceiling; the snapshot only on a wallet of the rule's tenant, the activation derived from the wallet: its snapshot row has one and `depositFeeActivated` is unset; a hex token looked up in lower case; a malformed row is no row), and reading the snapshot off a wallet's state. Pinned by the shared `deposit-fee.json` vectors.

### Added: payout status "Awaiting refund" (2026-11-23)

- `payoutStatus(status, outcome, kind, hold, refundAt)` (and `PayoutStatuses.payoutStatus`): a payout the network refused at the gas estimate reads "Awaiting refund" (`PayoutStatuses.AWAITING_REFUND_LABEL`) until its refund time, then "Failed — refunded" with the same reason; one that went through after all reads "Confirmed". Shared `core.json` vectors.

### Removed

- Removed: `consolidate()` (the gateway route was removed; consolidation runs inside the gateway)

### Fixed

- The client's memory of held transfers no longer grows without bound in a long-running process, as in the reference. `waitForTransfer` drops an entry when it sees the hold released, and `speedUpTransfer` (on release) and `cancelHeldTransfer` drop the one they act on; entries older than a hold lasts (24 h) are evicted on the next insert; at most 1,000 are kept, oldest first. Forgetting a hold is a direct lookup, not a scan. A hold that `waitForTransfer` sees cancelled elsewhere is still remembered (until it ages out), so a repeat `waitForTransfer` still rejects at once. Guarded by a lock on the map. No public API change.
- A recovery record whose `target` is an empty string is no record, as the reference now reads it: `getRecovery` answers `null` and the session methods raise `NOT_FOUND`, rather than signing `$o.target.$stream: ""`. Pinned by two new `results.json` cases.

- `submitRecoveryCodes`, `finalizeRecovery` and `expireRecovery` no longer read an unreadable recovery record as a missing one. A missing record stays `NOT_FOUND`; a read that failed is `NODE_UNREACHABLE`, retryable, with the read error as the `cause`. The record read now moves on to the next gateway on a non-2xx, as the reference does. Nothing is signed or sent in either case. `getRecovery` itself is unchanged: it still answers `null` for any failure. Pinned by nine new `results.json` cases.
- `Transport.gatewayGet` (every unchecked gateway read: `getIdentityStream`, `getBalances`, `listTokens`, holds, proposals, receipts and the rest) moves on to the next gateway on a 5xx, as it already did on a transport failure. Before, the first gateway's 5xx body was read as the answer: the gateway's fast 503 `{error: "Store unavailable"}` (store outage) would have made `getBalances` and `listTokens` see empty state. Every gateway failing is `NODE_UNREACHABLE`. A 4xx is still read as the answer. `gatewayPost` and `sendToAnyNode` never move on because of a status, so nothing is sent twice. The per-host exchange is now one seam (`gatewayExchange`) under both walks, which the results-vector transport scripts so the real walking rules are tested. Pinned by new 503 cases in `results.json` and `GatewayWalkTest`.
- `getRecoveryConfig` moves on to the next gateway on ANY non-2xx (the checked walk), as the reference does. It stopped at the first gateway's 4xx and answered `null`. The results-vector transport used to treat every non-2xx as a dead host, which hid this from the "configured after a 404" case; scripting the per-host exchange instead exposed it.

## 0.9.0 - 2026-11-12

### Added

- SDK parity wave 1 (Kotlin/JVM). Everything below follows the TypeScript
  reference and is held to the shared vectors (`requests.json`,
  `results.json`, `core.json`):
  - The order book is read from `GET /book/orders` first and falls back to
    `/orders` when the answer is not a list. `getOrderBook`, `marketOrder` and
    the advisory reserved/available guard use it. The guard is new: `send`,
    `transferOnLedger` (a tagged transfer is checked against amount plus fee),
    `createOrder` and `buildSwap` refuse a debit that would strand the
    identity's own open orders (`INSUFFICIENT_BALANCE`); an unreadable book lets
    the operation proceed unless the client is built with
    `strictReservedGuard = true`. `VarnirBalance` gains `reserved`,
    `available`, `reservedKnown` and `held`, and `getBalances` lists a
    partition that is only held.
  - Order proposals: `placeOrder`, `proposeOrder`, `getOrderProposal`,
    `listPendingOrderApprovals`, `approveOrder`, `voidOrderProposal`,
    `releaseOrderHold`, and the pure `orderNeedsApproval`.
  - New-recipient withdrawal holds: `getTransferHold`, `speedUpTransfer`,
    `cancelHeldTransfer`, `getWithdrawalHoldSetting`, `setWithdrawalHold`,
    `learnKnownAddresses`, `SendResult.hold`, and the `WithdrawalHolds` helpers
    (`withdrawalHoldKey`, `ledgerHoldKey`, `holdKeyNetwork`, `normaliseCode`,
    `isPlausibleCode`, `holdKindOfDoc`, `parseTransferHold`,
    `holdFromResponses`, `readWithdrawalHoldSetting`). `waitForTransfer` refuses
    a held payment with `WITHDRAWAL_HELD`, takes an optional `hold` or a
    `SendResult`, and throws `CONTRACT_REJECTED` for a receipt that reports
    `success: false`.
  - Wallet check: `checkWallet`, `quoteWalletCheck`, `listWalletChecks`,
    `getWalletCheck`, `shareWalletCheck`, `revokeWalletCheckShare`, with
    `WalletCheckException`, `PriceTooHighException` and
    `ChargePendingException`.
  - Social recovery: `setupRecovery`, `updateRecovery`, `revertRecoveryUpdate`,
    `disableRecovery`, `cancelRecovery`, `getRecoveryConfig`, `getRecovery`,
    `submitRecoveryCodes`, `resendRecoveryCode`, `finalizeRecovery`,
    `expireRecovery`, `SocialRecovery.recoveryIds` and `startRecovery`.
  - `leaveTenant`.
  - Pure helpers: `signMessage` / `verifyMessage` (the Varnir Signed Message
    prefix), `findLookalike`, `payoutStatus`, `PlanLimits.parsePlanLimit` and
    `advancedOfferedOn`, `marketsAccessMessage`, `membershipMasterOf`.
  - New error codes: `IDENTITY_RECOVERED` (with `newIdentity`),
    `WITHDRAWAL_HELD` (with `holdId`, `holdUntil`), `HOLD_CODE_INVALID`,
    `HOLD_SPEEDUP_LOCKED`, `HOLD_OWNER_KEY_REQUIRED`, `HOLD_NOT_ACTIVE`, and the
    wallet-check codes `CHECK_NOT_ENABLED`, `INSUFFICIENT_CREDITS`,
    `QUOTE_EXPIRED`, `HOLD_REJECTED`, `PRICE_TOO_HIGH`, `UPLOAD_REJECTED`,
    `RATE_LIMITED`, `CHARGE_PENDING`, `CHECK_UNAVAILABLE`. `PLAN_LIMIT` now
    carries the parsed refusal (`planLimit`).
  - The testnet config carries the `recovery`, `plans` and `plansConfig` ids.
  - A test that fails when `requests.json` records a method nothing here drives
    (or an `UNPORTED` entry is stale), and a reader for `results.json`.

- Tenant-tagged transfers: `transferOnLedger(..., tenant = TenantRef(id))`
  builds a member's tagged transfer in the tenant's `membership` signing mode
  (the same transaction the tenant gateway's `/v1/prepare` builds, byte for
  byte), signs it and sends it to the ledger nodes itself, with no tenant
  gateway. `SendResult.tenant` carries the shard and the fee quote. New
  `TenantTag` (builder and the shard, fee and membership functions),
  `TenantQuote`, `TenantRef`, `TenantTagInfo`.
- Reading the tenant master, a sub-tenant's parent and the member's `tm`
  straight from the public nodes: `NodeRead.readStreams` posts
  `/a/stream` to ONE node by default (`nodeReadQuorum` 1, a `VarnirClient`
  argument, minimum 1): nodes are tried in configured order, the first usable
  answer is believed as sent, and a node that gives no answer falls through to
  the next (all failing gives `TENANT_READ_FAILED`). `nodeReadQuorum >= 2` is
  strict mode: every node at once, accepted only when that many agree on
  `_rev`, `umid` and content. `nodeReadGatewayFallback` (default `false`)
  adds an opt-in read through the gateways for a read that reached no quorum.
  The request sends its own `User-Agent` (`varnir-sdk-jvm/...`), because
  Cloudflare in front of the nodes refuses some default agents with `403
  error code: 1010`.
- New error codes `TENANT_NOT_MEMBER`, `TENANT_MEMBERSHIP_EXPIRED`,
  `TENANT_NEEDS_GATEWAY` and `TENANT_READ_FAILED`, raised client-side before
  anything is signed.
- `EntryNode` and `Transport.sendToStreamNode`: rendezvous hashing over node
  positions (same vectors as the TypeScript client and the minigate), so a
  tagged transfer enters at the tenant family's node; a lock refusal is resent
  up to four times in all.
- Bitcoin Signet (`btc-signet`), beside `btc-testnet4`: the Bitcoin address
  table knows it (the same format as testnet4: `tb1...`, P2PKH 0x6f, P2SH
  0xc4; mainnet and regtest addresses are refused on it), and it is on the
  testnet chain list, from the regenerated `networks.json` and vectors.
- A new wallet for each invoice: `createInvoice(newWallets: NewInvoiceWallets,
  name, amount, ...)` claims one wallet per distinct chain and assigns them
  all in ONE AssignOwner transaction, then raises the invoice on exactly those
  wallets and returns them on `VarnirInvoice.wallets`. The request body gains
  `"newWallets": true` as its last key; without `newWallets` it is
  byte-for-byte unchanged. It is a separate overload, so wallet ids and new
  wallets cannot be mixed; a `native` invoice with more than one chain is
  refused before any wallet is created. Mirrors the TypeScript SDK's
  `createInvoice({newWallets})`. While the API's wallet index catches up with
  the new wallets, a refusal matching "every wallet must belong to this
  identity" is retried (re-signed) every 1.5 s, up to 10 times; invoices on
  existing wallets are never retried.
- `createWallet` and new invoice wallets share one claim-and-assign path: a
  ledger refusal matching "Key already assigned" (another caller took the
  same pool wallet) is retried with fresh claims for every wallet, up to three
  attempts in all; any other refusal is thrown at once.

### Changed

- `VarnirBalance` and `SendResult` gain fields with defaults, which changes their constructor, `copy` and `componentN` signatures: Kotlin source is unaffected, Java and binary callers are not.
- `listTransactions` defaults to 25 rows, as the reference does (it was 20).
- `submitSwap` refuses a swap carrying NO signature; one signature is sent (the
  reference does not count them, and the recorded request carries one). It used
  to refuse anything under two.
- `getBalances` names an unknown token by its key and a legacy `USDT` / `TETHER`
  ticker by its symbol and scale, as the reference does (the symbol was null).
- `SpendPolicy` gains `coSignOver`, `recipients` and `assetsAllowlisted`, and a
  policy is written with `version: 1`, as the reference writes it.
- `waitForTransfer` defaults to a 120 s timeout polled every 2 s (was 30 s / 1 s).
- Request-signed scanner calls go through `Transport.apiExchange`, so a test
  transport can script them.

- `createWallet()` sends `?identity=` on the pool claim, so the gateway can
  refuse an account already over its plan's wallet allowance. That refusal
  (`code: plan_limit`) now throws `VarnirException` (`PLAN_LIMIT`, a new code) with
  the gateway's message at the first gateway instead of trying the next one.
- `send()` now checks the destination for the requested network before the
  by-address lookup and before signing, and refuses with `VALIDATION` (nothing
  is looked up, signed or sent). Inputs now refused that were passed through
  before: a mixed-case EVM address with a bad EIP-55 checksum; an address with
  surrounding whitespace; an EVM address without `0x`; a Tron address in its
  42-hex `41...` form (only the `T...` base58check form is a destination);
  an upper-case 64-hex identity id (identity ids are lower-case); an identity
  id under `settlement` `l1` (it is a ledger target, not an L1 address); an
  address of the wrong family for the network (a Tron address on an EVM
  network, an EVM address on Tron or Bitcoin, a mainnet Bitcoin address on
  testnet4); and any network whose family has no destination rules (Solana
  today), which fails closed. A send with no destination is refused too where
  the type allows it. Core contract section 5.2.

### Changed (scanner API, no SDK code change)

- `createInvoice` with a native coin (`currency: "native"`), or a token that
  is not a USD stablecoin, now needs every wallet on ONE network: wallets on
  more than one network are refused with HTTP 400 ("An invoice in a native coin
  or a non-stablecoin token accepts wallets on that coin's network only.").
  Stablecoin invoices may still span networks. The scanner also accepts a
  `currencies` list (several USD stablecoins, each payable as the full amount),
  which this SDK does not send yet.

### Added

- Arbitrum Sepolia is a chain: `Networks.ARB_SEPOLIA` (`"arb-sepolia"`).
- Polygon Amoy is a chain: `Networks.POLYGON_AMOY` (`"polygon-amoy"`).
- Base Sepolia is a chain: `Networks.BASE_SEPOLIA` (`"base-sepolia"`, its own
  ledger code), from the regenerated `networks.json`.

## 0.1.0 - 2026-09-28

### Changed

- Activeledger's SDK now comes from Maven Central as
  `io.github.activeledger:activeledger:1.0.0` (renamed from `activeledger-sdk`;
  0.4.0 was the last GitHub-release build). The ivy repository is gone.

### Fixed

- **A co-sign proposal behind a lagging read.** `send` / `transferOnLedger`
  decided "held or sent" by reading the streams the transaction created, and a
  not-found read meant "not a proposal". Under Activeledger v5's P2P commit the
  gateway can read a node that has not written the commit yet, so a held
  transfer was reported as sent. Every created stream is now re-read with
  backoff (six reads over ~7.75 s), pinned by the generated `readback.json`
  vectors. If one never appears, the call raises the new `OUTCOME_UNKNOWN` error
  code carrying the committed umid: the transaction committed and must not be
  resent. A thread interrupt during that read-back also throws `OUTCOME_UNKNOWN`
  (the `InterruptedException` as `cause`, interrupt flag restored), not a bare
  interrupt.

- **`confirmTransfer` on a held on-ledger transfer.** The confirm named no recipient, so
  the contract had nobody to credit and the confirm failed in commit (engine
  1301). It now names the proposal's stored recipient stream on `$o.to` as
  `{"$stream": id}`, exactly as `@varnir/chain-client` does. The contract
  checks it and restores the wallet and address from the proposal. Pinned by
  the `confirmTransfer.heldTransfer` request vector. `TransferProposal` gains `entry` and `recipient` (`ProposalRecipient`).
- A transfer proposal raised before the ledger stored a recipient is refused
  with `VALIDATION` ("proposal predates recipient storage; void and
  resubmit") before anything is sent.
- The confirm now sends the reference's shape: `$entry` `"sign"` with the
  stored terms restated on `$i.owner`. It used to send `$entry` `"confirm"`
  with only `$stream`, which the contract accepted but no vector pinned.
- Needs the matching Varnir.CryptoTransfer deploy.
