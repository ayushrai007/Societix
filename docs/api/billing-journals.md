# Billing journals: worked examples

**Status: Planned.** These are the posting rules for billing and money-in (SOC-101, SOC-103,
SOC-104, SOC-107, SOC-108) and for payout returns (SOC-111). Only the payout-executed journal is
built today (SOC-106). The API contract is in [billing](billing.md).

This page answers one question: for each business event, which accounts move, and by how much? It
exists so that every developer uses the same posting rule (FIN-15). The examples are the intended
fixtures for `LedgerIT`: each table should become one test that posts the journal and checks the
lines and the balance.

## Rules that apply to every journal

- **Amounts are integer paise.** Every figure on this page is in paise (minor units), never rupees.
  `100000` means Rs 1,000.00. The rupee figure is given in the text only to help reading.
- **Every journal balances.** Total debits equal total credits. V11 checks this at commit.
- **Income is recognised when the bill is raised, not when money arrives.** A receipt credits the
  member receivable, never income. This settles the contradiction in the archive, where
  module-1 §4.1 posts a payment as "Cr Maintenance Income" and dd-01 §3.2 posts it as "Cr Accounts
  Receivable" (PLT-24). The receivable is correct, and these rules supersede both archive examples.
- **Nothing is edited or deleted.** A correction is a new journal. A reversal mirrors the original
  line for line and links to it through `reverses_txn` (DNC-03). Journals will be sealed once
  committed (FIN-01; SOC-100 part 2, PR #43).
- **Every journal posts into an `OPEN` accounting period** (SOC-100 part 2). Dates are society-local
  business dates (SOC-23).
- **Member receivable lines carry the unit.** Lines on `1200` belong to a member sub-ledger per unit
  (RES-04), so a unit's statement of account can be built from them. V11 `ledger_entry` has no unit
  column yet; SOC-101 adds one in a new migration (V23 or later).

## Accounts used

Codes follow the dd-01 convention (`1xxx` asset, `2xxx` liability, `3xxx` equity, `4xxx` income,
`5xxx` expense). Codes marked "proposed" are not seeded yet. The implementing ticket seeds them and
may change the code, but not the posting shape.

| Code | Account | Type | Seeded today? |
|---|---|---|---|
| `1000` | Bank - Operating | ASSET | Yes (V12) |
| `1100` | Cash in hand (`CASH` receipts) | ASSET | Proposed (SOC-107) |
| `1200` | Member receivable (per-unit sub-ledger) | ASSET | Proposed (SOC-101) |
| `1300` | GST Input Tax Credit | ASSET | Yes (V12) |
| `2100` | TDS Payable | LIABILITY | Yes (V12) |
| `2210` | CGST output payable | LIABILITY | Proposed (SOC-101, FIN-17) |
| `2220` | SGST output payable | LIABILITY | Proposed (SOC-101, FIN-17) |
| `2230` | IGST output payable | LIABILITY | Proposed (SOC-101, FIN-17) |
| `2300` | Advances from members | LIABILITY | Proposed (SOC-107) |
| `2350` | Unmatched receipts (`UNMATCHED_RECEIPTS` suspense) | LIABILITY | Proposed (SOC-108) |
| `2400` | Refundable deposits from members | LIABILITY | Proposed (SOC-107; amenity deposits SOC-242) |
| `4000` | Maintenance income | INCOME | Proposed (SOC-101) |
| `4200` | Interest on arrears | INCOME | Proposed (SOC-104) |
| `4300` | Cheque bounce charges recovered | INCOME | Proposed (SOC-107) |
| `5000` | Vendor Expense | EXPENSE | Yes (V12) |
| `5200` | Bank charges | EXPENSE | Proposed (SOC-107/SOC-108) |
| `5300` | Dues waived | EXPENSE | Proposed (SOC-104) |

dd-01 has one `2200` GST output account. These rules split it into CGST, SGST and IGST, because
member bills carry the three components separately (FIN-17).

## The running example

Unit A-101 is billed Rs 1,000 a month for maintenance (invoice INV-1, then INV-2 the next month).
No GST applies to this unit. A second example shows a taxable bill.

## 1. Invoice raised, without GST

INV-1, Rs 1,000 maintenance (SOC-101).

| Account | Debit | Credit |
|---|---:|---:|
| `1200` Member receivable (A-101) | 100000 | |
| `4000` Maintenance income | | 100000 |
| **Total** | **100000** | **100000** |

## 2. Invoice raised, with GST

A taxable bill of Rs 10,000 with 9% CGST and 9% SGST (intra-state). An inter-state supply would use
one IGST line of 180000 instead. Whether GST applies at all depends on the society's registration
and the per-member limit, which a chartered accountant must confirm before the pilot (FIN-17,
inferred). This table shows only the posting shape.

| Account | Debit | Credit |
|---|---:|---:|
| `1200` Member receivable | 1180000 | |
| `4000` Maintenance income | | 1000000 |
| `2210` CGST output payable | | 90000 |
| `2220` SGST output payable | | 90000 |
| **Total** | **1180000** | **1180000** |

## 3. Interest assessed

INV-1 is overdue, and the society's interest rule (SOC-104) assesses Rs 15.

| Account | Debit | Credit |
|---|---:|---:|
| `1200` Member receivable (A-101) | 1500 | |
| `4200` Interest on arrears | | 1500 |
| **Total** | **1500** | **1500** |

## 4. Receipt, full payment

A-101 pays Rs 1,000 by bank transfer against INV-1 (SOC-107; the VAN path in SOC-103 posts the same
journal). INV-1 becomes `PAID`.

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 100000 | |
| `1200` Member receivable (A-101) | | 100000 |
| **Total** | **100000** | **100000** |

## 5. Receipt, partial payment

A-101 pays Rs 600 of the Rs 1,000 due. INV-1 becomes `PART_PAID` with 40000 outstanding.

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 60000 | |
| `1200` Member receivable (A-101) | | 60000 |
| **Total** | **60000** | **60000** |

## 6. Receipt, over-payment

A-101 pays Rs 1,200 against Rs 1,000 due. Rs 1,000 clears INV-1 and Rs 200 becomes an advance. The
advance is money owed back to the member, so it is a liability, not income. Societix still holds no
money: the advance sits in the society's own bank account (ADR-0003).

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 120000 | |
| `1200` Member receivable (A-101) | | 100000 |
| `2300` Advances from members (A-101) | | 20000 |
| **Total** | **120000** | **120000** |

## 7. Advance applied to a later invoice

INV-2 (Rs 1,000) is raised with journal 1. The Rs 200 advance from journal 6 is then allocated to
it. INV-2 becomes `PART_PAID` with 80000 outstanding.

| Account | Debit | Credit |
|---|---:|---:|
| `2300` Advances from members (A-101) | 20000 | |
| `1200` Member receivable (A-101) | | 20000 |
| **Total** | **20000** | **20000** |

## 8. Cheque bounce

A-101's Rs 1,000 cheque was recorded with the same journal as example 4. It bounces. Up to three
journals follow.

**8a. Reversal of the receipt** (`reverses_txn` = the receipt's journal). INV-1 goes back to `OPEN`.

| Account | Debit | Credit |
|---|---:|---:|
| `1200` Member receivable (A-101) | 100000 | |
| `1000` Bank - Operating | | 100000 |
| **Total** | **100000** | **100000** |

The reversal mirrors the original receipt line for line. If the receipt had created an advance and
that advance was already applied, the advance allocation is reversed first.

**8b. The bank's charge to the society** (Rs 300; usually found on the bank statement, SOC-108).

| Account | Debit | Credit |
|---|---:|---:|
| `5200` Bank charges | 30000 | |
| `1000` Bank - Operating | | 30000 |
| **Total** | **30000** | **30000** |

**8c. Optional bounce-charge invoice to the member** (only where the society's bylaws allow it).

| Account | Debit | Credit |
|---|---:|---:|
| `1200` Member receivable (A-101) | 30000 | |
| `4300` Cheque bounce charges recovered | | 30000 |
| **Total** | **30000** | **30000** |

## 9. Credit note

INV-1 over-billed A-101 by Rs 100 (wrong area). A credit note reverses part of the income and
reduces what the unit owes (SOC-101, FIN-07).

| Account | Debit | Credit |
|---|---:|---:|
| `4000` Maintenance income | 10000 | |
| `1200` Member receivable (A-101) | | 10000 |
| **Total** | **10000** | **10000** |

A credit note on a taxable bill also reverses the tax. Crediting Rs 1,000 of the bill in example 2:

| Account | Debit | Credit |
|---|---:|---:|
| `4000` Maintenance income | 100000 | |
| `2210` CGST output payable | 9000 | |
| `2220` SGST output payable | 9000 | |
| `1200` Member receivable | | 118000 |
| **Total** | **118000** | **118000** |

A debit note is the same shape as an invoice (example 1 or 2).

## 10. Waiver

The committee waives the Rs 15 interest from example 3, with a maker and a different approver
(SOC-104, FIN-05). The waiver goes to its own expense account, so the reports show interest charged
and interest waived separately. **Inferred:** posting a waiver to its own expense account must be
confirmed by a chartered accountant.

| Account | Debit | Credit |
|---|---:|---:|
| `5300` Dues waived | 1500 | |
| `1200` Member receivable (A-101) | | 1500 |
| **Total** | **1500** | **1500** |

## 11. Refund of an advance

A-101 moves out with the Rs 200 advance unused. The society refunds it by bank transfer.

| Account | Debit | Credit |
|---|---:|---:|
| `2300` Advances from members (A-101) | 20000 | |
| `1000` Bank - Operating | | 20000 |
| **Total** | **20000** | **20000** |

## 12. Refundable deposit received

A-101 pays a Rs 5,000 refundable deposit (for example an interior-work deposit). It is owed back, so
it is a liability, not income.

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 500000 | |
| `2400` Refundable deposits from members (A-101) | | 500000 |
| **Total** | **500000** | **500000** |

## 13. Refundable deposit refunded

The work is finished and the deposit is returned in full.

| Account | Debit | Credit |
|---|---:|---:|
| `2400` Refundable deposits from members (A-101) | 500000 | |
| `1000` Bank - Operating | | 500000 |
| **Total** | **500000** | **500000** |

## 14. Payout executed (built, SOC-106)

A vendor payout with base 100000, GST input 18000 and TDS 10000. Net paid = base + GST - TDS =
100000 + 18000 - 10000 = 108000. This is the journal `PayoutLedgerRepository` posts, and only after
the payment aggregator confirms the transfer ([payouts](payouts.md)). The example in payouts.md uses
TDS 2000; the rule is the same.

| Account | Debit | Credit |
|---|---:|---:|
| `5000` Vendor Expense | 100000 | |
| `1300` GST Input Tax Credit | 18000 | |
| `2100` TDS Payable | | 10000 |
| `1000` Bank - Operating | | 108000 |
| **Total** | **118000** | **118000** |

## 15. Payout returned (planned, SOC-111)

The bank returns the 108000 because the vendor's account rejected it. The payout becomes `RETURNED`
and a reversal mirrors journal 14 (`reverses_txn` = the payout's journal).

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 108000 | |
| `2100` TDS Payable | 10000 | |
| `5000` Vendor Expense | | 100000 |
| `1300` GST Input Tax Credit | | 18000 |
| **Total** | **118000** | **118000** |

This assumes the TDS has not yet been deposited with the government. If it has, the `2100` line
needs a different treatment, which a chartered accountant must confirm in SOC-111 (inferred).

## 16. Unidentified money received (planned, SOC-108)

Rs 1,000 reaches the society's bank account and nobody can tell which unit it is from. It sits in the
suspense liability until it is identified, and it is not income.

| Account | Debit | Credit |
|---|---:|---:|
| `1000` Bank - Operating | 100000 | |
| `2350` Unmatched receipts (suspense) | | 100000 |
| **Total** | **100000** | **100000** |

## 17. Unidentified money allocated to a unit (planned, SOC-108)

The treasurer finds that the money in example 16 is A-101's payment for INV-1. No bank line is posted,
because the money arrived in example 16.

| Account | Debit | Credit |
|---|---:|---:|
| `2350` Unmatched receipts (suspense) | 100000 | |
| `1200` Member receivable (A-101) | | 100000 |
| **Total** | **100000** | **100000** |

**Inferred:** the suspense account and both entries (16 and 17) must be confirmed by a chartered
accountant before SOC-108 or SOC-103 uses them.

## Arithmetic check

Each table above was checked: the debit column total equals the credit column total.

| Example | Debits | Credits |
|---|---:|---:|
| 1 | 100000 | 100000 |
| 2 | 1180000 | 1000000 + 90000 + 90000 = 1180000 |
| 3 | 1500 | 1500 |
| 4 | 100000 | 100000 |
| 5 | 60000 | 60000 |
| 6 | 120000 | 100000 + 20000 = 120000 |
| 7 | 20000 | 20000 |
| 8a / 8b / 8c | 100000 / 30000 / 30000 | 100000 / 30000 / 30000 |
| 9 | 10000; taxable variant 100000 + 9000 + 9000 = 118000 | 10000; 118000 |
| 10 | 1500 | 1500 |
| 11 | 20000 | 20000 |
| 12 / 13 | 500000 / 500000 | 500000 / 500000 |
| 14 | 100000 + 18000 = 118000 | 10000 + 108000 = 118000 |
| 15 | 108000 + 10000 = 118000 | 100000 + 18000 = 118000 |
| 16 / 17 | 100000 / 100000 | 100000 / 100000 |
