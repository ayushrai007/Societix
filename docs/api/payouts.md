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
| `POST` | `/api/v1/payouts` | `TREASURER` (maker) | `201`, status `REQUESTED` |
| `POST` | `/api/v1/payouts/{id}/approve` | `COMMITTEE_MEMBER` (checker, not the maker) | `200`, status `APPROVED` |
| `POST` | `/api/v1/payouts/{id}/execute` | `TREASURER` | `202`, status `SUBMITTED` |

Request body for `POST /api/v1/payouts`:

```json
{
  "vendorReference": "vendor-42",
  "payoutDate": "2026-11-23",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000
}
```

Amounts are paise. The net amount paid to the vendor is base + GST − TDS and must be positive.
Replaying a request with the same key and body returns the original payout; the same key with a
different body returns `409`.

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
  "vendorReference": "vendor-42",
  "payoutDate": "2026-11-23",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000,
  "netAmountMinor": 116000,
  "status": "REQUESTED | APPROVED | SUBMITTED | EXECUTED",
  "makerId": "uuid",
  "checkerId": "uuid or null",
  "ledgerTransactionId": "uuid or null",
  "requestedAt": "instant",
  "approvedAt": "instant or null",
  "submittedAt": "instant or null",
  "providerReference": "string or null",
  "executedAt": "instant or null"
}
```
