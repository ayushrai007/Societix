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

Only `TREASURER`, `SECRETARY`, `AUDITOR` and `ACCOUNTANT` may read the trial balance, Income & Expenditure (the `pnl` path), and balance sheet.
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
`SOC-400-VALIDATION-FINANCIAL-STATEMENT` (`SOC-400-FINANCIAL-STATEMENT` before SOC-50).

## Income & Expenditure and comparatives (SOC-110)

- `GET /api/v1/ledger/reports/pnl` is the **Income & Expenditure** account: its `statement` is
  `INCOME_AND_EXPENDITURE` (it was `PROFIT_AND_LOSS`), because housing societies are non-profit. The
  path stays the same.
- `pnl` and `balance-sheet` add `previousYear`: the same statement for the same dates one year
  earlier, with every field of the current one. Its own `previousYear` is `null`.
  Both years are read in one repeatable-read transaction, so a journal posted while the statement
  is built is in both years' figures or in neither.

## Fiscal-year trial balance (SOC-110)

`GET /api/v1/ledger/trial-balance?financialYear=2026-27` covers 1 April 2026 to 31 March 2027. Give
either `financialYear` or `from` and `to`, not both (`400`).

```json
{
  "financialYear": "2026-27",
  "from": "2026-04-01",
  "to": "2027-03-31",
  "accounts": [
    { "code": "1000", "name": "Bank - Operating", "type": "ASSET",
      "openingBalanceMinor": 99000, "debitMinor": 0, "creditMinor": 4000, "closingBalanceMinor": 95000 }
  ],
  "totalDebitMinor": 4000,
  "totalCreditMinor": 4000,
  "totalOpeningDebitMinor": 100000,
  "totalOpeningCreditMinor": 100000,
  "totalClosingDebitMinor": 100000,
  "totalClosingCreditMinor": 100000,
  "balanced": true,
  "asOf": "2026-12-23T20:30:00Z"
}
```

Opening and closing balances are on each account's normal side, built from every journal before
and through the year. `balanced` is true when the year's debits equal its credits and the opening
and closing columns also balance. `asOf` is when the report was read.

The other SOC-110 reports are in [ledger reports](ledger-reports.md).

## Still planned

- **Member statement, receivables ageing, receipt register and bill register** need billing
  (SOC-101, SOC-103), which is not built.
- **Large ranges (RPT-01).** Long date ranges and exports move to asynchronous report runs with
  expiring downloads (Planned, SOC-25). The synchronous endpoints stay for short ranges.
