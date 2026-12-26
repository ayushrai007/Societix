# Vendor payout API

SOC-106 vendor payouts use a maker-checker workflow. Money moves from the licensed payment
aggregator (PA) to the vendor and never through Societix (ADR-0003). A payout is `EXECUTED` only
after the PA confirms the transfer.

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles`, and
`authorizationVersion` claims and an approved membership in that society. Every call needs an
`Idempotency-Key` header of 1 to 200 characters. Errors use `application/problem+json`.

The society is always the token's verified society ([request society context](request-tenancy.md),
SOC-13); the request body and path cannot choose another one. A payout ID from another society
returns `404`, as for a payout that does not exist.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/payouts` | `TREASURER` or `ACCOUNTANT` (maker) | `201`, status `REQUESTED` |
| `POST` | `/api/v1/payouts/{id}/approve` with `If-Match: "<version>"` | `COMMITTEE_MEMBER` (checker, not the maker) | `200`, status `APPROVED` |
| `POST` | `/api/v1/payouts/{id}/execute` with `If-Match: "<version>"` | `TREASURER` | `202`, status `SUBMITTED` |
| `POST` | `/api/v1/payouts/{id}/reject` with `If-Match` and `{"reason": "..."}` | `COMMITTEE_MEMBER` or `SECRETARY`, not the maker | `200`, status `REJECTED` (SOC-111) |
| `POST` | `/api/v1/payouts/{id}/cancel` with `If-Match` and optional `{"reason": "..."}` | `TREASURER` or `ACCOUNTANT`, the maker only | `200`, status `CANCELLED` (SOC-111) |
| `GET` | `/api/v1/payouts?status=&cursor=&size=` | `TREASURER`, `SECRETARY`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, newest first, `nextCursor` (SOC-111) |
| `GET` | `/api/v1/payouts/{id}` | as the list | `200`, the payout with `closure`, `history`, `reconciliationCases` (SOC-111) and the `bills` it pays (SOC-113) |
| `POST` | `/webhooks/payouts/{provider}` | none: the provider signs the body | `200` with `outcome` (SOC-111, see below) |

Request body for `POST /api/v1/payouts`:

```json
{
  "vendorId": "uuid of an ACTIVE vendor in the vendor master",
  "payoutDate": "2026-11-23",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000
}
```

Amounts are paise. The net amount paid to the vendor is base + GST − TDS and must be positive.
Replaying a request with the same key and body returns the original payout; the same key with a
different body returns `409`.

### Paying vendor bills (SOC-113)

A payout can pay approved [vendor bills](vendor-bills.md) instead of standing alone. List the bills
and how much of each this payout pays:

```json
{
  "vendorId": "uuid",
  "payoutDate": "2026-11-23",
  "baseAmountMinor": 80000,
  "gstInputTaxMinor": 0,
  "tdsWithheldMinor": 0,
  "bills": [
    {"billId": "uuid of an APPROVED or PART_PAID bill of this vendor", "amountMinor": 50000},
    {"billId": "uuid", "amountMinor": 30000}
  ]
}
```

- `baseAmountMinor` must equal the total of `bills`, and GST and TDS must be `0`, because each bill's
  approval already booked them. Otherwise `400 SOC-400-VALIDATION-PAYOUT`.
- Each bill must be an approved bill of the same vendor, and no bill can take more than it still
  owes, counting payouts that are requested, approved, submitted or executed. Otherwise
  `409 SOC-409-INVALID-TRANSITION-PAYOUT`. A rejected, cancelled, failed or returned payout frees its
  share.
- When the payout executes, its journal debits each bill's vendor payable account and credits the
  bank (`1000`), instead of booking expense again. The bill becomes `PART_PAID` or `PAID`. A failure
  or return after execution reverses the journal and puts the bill back.
- `GET /api/v1/payouts/{id}` returns `bills`: `[{"billId", "amountMinor"}]`, empty for a standalone
  payout. A replay with the same key must name the same bills.

### Replays, versions and error codes (SOC-50)

- A replay with the same `Idempotency-Key`, caller and request returns the **original** status and
  body with `Idempotent-Replayed: true`: a replayed approval still shows `APPROVED` after the payout
  was submitted. The same key with another request or caller returns
  `409 SOC-409-IDEMPOTENCY-CONFLICT`. A command that failed stores nothing
  ([API conventions](conventions.md) section 7).
- `approve` and `execute` need the payout's current `version` in `If-Match`. A missing header returns
  `400 SOC-400-VALIDATION`; an older version returns `409 SOC-409-STALE-VERSION`. Each state change
  adds 1 to `version`, including an approval revoked by a bank account change.
- Codes: `400 SOC-400-VALIDATION-PAYOUT`, `403 SOC-403-FORBIDDEN`, `404 SOC-404-NOT-FOUND-PAYOUT`,
  `409 SOC-409-MAKER-CHECKER` (the checker is the maker), `409 SOC-409-INVALID-TRANSITION-PAYOUT`
  (the state does not allow the command), `409 SOC-409-IDEMPOTENCY-CONFLICT` and
  `409 SOC-409-STALE-VERSION`.

## Approval rounds (SOC-114)

Payouts run through the [approval engine](approvals.md) as subject type `PAYOUT`. A request opens an
approval round, so the payout shows in the approvals inbox, and approve, reject and cancel record
on that round. Under the default policy (one approval by someone other than the maker) the endpoints
above behave exactly as before. A society that sets a payout policy with more levels or approvals
keeps an approved-once payout `REQUESTED`, with `200` and the payout unchanged, until the round's
last level is approved. A retry of that partial approval with the same `Idempotency-Key` returns the
same `200` and records nothing new. A committee member can also decide from the inbox with
`POST /api/v1/approvals/{roundId}/decisions`.

A round is pinned to the vendor's approved bank account. When a bank-account change is approved,
every `REQUESTED` payout of the vendor starts approval again on a new round for the new account: the
approvals given while the earlier account was current no longer count, and the keys they were made
under return `409 SOC-409-IDEMPOTENCY-CONFLICT`.

## Vendor and bank account (SOC-112)

A payout names a vendor from the [vendor master](vendors.md) by `vendorId`. An unknown vendor
returns `400`; an `INACTIVE` vendor returns `409`. The payout stores the vendor's display name at
request time in `vendorReference`, which is kept for display only and does not change if the vendor
is renamed. Payouts created before V23 were linked to a vendor that V23 created from their
free-text reference. A payout that a pre-V23 instance writes during rollout is linked through that
same mapping only; an unmapped reference gets a new vendor with no bank account, so it cannot be
approved until that vendor is reconciled. Approval and execution run only on upgraded instances; the
database refuses them from a pre-V23 instance (see
[SOC-112](../tasks/SOC-112.md#rollout-and-rollback)).

Approval snapshots the vendor's **current approved bank account** in `vendorBankRevisionId`. A
vendor with no approved account cannot have payouts approved (`409`). When a committee member
approves a new bank account for the vendor, every `APPROVED` payout of that vendor goes back to
`REQUESTED`: its checker and snapshot are cleared, an `APPROVAL_REVOKED` row is added to the payout
history and a `PAYOUT_APPROVAL_REVOKED` entry to the audit chain. A checker then approves it again
against the new account, with a **new** `Idempotency-Key`. Every key accepted for the revoked
approval returns `409` from then on: the key that approved it, and any other key the same checker
used to repeat it (each recorded as an `APPROVAL_REPEATED` row). This holds for an exact retry
too, with the same `If-Match` as the original call: the stored response is not replayed once its
approval is revoked. Repeating an approval that still stands with its own key returns it unchanged
(`200`, `Idempotent-Replayed: true`). `execute` also refuses a payout whose snapshot is no longer the current account,
and the database enforces the same rule. A payout already `SUBMITTED` to the PA is not recalled.

`execute` hands an approved payout to the PA. It returns `202 Accepted` because no money has been
confirmed as moved: the payout is `SUBMITTED`, `ledgerTransactionId`, `providerReference`, and
`executedAt` are `null`, and no ledger journal is posted. Execute returns `409` for a payout that
is not approved, or when no open accounting period covers the payout date. Retrying execute on a
`SUBMITTED` or `EXECUTED` payout returns it unchanged.

## Rejecting and cancelling (SOC-111)

A committee member or the Secretary who is not the maker rejects a `REQUESTED` payout with a reason
(`409` for the maker, `400` without a reason). The maker, a `TREASURER` or an `ACCOUNTANT`, cancels
their own `REQUESTED` payout; another user gets `409`, and so does a payout that is already
approved. An accountant cancels only a payout they requested and never approves or rejects one
(SOC-51). Both name the version they act on in
`If-Match`, take an `Idempotency-Key`, and close the payout for good: the database refuses any later
change. `GET /api/v1/payouts/{id}` shows `closure` with `closedBy`, `closedAt` and `reason`, and the
history row `REJECTED` or `CANCELLED`. The audit chain records `PAYOUT_REJECTED` or
`PAYOUT_CANCELLED`, and `treasury.payout.rejected` or `treasury.payout.cancelled` is written.

## Hand-off to the payment aggregator (SOC-111)

`treasury.payout.submitted` is consumed by the payout hand-off (handler key
`treasury-payout-provider-v1`). It hands the payout to the enabled provider once, using the payout ID
as the merchant reference, and records `payout_provider_submission` and a `HANDED_TO_PROVIDER`
history row. With no provider enabled the event retries and is parked. The daily
`treasury.payout-hand-off-replay` job hands off every `SUBMITTED` payout that has no hand-off yet, so a
parked event or an outage loses no payout.

Only the **test provider** exists until a real aggregator is chosen. It moves no money and is enabled
only when `SOCIETIX_PAYOUT_TEST_PROVIDER_SECRET` (`societix.payouts.test-provider.webhook-secret`,
at least 16 characters) is set.

## Provider callbacks (SOC-111)

`POST /webhooks/payouts/{provider}` takes the provider's result. It needs no user token: the
provider signs the raw body, and `X-Societix-Payout-Signature` is `sha256=` and the lower-case hex
HMAC-SHA256 of the body under the provider's secret.

```json
{
  "eventId": "evt_123",
  "type": "PAYOUT_SUCCESS | PAYOUT_FAILED | PAYOUT_RETURNED",
  "merchantRef": "the payout id",
  "providerReference": "UTR, required for a success",
  "amountMinor": 116000,
  "reason": "for a failure or a return"
}
```

The society comes from the payout that `merchantRef` names, never from the request. Each callback is
stored once in `payout_provider_event`, keyed by (provider, merchant reference, event id), with the
SHA-256 of its body. A redelivery returns the first outcome with `"replay": true` and changes nothing;
the same key with another body returns `409`. The answer's `outcome` is:

- `APPLIED`: the result was booked.
- `RECONCILIATION`: no open accounting period accepts the journal (for example the payout's period
  closed after submission). The payout stays `SUBMITTED`, a `payout_reconciliation_case` is opened
  with the provider reference and amount, and the history gets `RECONCILIATION_OPENED`. Nothing fails.
- `REFUSED`: the result does not fit the payout, such as a wrong amount or a return before execution.
  It is stored, so a redelivery is still a no-op.

A bad signature returns `401`; an unknown or disabled provider, or an unknown payout, `404`. An
`amountMinor` that is not a whole number, or does not fit a signed 64-bit integer, returns `400`
and is not stored.

`PAYOUT_FAILED` on a `SUBMITTED` payout makes it `FAILED` with no journal. `PAYOUT_FAILED` or
`PAYOUT_RETURNED` on an `EXECUTED` payout posts a reversal journal (`source_type`
`VENDOR_PAYOUT_REVERSAL`, the original's lines with debits and credits swapped, `reverses_txn` set),
dated today in an open period, and makes it `FAILED` or `RETURNED` with `reversalTransactionId` in
`closure`. A provider ending writes `treasury.payout.failed` or `treasury.payout.returned`.

## Provider confirmation

A success callback reaches `PayoutService.confirmProviderExecution(tenantId,
ProviderPayoutConfirmation)` once the signature is verified. This is not a user request and has no request society, so the call binds
the given society explicitly for its transaction. The confirmation carries the payout ID, the provider reference (for
example the UTR), the provider event ID, and the amount paid. It is accepted only for a
`SUBMITTED` payout whose net amount equals the paid amount. In one transaction it posts the
balanced payout journal, sets `EXECUTED` with the provider reference, appends the `EXECUTED` audit
row, and writes `treasury.payout.executed`. Redelivery with the same provider reference and amount
is a no-op; a mismatched amount is rejected even after execution.
If the accounting period closes after submission, the callback opens a reconciliation case, as
described above. If a required ledger account is deactivated, the result is `REFUSED`. Either way the
payout stays `SUBMITTED`; no journal, executed action, or executed event is written.

Response body (all endpoints):

```json
{
  "id": "uuid",
  "vendorId": "uuid",
  "vendorReference": "vendor display name at request time",
  "payoutDate": "2026-11-23",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000,
  "netAmountMinor": 116000,
  "status": "REQUESTED | APPROVED | SUBMITTED | EXECUTED | REJECTED | CANCELLED | FAILED | RETURNED",
  "makerId": "uuid",
  "checkerId": "uuid or null",
  "vendorBankRevisionId": "uuid of the approved bank account, or null until approved",
  "ledgerTransactionId": "uuid or null",
  "requestedAt": "instant",
  "approvedAt": "instant or null",
  "submittedAt": "instant or null",
  "providerReference": "string or null",
  "executedAt": "instant or null",
  "version": 0
}
```

## Known gaps (planned)

The behaviour above is what is built. The NoBrokerHood comparison found these gaps. They are
**planned, not built**. The reasons are in `docs/reviews/nobrokerhood-comparison-changes.md`.

| Item | Gap today | Plan |
|---|---|---|
| FIN-11 | A real payment aggregator is not chosen; only the test provider exists. | A provider adapter implements `PayoutProviderGateway` with its own callback secret. |
| FIN-11 | A reconciliation case can be opened but not yet resolved through the API. | A follow-up adds booking a case in an open period. |
