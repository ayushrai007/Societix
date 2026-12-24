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

## Provider confirmation

No HTTP endpoint marks a payout `EXECUTED`. A PA adapter calls
`PayoutService.confirmProviderExecution(tenantId, ProviderPayoutConfirmation)` after it verifies
the PA webhook signature. This is not a user request and has no request society, so the call binds
the given society explicitly for its transaction. The confirmation carries the payout ID, the provider reference (for
example the UTR), the provider event ID, and the amount paid. It is accepted only for a
`SUBMITTED` payout whose net amount equals the paid amount. In one transaction it posts the
balanced payout journal, sets `EXECUTED` with the provider reference, appends the `EXECUTED` audit
row, and writes `treasury.payout.executed`. Redelivery with the same provider reference and amount
is a no-op; a mismatched amount is rejected even after execution.
If the accounting period closes or a required ledger account is deactivated after submission, the
confirmation fails with a specific conflict and is logged without provider or payment details. The
payout stays `SUBMITTED`; no journal, executed action, or executed event is written. An operator
must reconcile it until the accounting-period lifecycle defines how to book that confirmed transfer.

**No PA payout client or webhook is wired yet.** Until one lands, payouts stop at `SUBMITTED`.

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
  "status": "REQUESTED | APPROVED | SUBMITTED | EXECUTED",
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
| FIN-11 | There is no `GET` to list payouts or read one, so a checker cannot see the approval queue through the API. | Planned (SOC-111): `GET /api/v1/payouts?status&cursor` and `GET /api/v1/payouts/{id}` with action history. |
| FIN-11 | The only statuses are `REQUESTED`, `APPROVED`, `SUBMITTED` and `EXECUTED`. A checker cannot decline, a maker cannot withdraw, and a provider failure or return has no state. | Planned (SOC-111): `REJECTED` (checker declines with a reason), `CANCELLED` (maker withdraws before approval), `FAILED` and `RETURNED` (money did not move, or came back), with reversal journals where a journal was posted. Added in a new migration, never by editing V12. |
| FIN-11 | `treasury.payout.*` events have no consumer yet. | SOC-24 registers `requested`, `approved` and `executed` as `AUDIT_ONLY`, so they are acknowledged and no longer parked. `treasury.payout.submitted` is `AWAITING_CONSUMER`: it is the hand-off to the PA, so it keeps retrying until parked, and SOC-111 replays parked or `SUBMITTED` payouts. SOC-111 adds the `payout_provider_event` provider inbox and the payout adapter. See [`events.md`](events.md#event-types-and-consumers). |
| PLT-09 | `POST /api/v1/payouts` returns a `Location` header for `/api/v1/payouts/{id}`, but no `GET` exists at that path. | Planned (SOC-111 adds the `GET`; SOC-54 adds a test that follows every `201` `Location`). |
