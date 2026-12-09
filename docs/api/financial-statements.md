# Financial statements API

SOC-105 derives financial statements from the append-only double-entry ledger. Every endpoint is
read-only and returns amounts as integer minor units (paise).

## Authentication, roles, and tenant scope

Every endpoint requires a verified Firebase bearer token. The tenant is taken only from the token's
`tenantId` claim, which `MembershipAuthorizationFilter` has already matched to the caller's current
approved membership; no tenant header, query parameter, or body field is read. A token whose
`tenantId` is not the caller's approved society is rejected with `403`. The request's transaction
runs with that society as transaction-local `app.tenant_id` from its first statement (see
[request society context](request-tenancy.md)), and PostgreSQL forced RLS and tenant-qualified joins
provide database-level isolation.

Only `TREASURER`, `SECRETARY`, and `AUDITOR` may read the trial balance, P&L, and balance sheet.
`OWNER`, `TENANT`, `GUARD`, `COMMITTEE_MEMBER`, and a platform administrator without one of those
society roles receive `403`. This role set is a reviewable product decision.

All dates are inclusive ISO-8601 dates. `from` must be on or before `to`.

## Endpoints

| Method | Path | Meaning |
|---|---|---|
| `GET` | `/api/v1/ledger/trial-balance?from=YYYY-MM-DD&to=YYYY-MM-DD` | Per-account debits, credits, and normal-side balances for the range. |
| `GET` | `/api/v1/ledger/reports/pnl?from=YYYY-MM-DD&to=YYYY-MM-DD` | Income, expenses, and surplus or deficit for the range. |
| `GET` | `/api/v1/ledger/reports/balance-sheet?from=YYYY-MM-DD&to=YYYY-MM-DD` | Opening balances before `from`, movement in the range, and cumulative closing balances through `to`. |

The trial balance reports equal `totalDebitMinor` and `totalCreditMinor`. The P&L reports
`surplusMinor = totalIncomeMinor - totalExpensesMinor`. The balance sheet rolls cumulative income
less expenses into the synthetic `RETAINED-SURPLUS` equity line and reports equal
`totalAssetsMinor` and `totalLiabilitiesAndEquityMinor`.

Example:

```bash
curl -s \
  -H "Authorization: Bearer $FIREBASE_ID_TOKEN" \
  'http://localhost:8080/api/v1/ledger/reports/pnl?from=2026-04-01&to=2026-04-30'
```

Reversed ranges return RFC 9457 `application/problem+json` with code
`SOC-400-FINANCIAL-STATEMENT`.
