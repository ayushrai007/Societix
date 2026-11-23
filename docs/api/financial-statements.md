# Financial statements API

SOC-105 derives financial statements from the append-only double-entry ledger. Every endpoint is
read-only and returns amounts as integer minor units (paise).

## Tenant and date scope

The trusted gateway supplies `X-Tenant-Id` from the authenticated user's tenant claim. The backend
sets that UUID as transaction-local `app.tenant_id` before querying. PostgreSQL forced RLS and
tenant-qualified joins provide database-level isolation. A missing or malformed tenant header is
rejected and cannot produce a report.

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
  -H 'X-Tenant-Id: 00000000-0000-0000-0000-000000000001' \
  'http://localhost:8080/api/v1/ledger/reports/pnl?from=2026-04-01&to=2026-04-30'
```

Invalid tenant UUIDs and reversed ranges return RFC 9457 `application/problem+json` with code
`SOC-400-FINANCIAL-STATEMENT`.

The header is a gateway boundary, not an end-user credential. Until SOC-11/SOC-13 provide the
signed JWT and request tenant binding, the endpoint must only be exposed behind a gateway that
removes caller-supplied tenant headers and injects the verified tenant claim.
