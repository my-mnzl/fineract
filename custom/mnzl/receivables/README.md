# Native receivables authorization

Historical commands require a grant from `POST /v1/mnzl/receivables/authorizations/v2`.
The strict `nativeHistoricalAuthorizationV2` request and response contain the existing
`authorizationId`, `scopeHash`, `approvedBy`, `effectiveFrom`, `effectiveThrough`
and `mode` fields, plus required `commandPayloadHash`.

Finalize the entire command, including its original operation and idempotency IDs and
`executionAuthorization`, before calculating the digest. `commandPayloadHash` is the
lowercase SHA-256 of the complete command serialized with JSON Canonicalization Scheme
(JCS). No command fields are omitted. The digest lives in the separate grant, so there
is no self-reference. `executionScopeHash` retains its existing opaque basis meaning.

For a new historical effect, native execution computes the command digest and checks
it against the stored grant in addition to existing permissions, revocation, dates,
period state, mapping, ownership and expected-version checks. Reusing a grant with a
changed command is rejected. Reissuing the same grant ID requires equality of every
immutable grant field; it never changes or reactivates the stored grant.

The legacy `/authorizations` issuance endpoint returns `UNSUPPORTED_VERSION`. Existing
grants without a command digest cannot authorize new effects and cannot be upgraded
from a caller assertion. The forward migration leaves these grants unbound. Exact
already-persisted operations remain readable and replayable, including after their
grant expires or is revoked; changed payloads still conflict. Saved commands, receipts
and financial dates are not rewritten.

Issuance preserves the existing policy: the authenticated user needs
`CONFIGURE_MNZL_RECEIVABLES`, and `approvedBy` must identify that user. It does **not**
enforce separation from the configured integration user or establish independent
maker/checker approval. This change does not implement continuation of stale CURRENT
commands. CURRENT command and capability shapes remain unchanged.

The native database CI matrix verifies bound execution, payload substitution rejection,
immutable issuance, disabled legacy issuance, unbound legacy rejection, durable replay
and rollback of a failure after native journal posting on MariaDB, MySQL and PostgreSQL.

## Core office accounting closures

New native effects share a dedicated office accounting lock with core GL-closure
creation and deletion. Journal posting applies the core inclusive boundary: a posting
date on or before the latest office closure returns `PERIOD_CLOSED`. The actual
posting date is checked, including historical and adjusted closing dates. Existing
custom period guards remain in force; exact persisted replay precedes the new lock.

Closure creation and deletion increment `m_office.accounting_closure_version` while
holding the office lock. The physical epoch is intentionally unmapped in the office
entity so ordinary office edits cannot overwrite it. Financial commands use
`READ_COMMITTED` under the scope and office locks, so a command waiting for a
committed closure reads the new closure and rejects the closed posting date with
`PERIOD_CLOSED`. A command that acquires the office lock first finishes atomically
before closure creation proceeds. This also lets concurrent identical commands read
the winner's durable result after waiting for the scope lock. Standalone reads and
period proofs retain `REPEATABLE_READ`; internal close reads join the existing locked
command transaction. Comment-only closure updates and ordinary office lookups retain
their existing behavior.

The real database matrix checks closed/equal/open date boundaries, exact replay after
closure, native-first serialization, and a command that reads before a competing
closure commits. It checks `PERIOD_CLOSED`, unchanged financial counts after rejection,
and identical fresh-retry rejection on all three databases.

## Observed posted-period proof

`GET /period-activity-proof?postingPeriod=YYYY-MM&eventWatermark=W` requires both
parameters and the existing scoped READ authority and mapping headers. `W` must not
exceed the current scoped event watermark. The version 1 response covers **all scoped
events** posted to that period through `W`, including HEL events without custom
journal lines. Its monetary proof covers only actual journals in deterministic
`R` + first 40 event-key character transactions. Ordinary HEL loan/disbursement/fee
journals are explicitly excluded; this is not a whole-native-book report.

One read-only repeatable-read transaction validates stored event identifiers, period
and content hashes against the immutable JSON and recomputes each event hash. It
compares event lines, registry rows and independently enumerated actual GL rows in
both directions. Missing rows, unregistered extras, changed amounts/accounts/sides,
reversed custom rows and wrong posting dates fail with `JOURNAL_MISMATCH`. It examines
expected event transactions across all dates and actual-period rows from other
scoped event transactions, so a period filter cannot hide shifted journals. Normal
custom reversals append opposite unreversed lines and remain in gross counts and
debit/credit totals, even where their net is zero.

`observedGl.semantics = CURRENT_AT_REPEATABLE_READ`: the event watermark freezes
membership, **not historical GL row values**. `observedAt` describes when this read
observed the database, not a reusable database snapshot identifier. Store the returned
proof with the captured report. Re-reading can observe changed native rows and fail;
it must not be presented as historical as-of reconstruction.

All amounts, counts, watermarks and IDs are decimal strings where applicable. Account
`netMinor` is debit minus credit. Account controls are sorted lexically by original
mapping revision, semantic account, native GL ID and currency. Explicit zero rows
cover the complete current approved mapping; observed older-mapping groups retain
their original attribution without inventing a complete historical zero-account
population. Components remain verified event metadata, not a separate native GL
classification.

All hashes below use lowercase SHA-256 over JCS UTF-8:

- `selection` consists exactly of response `schemaVersion`, `tenantId`,
  `postingPeriod`, `eventWatermark`, `readAccountMappingRevisionId`, `coverage`, and
  `excludedJournalPopulations`.
- `eventManifest.sha256` hashes `{selection, events}`, where `events` contains
  `{eventId, contentHash}` for every included event, sorted by event ID ascending.
  The count includes zero-line events. Existing `/events` pagination at the same `W`
  supplies immutable bodies; consumers filter `postingPeriod`, sort and verify this
  count and hash, detecting omitted zero-net pairs.
- `observedGl.sha256` hashes `{selection, rows}`, with actual rows sorted by numeric
  journal ID ascending. Each row contains exactly `journalId`, `eventId`,
  `transactionId`, `entryDate`, `nativeGlAccountId`, `currency`, `side`, `amountMinor`,
  boolean `reversed`, `originalMappingRevisionId`, `accountKey`, and `sourceLineId`.
  Raw observed rows are committed, not returned as a new mutable paging protocol.
- `proofHash` hashes the complete response before adding `proofHash`.

Each candidate event, registry and actual-journal SQL query fetches at most 100001
rows. More than 100000 candidates, or more than 100000 included event lines, fails
with `INVALID_DATA`; no partial/truncated proof is returned. This initial bound
applies to scoped candidates through the watermark, not just the requested month.

## Managed native configuration

`accountMappingRevisionId` identifies the entire immutable native configuration,
including policy and calculator compatibility. Every content change requires a new
ID, even when the physical GL mapping stays the same. Configuration hashes use JCS
with `accountMap` sorted by `accountKey`; reordering mappings is not a change.

Use `GET /configuration/active` to plan against the current configuration/hash, or
its explicit null result before bootstrap. Existing `POST /configuration` bootstraps
an active configuration and remains exact-replay-only. Stage subsequent snapshots
with `POST /configuration/revisions`, then activate with
`POST /configuration/activations`, supplying the target hash, unique activation ID
and expected active revision. Reuse the activation ID and identical payload after
an uncertain response. Replays return their recorded outcome without reverting a
later activation. Retired revisions cannot reactivate; rollback uses a fresh ID.

Activation serializes with financial commands and fails while a close is PREPARING.
Scope and office are fixed at bootstrap. Once the book has any commands, physical
GLs, purchased product, bank reference and HEL settlement routing cannot change.
Configured HEL requires an ordinary loan product, a noncash payment channel mapped
to settlement clearing, and paymenttype-applicable-for-disbursement-charges enabled.

`GET /configuration` with a historical mapping header returns the immutable snapshot
under the current principal's authorization. Commands keep their original JSON and
hashes: exact completed replay precedes active-revision validation, while an old
unexecuted approval cannot run under a newly active configuration. Historical
proofs and HEL journals resolve their original revision, not the current GL map.

`GET /configuration/runtime` exposes the lifecycle version and build-time native
source/OpenAPI hashes separately from declared `calculatorBuild` compatibility.
An application image release alone does not change calculator compatibility.

For source-archive builds without Git metadata, supply the exact source commit with
`-PreceivablesSourceRevision=<40 lowercase hexadecimal commit SHA>` or
`RECEIVABLES_SOURCE_REVISION`. The Gradle property takes precedence over the environment
variable; otherwise the build reads `git rev-parse HEAD`. Missing or invalid provenance
fails the metadata-generation task with instructions. This revision describes the source
artifact and must not be substituted with the configurable `calculatorBuild` value.

Bootstrap, staging and activation requests emit `mnzl.receivables.configuration` JSON
log events with actor ID, hashed authenticated tenant, revision/activation identifiers, outcome,
rejection code and latency. Each event describes one HTTP attempt after transaction
completion; activation retries retain the original `activatedAt`. `expectedActiveRevision`
is the caller's precondition, while `sourceRevision` is the recorded predecessor on
success. Logs exclude configuration bodies and financial contents.

## Calculation versions

Every purchase pins one accretion rule on the account. The calculation basis names
it in `calculationVersion`: `EG_RECEIVABLES_ACT360_DAILY_V1` (daily compounding,
the default and the only value earlier bases could carry) or
`EG_RECEIVABLES_ACT360_SIMPLE_V1` (simple interest between cheques, capitalised
on cheque due dates; see the maths module README). Pricing is identical under
both, so accepted account prices never depend on the version; the solved yields,
projections, resets, modifications, substitutions, adjustment lots and forecast
discounting do. The pinned version lives in the segment snapshot and in
`m_mnzl_r_segment.calculator_version`; every later event on the account, and any
segment it spawns, keeps it. Rows written before the simple rule existed carry the
daily id already, and snapshots without the field measure as daily, so no
migration is needed. A calculation request must carry the same version as its
basis, and `RESET`, `SETTLEMENT` and `IMPAIRMENT` requests name the version of the
wire position they rebuild. For a simple-rule position the measurement legs'
`segmentStartDate` is the start of the rebuilt segment (all legs must agree and
it cannot follow the measurement date), because simple legs between two cheques
are shares of the balance walked from that start; daily legs still rebuild from
the measurement date as before.

Every position names its account's pinned `calculationVersion`, and measurement,
accrual, lots and settlement are per account, so one command may touch accounts
under different versions (a period close over DAILY_V1 and DAILY_V2 accounts, or
a developer settlement across daily and simple lots). The event-level
`calculationVersion` is present only when every position shares one version (the
daily default when the event touches no account) and omitted otherwise. Sealed
events written before positions named their version are never rewritten; reads
take their positions' version from the event level.

`GET /capabilities` keeps `calculationVersion` as the daily default and adds
`calculationVersions`, the list a caller may pin at booking under the active
account mapping revision (DAILY_V2 only once it routes the admin fee set). Financial events
report the shared version of the accounts they touched, if any (the default when
an operation touches no account). `GET /configuration/runtime` is unchanged.

The Docker-backed database integration test books a simple account beside a
daily one, reloads the segment for a later reset, and checks the
pinned version on the segment row, the event and the adjustment lot, the
simple-rule journal amounts, and the refusal of a mixed-version settlement.

## Admin fee

The purchase fee (`adminFeeMinor`, `A = round(G × feeRate)`) is either deferred
(DAILY_V1, SIMPLE_V1: credited to `deferredAdminFee` and amortised through the net
EIR) or recognised in full at purchase under `EG_RECEIVABLES_ACT360_DAILY_V2`. A
DAILY_V2 purchase, historical or not, posts DR `contractualReceivable` face, CR
`deferredDiscount` `F − G`, CR `acquisitionClearing` net cash and CR
`adminFeeIncome` `A` (component `ADMIN_FEE`), with no deferred fee line; amortised
cost after purchase is `G` and `deferredAdminFeeMinor` stays zero. Pricing
projections report the upfront fee as the purchase month's `adminFeeIncomeMinor`,
outside `interestIncomeMinor`; for deferred versions that field is the fee's EIR
accretion inside interest income. `m_mnzl_r_account.purchase_fee_minor` stores the
purchase admin fee under every version.

A rate change under DAILY_V2 moves the fee with the price. `RESET_RATE` and the
`RESET` calculation take an optional `adminFeeRate`, which a command must give
as the account's own `feeRate`. The price change `D` is then split into
`A = round(|D| × adminFeeRate)` on `adminFeeIncome` (component `ADMIN_FEE`) and
the rest on the developer's lot: a rise posts DR `developerReceivable` `|D| − A`,
DR `adminFeeIncome` `A`, CR `deferredDiscount` `|D|`, and a fall the reverse. The
calculation returns the signed `adminFeeChangeMinor`. Without `adminFeeRate` the
whole change stays on the developer, so earlier commands replay unchanged. The
fields are refused for versions that defer the fee. Deploy this build before a
caller that sends them.

Configuration revisions hold exactly one account set. The legacy set, approved
before the admin fee, names the deferred fee `deferredIntegralFee` and has no
`adminFeeIncome`; the admin fee set renames it `deferredAdminFee` and adds
`adminFeeIncome`. Reads, ledger posting, controls and period proofs use current
keys under either set, so legacy revisions and their historical proofs keep
validating and deferred-fee versions post under either. DAILY_V2 bookings require
an active admin fee set and otherwise fail with `FINERACT_CAPABILITY_MISSING`.
The only account map change a used scope accepts is legacy to admin fee set with
`deferredAdminFee` on the same GL account as `deferredIntegralFee`; activation
inserts the new account map rows and drops the renamed one. Activating that
revision is an operational step.

Hash-sealed records keep their stored bytes and hashes: commands, events and their
journal lines, account terms, configuration revisions and period snapshots.
`ReceivablesLegacy` aliases their integral fee field names, account key and journal
component to the admin fee names when parsed (event positions, journal readback,
controls, proofs, copied terms); hashes are always computed over the stored JSON.
A stored command payload carrying legacy names replays idempotently against its
stored payload hash, while a new command must use current names. Unhashed segment
snapshots are migrated in place by changeset `0008`. The events feed and
configuration reads return sealed records unchanged.

## Lightweight pricing estimates

`POST /pricing-calculations` accepts `includeProjections: false` on a `PRICE`
request and returns `calculationType: PRICE_ESTIMATE`. The response contains the
validated calculation basis, exact per-account face, gross purchase price,
admin fee and net cash, plus portfolio totals. It does not include analytical
yields, balance projections or monthly accounting income. Authentication, native
scope authorization, build/version validation and the complete basis hash are
unchanged. Estimates reject accepted-account-price overrides and perform no
financial writes.

Both estimate and full pricing use `ReceivablesMath.priceAmounts`, including the
same present-value precision and per-account rounding. Full pricing additionally
solves yields and builds projections. Omitting `includeProjections` preserves the
full `PRICE` response. Estimate work checks a five-second deadline between
accounts and rejects with `PRICING_TIMEOUT` when exceeded; a partial portfolio is
never returned as complete.

## Project acquisition rates

Capabilities advertise `projectAcquisitionRateVersion: "1"`. Pricing and purchase
commands accept either the original corridor observation/rate/spread basis or an
`acquisitionRateBasis` with `kind: "PROJECT_RATE"`, the project and rate revision,
revision content hash, effective date, pricing date, next-day rate lookup date,
and `annualNominalRate`. The shapes are exclusive: project pricing never needs a
corridor observation or synthetic spread. Full pricing and estimates use the
same supplied annual rate; fees, ACT/360 pricing and pinned accretion versions
remain unchanged.

MNZL selects negotiated terms. Native validates the supplied dates and rate,
includes their exact provenance in the basis hash and stores the original basis
on booking. It does not look up a project's latest rate. Legacy bases and hashes
remain unchanged. `RESET_RATE` rejects project-rate accounts before accrual or
correction effects; a later corridor or project revision cannot reprice them.
Existing legacy reset records and exact command replay remain supported.

Deploy MNZL readers that accept the optional capability and both basis shapes
before this native build advertises it. Keep that compatibility for rollback;
an older reader or calculator cannot safely process new project-rate offers.

## Historical acquisition recording

Capabilities advertise `historicalPurchaseVersion: "1"`. `BOOK_HISTORICAL_PURCHASE`
requires `RECORD_HISTORICAL_MNZL_RECEIVABLES` in addition to execute permission.
It accepts one operator and a source/basis-bound acknowledgment, with empty
approver and approval-evidence lists. Historical dates still require the existing
command-bound reconstruction grant; period, configuration and replay rules apply.

The command recognizes the same exact-face native loan and measured purchase
basis as `BOOK_PURCHASE`, crediting acquisition clearing without claiming a bank
payment. Each account stores the original historical purchase cost and its
unreconciled amount. `RECONCILE_HISTORICAL_PURCHASE` consumes verified acquisition
cash allocations against that amount, partially or in full, under the ordinary
approval rules. Reconciliation never creates another loan or payment posting;
ordinary intervening accrual still applies. A payment difference remains pending.

Historical accounts initially report `riskAssessmentStatus: PENDING`, a null
credit stage, and zero **posted** allowance. This is not an assessed zero-loss
forecast. Collections and accrual remain available, and a pending assessment does
not hold back the period close, which sets the general provision (below).
Position events freeze both risk status and unreconciled cost, so past reads do
not change when assessment or payment evidence arrives. Controls expose pending
assessment accounts and the unreconciled purchase total. Existing event/command
JSON and hashes are never rewritten by the additive migration.

## Closing a month, on time or late

`CLOSE_PERIOD` (PREPARE, then FINALIZE) closes one month of the whole book. PREPARE
books every open account's income up to the month's last day and sets its general
provision (below). It is dated the boundary, the first day of the next month, and
posts on the day before. Everything it books is measured on that last day, so a
month takes none of the next month's income. Each position in its event carries
the last day as its `businessDate`. A book whose last close ran before this rule was measured to the
first of the month, so its next close books one day less, once. Funding interest
still runs to the boundary.

An account that already has an event dated on or after the boundary is left as it is.
Its income up to that event was booked on the event, so the close has nothing left
to book for it, and its provision is trued up by the next close that reaches it.
The close used to be refused (`SOURCE_CHANGED`) for the whole book when one account
was past the boundary. Leaving that account instead lets months be closed late,
one after another, on a book where other accounts have moved on: a deal bought
months ago and recorded now gets each month's income and provision in its month.
The controls the PREPARE checks are read as of the boundary, so the events dated
after it take no part and the book must still balance there.

The close's event lists the accounts it booked. How many open accounts it left
alone is logged once per PREPARE that stands: `MNZL receivables period close
prepared` with `operationId`, `period`, `boundary`, `bookedAccounts` and
`skippedAccounts`.

Two rules are unchanged or stricter:

- Nothing is taken before a closed month's end. A command dated before the boundary
  of a PREPARING or CLOSED period is refused with `PERIOD_CLOSED`, so a purchase
  dated in or before a closed month can no longer be booked.
- Months close in order. A PREPARE whose boundary is before that of a period
  already PREPARING or CLOSED is refused with `PERIOD_CLOSED`: its entries would be
  dated in a month that is shut.

## Reversing a receipt that never arrived

A cheque collected on a receivable is a `RECORD_CASH_MOVEMENT` and then a `COLLECT`.
`REVERSE_COLLECTION` undoes the second and gives the receipt back as unapplied cash.
`REVERSE_CASH_MOVEMENT` then undoes the first (`Dr cashUnapplied / Cr bank`). It names
the receipt's `originalOperationId`, every one of its `allocationIds` and the
receivable they belong to, and like the receipt it uses version zero because it
changes no account.

It runs only in `CURRENT` mode, on an incoming movement whose allocations are all
unapplied receipts of that receivable. A receipt that is still applied, even in
part, is refused with `RECOVERY_REQUIRED`: reverse its collection first. The
receipt's cash source keeps the reversing operation in `reversed_by`, and nothing
can apply it again (`BANK_PROOF_MISMATCH`). No money moves at the bank, so the event
has no `bankMovements`; `reversalOfEventId` names the receipt's event. The reversed
receipt keeps its `bankSourceId`, so a later genuine receipt needs its own.

## General provision

The ledger books Finance's general provision from the portfolio workbook: at each
`CLOSE_PERIOD`, every account carries `CreditAndFunding.generalProvision`, one
percent of what its cheques not yet due are worth, rounded half up to the piastre.
A cheque that has fallen due carries none, whether or not it has been paid, as in
the workbook. The close posts
the movement from the previous close (`Dr impairmentExpense / Cr lossAllowance`,
reversed when it falls). An account settled since the last close is released to
zero there. Purchases, collections, settlements, reversals, resets, modifications
and substitutions post no provision of their own; the next close trues it up. A
write-off, buyback or derecognition still uses the provision the account carries.

One exception keeps a position valid between closes: a provision never exceeds
what the account still carries. A collection or settlement that takes the
amortized cost below the provision releases the difference at once
(`CreditAndFunding.provisionAbove`), so an account paid in full carries none.
The settlement calculation previews the same release and needs no forecast.

Forecasts no longer measure the provision. `SET_IMPAIRMENT` and
`SET_DEVELOPER_IMPAIRMENT` return `UNSUPPORTED_VERSION`, developer adjustments
carry no provision, and the close requires neither approved forecasts nor an
assessed risk status. Commands keep their forecast fields under the same schema,
so existing callers are unchanged, but those fields no longer change any amount. Provisions posted under the
forecast model stay as booked; the first close after this release moves each
account to the general rate.

## Client display name

Capabilities advertise `customerDisplayNameVersion: "1"`. `BOOK_PURCHASE` and
`BOOK_HISTORICAL_PURCHASE` accept an optional `customerDisplayName` that labels
the native client created for a new `customerReferenceId`. The reference stays
the client's external ID and the only identity key: a client that already exists
keeps its name, and commands without the property name the client after the
reference as before. When the property is present it must be a non-blank string
of at most 160 characters, the width of the native client name columns, without
control characters; `null` or blank is `INVALID_DATA`, not a fallback. Callers
gate sending the property on the capability so an older service, which rejects
unknown command fields, is not asked for it.

## Acquisition grouping

Capabilities advertise `acquisitionGroupingVersion: "1"`. New `BOOK_PURCHASE`
and `BOOK_HISTORICAL_PURCHASE` commands require `acquisition` containing `id`,
`developerReferenceId`, `sourceReferenceId` and `effectiveDate`. The ID represents
one executed closing, independently of the wider `dealId` and shared purchased
receivable product. Two closings on the same date remain separate. The effective
date must equal the booking/settlement date, and the developer must match the
command scope. Reusing the ID requires the same deal and all metadata.

The first member creates the scoped acquisition record inside the existing
financial transaction and scope lock. Later members reuse it; failed native
booking rolls back both new membership and a newly created acquisition. Account
rows retain original purchase face, gross cost, admin fee and net cash.
Substitutions and workout exchanges inherit the acquisition, retain the original
account ID and link their immediate predecessor. They do not add to original
purchase totals; settled, replaced and written-off members remain discoverable.

The existing scoped READ permission and mapping headers authorize:

- `GET /acquisitions`, optionally filtered by `dealId` or `developerReferenceId`;
- `GET /acquisitions/{id}` for immutable metadata and booked-member totals;
- `GET /acquisitions/{id}/accounts` for native loan/client IDs and lineage.

List endpoints accept `limit` from 1 to 200 (default 100) and opaque `nextCursor`
values returned by prior pages. Pages describe current membership, not a frozen
multi-request snapshot. Detail totals use current persisted account positions;
original cost totals include only original members and never replacement cost.
Summary reads accumulate bounded batches across the requested acquisition page
using exact integer arithmetic; they do not load each group's full member set.
Ordinary account and account-list reads expose `acquisitionId`.

`GET /controls?acquisitionId=...` returns `attribution: ACQUISITION_ACCOUNTS`.
It includes member positions, historical member-attributed journal lines and
member developer-lot snapshots at the requested date/watermark. Unallocated
deal-level bank movements, funding facilities and independent HEL funding
journals are excluded. These are account-attributed controls, not a proof of the
entire deal's bank/funding balances. Optional deal/account filters must agree
with the acquisition. Historical attribution survives substitution because both
predecessor and successor retain their immutable acquisition membership.
Unregistered native journal checks cover events attributed to the selected
cohort by immutable event data, including events whose registry lines are all
missing. A mixed-account event is checked as one accounting transaction; an
unregistered row there fails every participating cohort. Unrelated events do
not invalidate the selected acquisition's controls.

The additive migration leaves pre-existing accounts ungrouped (`acquisitionId:
null`); it does not infer closings from dates or deals. New bookings require the
new command shape. Previously saved booking payloads without `acquisition` fail
schema validation, including replay through `/commands`; their persisted
receipts remain available through `/operations/{id}`. Re-enter obsolete data
through the corrected workflow rather than inventing acquisition metadata.

# Book key

MNZL is the only lender, so requests and responses name no platform, financier or
environment, and the `X-MNZL-Platform`, `X-MNZL-Financier` and `X-MNZL-Environment`
headers are ignored. A `scope` names only `developerOrganizationId`, where a command,
account, position or event names a developer, and is absent otherwise.

A tenant has at most one configuration. Its `scope_key` is the tenant's book key: every
`m_mnzl_r_*` row, record key, event ID and native journal reference (`"R"` and the first
40 characters of the event ID) derives from it. Tenants configured before MNZL became the
only lender keep the key derived from their former platform, financier and environment,
so none of those values change. A new tenant's key is derived from its tenant identifier
at bootstrap.

Migration `0009` removed the platform, financier and environment from stored request
copies (accounts, commands and their operations, grants, HEL funding and configuration
revisions). Hash-sealed bodies keep the scope they were recorded with, so their hashes
still verify: an event recorded before then, and the positions inside it, may still name
them. `payloadHash` covers the request exactly as sent, so an idempotent retry must
resend the same bytes.
