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

Only `TREASURER`, `SECRETARY`, `AUDITOR` and `ACCOUNTANT` may read the trial balance, P&L, and balance sheet.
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

## Planned follow-ups

The endpoints above are built. The items below are **Planned (SOC-110)** unless another ticket is
named. The reasons are in `docs/reviews/nobrokerhood-comparison-changes.md`.

- **Income & Expenditure (FIN-09).** User-facing text will call the P&L report "Income &
  Expenditure", because housing societies are non-profit and report I&E, not profit and loss
  (inferred). The path `/api/v1/ledger/reports/pnl` stays the same.
- **Report pack (FIN-09),** in this order:
  1. member statement of account per unit (also resident-facing, see [billing](billing.md));
  2. general ledger for one account, with a running balance;
  3. cash book and bank book;
  4. receivables ageing (0-30, 31-90, 91-180, over 180 days);
  5. receipt register and bill register;
  6. TDS payable by section and PAN (needs the vendor master, SOC-112);
  7. GST output and input summary;
  8. day book.
- **Fiscal-year statements (RPT-05).** `GET /api/v1/ledger/trial-balance?financialYear=2026-27`
  resolves the year from the accounting periods (SOC-100 part 2). It adds
  `openingBalanceMinor` and `closingBalanceMinor` per account and an envelope with `balanced` and
  `asOf`. The balance sheet and Income & Expenditure gain comparative columns for the previous
  financial year.
- **Large ranges (RPT-01).** Long date ranges and exports move to asynchronous report runs with
  expiring downloads (Planned, SOC-25). The synchronous endpoints stay for short ranges.
