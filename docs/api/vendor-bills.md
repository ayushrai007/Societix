# Vendor bills API (SOC-113)

A vendor bill records a vendor's invoice as the society owes it. The treasurer records it as a
draft; a committee member who did not record it approves it, which books the accrual journal.
[Payouts](payouts.md#paying-vendor-bills-soc-113) then pay it, in one go or in parts.

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims. The society is always the token's verified society (SOC-13). A bill
from another society returns `404`. Commands need an `Idempotency-Key` of 1 to 200 characters.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/vendor-bills` | `TREASURER` (maker) | `201`, status `DRAFT` |
| `POST` | `/api/v1/vendor-bills/{id}/approve` with `If-Match` | `COMMITTEE_MEMBER`, not the maker | `200`, status `APPROVED`, accrual journal posted |
| `POST` | `/api/v1/vendor-bills/{id}/cancel` with `If-Match` and `{"reason": "..."}` | `TREASURER` | `200`, status `CANCELLED` |
| `GET` | `/api/v1/vendor-bills?vendorId=&status=&page=&size=` | `TREASURER`, `SECRETARY`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, newest bill date first |
| `GET` | `/api/v1/vendor-bills/{id}` | as the list | `200`, `{"bill", "payments"}` |
| `GET` | `/api/v1/vendors/{id}/outstanding` | as the list | `200`, the vendor's approved bills that are not fully paid |
| `GET` | `/api/v1/ledger/reports/vendor-ageing?asOf=` | as the list | `200`, what is owed to each vendor by days past due |

## Recording a bill

```json
{
  "vendorId": "uuid of an ACTIVE vendor",
  "vendorInvoiceNo": "INV-2026-0412",
  "billDate": "2026-11-20",
  "dueOn": "2026-12-20",
  "poId": null,
  "grossMinor": 100000,
  "gstInputMinor": 18000,
  "tdsSection": "194C",
  "tdsMinor": 2000,
  "expenseAccountId": null,
  "description": "Lift maintenance, November"
}
```

- The vendor invoice number is unique per vendor. A second bill with the same number returns
  `409 SOC-409-CONFLICT`.
- `payableMinor` = gross + input GST − TDS, and must be positive. `dueOn` cannot be before `billDate`.
- TDS needs a section. When `tdsSection` is left out, the vendor's default section is used; with
  neither, the request returns `400 SOC-400-VALIDATION-VENDOR-BILL`.
- `expenseAccountId` is an active expense account of the society; left out, it is `5000` Vendor
  Expense. The vendor's payable account is the vendor master's `payableAccountId`, or `2000` Vendors
  Payable, which V46 adds to every society. Both are fixed when the bill is recorded.
- `poId` is optional. When given it must be a purchase order of the society
  ([procurement](procurement.md#vendor-bills-against-an-order)) from the same vendor that has been
  issued and is not cancelled (`400` if it is not the society's or is another vendor's, `409` if it
  was never issued or is cancelled). The order's bills that are not cancelled, this one included, may
  add up (`grossMinor + gstInputMinor`) to no more than the total of the order's last issued revision;
  otherwise `409`. An amendment that is a draft or waits for approval does not raise or lower that total
  until it is issued, and it is not issued below the order's bills that are not cancelled. The database
  checks the order, its vendor and the total too.

## Approval and the accrual journal

Approval posts one balanced journal on the bill date, in the period that contains it:

| Account | Debit | Credit |
|---|---|---|
| Expense (`5000` or the chosen account) | gross | |
| `1300` GST Input Tax Credit | input GST | |
| `2100` TDS Payable | | TDS |
| Vendor payable (`2000` or the vendor's) | | payable |

With no open period for the bill date, approval returns `409 SOC-409-CONFLICT` and nothing is
posted. The maker approving returns `409 SOC-409-MAKER-CHECKER`. The same checker approving again
returns the bill unchanged; anyone approving a bill that is not a draft gets
`409 SOC-409-INVALID-TRANSITION-VENDOR-BILL`.

## Paid status

The bill's status follows the executed payouts against it: `APPROVED` with nothing paid,
`PART_PAID`, then `PAID`. A payout that fails or comes back after executing takes its payment off the
bill again.

## Cancelling

A draft is withdrawn with no journal. An approved bill with no payout against it is reversed with a
journal dated today. A bill with a payout that is requested, approved, submitted or executed cannot
be cancelled (`409 SOC-409-INVALID-TRANSITION-VENDOR-BILL`); reject or cancel the payout first. A
bill is never deleted, and its amounts never change after it is recorded (DNC-03).

## Outstanding and ageing

`GET /api/v1/vendors/{id}/outstanding` returns `outstandingMinor` (payable less executed payouts),
`inPaymentMinor` (payouts requested, approved or submitted) and each open bill with the same three
figures.

`GET /api/v1/ledger/reports/vendor-ageing?asOf=2026-12-31` (today by default) returns, for each vendor
with something owed on that date, buckets by days past the due date: `notDueMinor`,
`days1To30Minor`, `days31To60Minor`, `days61To90Minor` and `over90Minor`, plus totals. It counts
bills dated on or before `asOf`, less payouts that executed by then and have not failed or come back.

## Events

`treasury.vendor-bill.recorded`, `treasury.vendor-bill.approved` and `treasury.vendor-bill.cancelled`
are `AUDIT_ONLY`; the bill and its journals are the record. See [events](events.md).
