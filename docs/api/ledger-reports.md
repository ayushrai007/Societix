# Ledger reports

SOC-110. Read-only reports from the society's ledger and executed payouts. Every report runs in the
request's verified society under forced row-level security, returns amounts in paise, and writes
nothing. Each report reads from one repeatable-read snapshot, so a journal posted while it runs
appears in all of its figures or in none. Balances are on the account's normal side (debit for assets and expenses, credit for the
rest). Errors use `400 SOC-400-VALIDATION-FINANCIAL-STATEMENT`. Roles are recorded in the
[report catalogue](reports.md).

| Report | Endpoint | Roles |
|---|---|---|
| General ledger for one account | `GET /api/v1/ledger/reports/general-ledger?accountCode&from&to&cursor&size` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` |
| Cash book | `GET /api/v1/ledger/reports/cash-book?from&to` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` |
| Bank book | `GET /api/v1/ledger/reports/bank-book?from&to` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` |
| Day book | `GET /api/v1/ledger/reports/day-book?date` | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` |
| TDS payable by section and PAN | `GET /api/v1/ledger/reports/tds-payable?from&to` | `TREASURER`, `AUDITOR`, `ACCOUNTANT` |
| GST output and input summary | `GET /api/v1/ledger/reports/gst-summary?from&to` | `TREASURER`, `AUDITOR`, `ACCOUNTANT` |

The fiscal-year trial balance and the previous-year comparatives are in
[financial statements](financial-statements.md).

## General ledger

`openingBalanceMinor` is the balance from every journal before `from`; `closingBalanceMinor` the
balance through `to`. `lines` are in date and entry order, each with `runningBalanceMinor` after it.
`size` is 1 to 500 (default 100). When more lines follow, `nextCursor` is set: pass it as `cursor`
for the next page, whose running balances carry on from the last line. An unknown `accountCode` or a
bad cursor returns `400`.

## Cash book and bank book

Each lists every account marked as that book (`ledger_account.book`, V44), with the same fields as
the general ledger and every line in the range. The operating bank account (`1000`) is a bank
account; the chart has no cash account yet. A request covers at most 366 days; longer ranges wait
for asynchronous report runs (SOC-25).

## Day book

Every journal dated `date`, in posting order, each with its lines (account code and name, debit,
credit, memo), and the day's total debits and credits.

## TDS payable

TDS withheld on `EXECUTED` payouts with a payout date in the range, grouped by the vendor's default
TDS section (`UNSPECIFIED` when it has none) and vendor. Each line carries the vendor's PAN,
decrypted for this report (`null` when none is on file), the payout count, the base amount and the
TDS withheld. It is `financial` data, so only treasurers, auditors and accountants read it. At most 366 days.

## GST summary

By month of the payout date: `inputTaxMinor` is the GST input tax on `EXECUTED` payouts. Output tax
comes from billing (SOC-101), which is not built, so `outputTaxMinor` is `0` and `netPayableMinor`
is output less input. At most 366 days.
