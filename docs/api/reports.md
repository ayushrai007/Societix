# Report catalogue

This page lists every report Societix produces or plans to produce, who may run it, and what
personal data it holds (RPT-02). Read it before you add a report or an export. It lets a reviewer
check permissions and privacy before anything is built. It is also the allow-list for the planned
natural-language query layer (SOC-182): the assistant may answer only from reports listed here. The query
templates that the layer runs are listed in [copilot queries](copilot-queries.md).

**Personal-data class:**

- `none`: society-level totals only. No person can be identified.
- `contact`: names, phone numbers, email or unit occupancy.
- `financial`: amounts owed or paid by an identifiable member or vendor (for example a unit's dues,
  or a vendor's PAN).

**Resident own slice** says whether a resident may see the part of the report that is about their
own unit.

## Built

All three are SOC-105 statements, documented in [financial statements](financial-statements.md).
They are synchronous and read-only, and return amounts in paise.

| Report | Owner module | Endpoint | Roles | Parameters | Personal-data class | Resident own slice? |
|---|---|---|---|---|---|---|
| Trial balance | treasury | `GET /api/v1/ledger/trial-balance` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` (inclusive dates) | none | No |
| Income & Expenditure (path says P&L; `statement` is `INCOME_AND_EXPENDITURE` since SOC-110) | treasury | `GET /api/v1/ledger/reports/pnl` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` | none | No |
| Balance sheet | treasury | `GET /api/v1/ledger/reports/balance-sheet` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` | none | No |

SOC-110 adds these, documented in [ledger reports](ledger-reports.md) and
[financial statements](financial-statements.md):

| Report | Owner module | Endpoint | Roles | Parameters | Personal-data class | Resident own slice? |
|---|---|---|---|---|---|---|
| Fiscal-year trial balance with opening and closing | treasury | `GET /api/v1/ledger/trial-balance?financialYear=2026-27` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `financialYear` | none | No |
| Previous-year comparatives on Income & Expenditure and balance sheet | treasury | `previousYear` on `pnl` and `balance-sheet` | as the statement | as the statement | none | No |
| General ledger for one account, with running balance | treasury | `GET /api/v1/ledger/reports/general-ledger` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `accountCode`, `from`, `to`, `cursor`, `size` | financial | No |
| Cash book and bank book | treasury | `GET /api/v1/ledger/reports/cash-book`, `GET /api/v1/ledger/reports/bank-book` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` (at most 366 days) | financial | No |
| Day book | treasury | `GET /api/v1/ledger/reports/day-book` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` | `date` | financial | No |
| TDS payable by section and PAN | treasury | `GET /api/v1/ledger/reports/tds-payable` | `TREASURER`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` (at most 366 days) | financial | No |
| GST output and input summary | treasury | `GET /api/v1/ledger/reports/gst-summary` | `TREASURER`, `AUDITOR`, `ACCOUNTANT` | `from`, `to` (at most 366 days) | none | No |

SOC-113 adds the vendor ageing report, documented in [vendor bills](vendor-bills.md#outstanding-and-ageing):

| Report | Owner module | Endpoint | Roles | Parameters | Personal-data class | Resident own slice? |
|---|---|---|---|---|---|---|
| Vendor ageing | treasury | `GET /api/v1/ledger/reports/vendor-ageing` | `TREASURER`, `SECRETARY`, `COMMITTEE_MEMBER`, `AUDITOR` | `asOf` | financial | No |

These statements show account totals for the society. When member receivables are kept per unit
(Planned, SOC-101), the statements still show only the account total, never a per-unit line.

## Report runs: reports as files (SOC-25)

Every report in the two tables above can also be prepared in the background as a CSV or XLSX file,
through [report runs](report-runs.md). The roles are the roles of the report, checked when the run
is requested and again at each download.

| Report type | Report | Parameters |
|---|---|---|
| `TRIAL_BALANCE` | Trial balance | `from`, `to`; or `financialYear` for the fiscal-year one |
| `INCOME_AND_EXPENDITURE` | Income & Expenditure | `from`, `to` |
| `BALANCE_SHEET` | Balance sheet | `from`, `to` |
| `GENERAL_LEDGER` | General ledger for one account, the whole range in one file | `accountCode`, `from`, `to` |
| `CASH_BOOK`, `BANK_BOOK` | Cash book, bank book | `from`, `to` (at most 366 days) |
| `DAY_BOOK` | Day book | `date` |
| `TDS_PAYABLE` | TDS payable by section and PAN | `from`, `to` (at most 366 days) |
| `GST_SUMMARY` | GST output and input summary | `from`, `to` (at most 366 days) |

A module adds a report to this list by publishing a `ReportDefinition` bean and a row here.

## Planned

Endpoints and columns are fixed by the implementing ticket, which must add its row details here in
the same PR.

| Report | Owner module | Endpoint | Roles (proposed) | Parameters | Personal-data class | Resident own slice? |
|---|---|---|---|---|---|---|
| Member statement of account | treasury | Committee: Planned (SOC-110). Resident: `GET /api/v1/me/units/{unitId}/statement` (Planned, SOC-103; see [billing](billing.md)) | `TREASURER`, `SECRETARY`, `AUDITOR`; resident for own unit | `unitId`, `from`, `to` | financial | Yes |
| Receivables ageing (0–30, 31–90, 91–180, over 180 days) | treasury | Planned (SOC-110) | `TREASURER`, `SECRETARY`, `AUDITOR` | `asOf` | financial | No |
| Receipt register and bill register | treasury | Planned (SOC-110) | `TREASURER`, `SECRETARY`, `AUDITOR` | `from`, `to`, `cursor` | financial | No |
| Bank reconciliation (matched, unmatched and suspense) | treasury | Planned (SOC-108), from `/api/v1/bank-statements` | `TREASURER`, `AUDITOR` | `bankAccountId`, `asOf` | financial | No |
| Arrears and interest per unit | treasury | `GET /api/v1/billing/arrears?asOf&minAmountMinor&cursor` (Planned, SOC-104) | `TREASURER`, `SECRETARY`, `AUDITOR` | `asOf`, `minAmountMinor`, `cursor` | financial | No (residents see their own dues, SOC-101) |
| Committee dashboard summary | platform | `GET /api/v1/dashboard/summary` (Planned, SOC-55, RPT-03) | Committee roles; counts filtered by role | none; every figure carries `asOf` | none (counts and totals only) | No |
| Scheduled report delivery | platform | Parked (RPT-04, no ticket) | Committee roles only as recipients | Schedule rule and timezone | As the report | No |

## Export rules

These apply to every export and every downloadable report file.

1. **Formula injection.** In CSV and spreadsheet output, a text cell that starts with `=`, `+`, `-`
   or `@` (or a tab or carriage return) is prefixed with an apostrophe (`'`), so a spreadsheet
   program shows it as text instead of running it as a formula. A number the report itself
   produced, such as a negative amount, is not text and is written as a number.
2. **Header row.** Every export starts with a row naming the society, the as-of time (or date
   range), and who requested it.
3. **Downloads are logged.** A report-run request writes an `EXPORT` access-log row and each
   download grant a `DOWNLOAD` row: who, which report or file, when, and the purpose (SOC-25,
   SOC-144).
4. **Downloads through the report only.** A file is fetched through its report run, which checks
   the caller's role again and returns a short-lived grant (SOC-25, SOC-52). There are no permanent
   links.
5. **No third parties (DNC-07).** Dashboards are drawn from Societix's own API, never embedded from
   a third-party BI tool. Reports are never emailed as attachments, and never sent to arbitrary
   email addresses. A delivered report is a link to a role-checked download, and only members
   holding a committee role can be recipients.
6. **Least data.** A report includes phone numbers or other contact data only when its purpose
   needs them. Its personal-data class above must say so.
