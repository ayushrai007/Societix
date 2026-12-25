# Manual vouchers

SOC-109. Bank charges, interest received, petty cash and year-end entries are posted as manual
vouchers. A treasurer or an accountant drafts a voucher; a different user approves it, which posts
one ledger journal and gives the voucher its number. An accountant drafts but never approves or
rejects a voucher (SOC-51). A voucher is never deleted. A draft that should not post is
rejected, and a posted voucher is corrected by a reversing voucher that is approved the same way.

| Endpoint | Roles |
|---|---|
| `POST /api/v1/ledger/vouchers` (`Idempotency-Key`) | Treasurer, accountant |
| `POST /api/v1/ledger/vouchers/{id}/reversal` (`Idempotency-Key`) | Treasurer (whether an accountant may draft a reversal is not decided) |
| `POST /api/v1/ledger/vouchers/{id}/approve` (`Idempotency-Key`) | Treasurer, Secretary, committee member, but never the voucher's maker and never an accountant |
| `POST /api/v1/ledger/vouchers/{id}/reject` | Treasurer, Secretary, committee member (a treasurer may withdraw their own draft; whether an accountant may withdraw theirs is not decided, so they cannot yet) |
| `GET /api/v1/ledger/vouchers?status=&page=&size=` | Treasurer, Secretary, committee member, auditor, accountant |
| `GET /api/v1/ledger/vouchers/{id}` | Treasurer, Secretary, committee member, auditor, accountant |

## Create

```json
POST /api/v1/ledger/vouchers
Idempotency-Key: <a new key for each voucher>
{
  "type": "JOURNAL",
  "date": "2026-12-23",
  "narration": "Bank charges for December",
  "lines": [
    { "accountCode": "5000", "debitMinor": 2500, "memo": "SMS and NEFT charges" },
    { "accountCode": "1000", "creditMinor": 2500 }
  ]
}
```

- `type` is `JOURNAL`, `PAYMENT`, `RECEIPT` or `CONTRA`. Each type has its own number series.
- Lines are in paise, at least two, with equal total debits and credits, each on an active account
  of the society. Each line has exactly one of `debitMinor` and `creditMinor`.
- The response is `201` with the draft: `status` `DRAFT`, no `voucherNumber`, no journal.
- The same key with the same body replays the first response; another body returns
  `409 SOC-409-IDEMPOTENCY-CONFLICT`.

## Approve

`POST .../{id}/approve` posts the draft. The approver must be a different user from the maker
(`409`). Posting follows the [accounting period](accounting-periods.md) rules: the voucher's date
must fall in an `OPEN` period. A `CLOSING` period accepts only adjustments, and a `CLOSED` or
missing period accepts nothing, so approval returns `409` and the voucher stays `DRAFT`.

On success the voucher is `POSTED` with `voucherNumber`, `financialYear`, `checkerId`, `decidedAt`
and `ledgerTransactionId`. The journal has `source_type = 'VOUCHER'`, `entry_kind = 'ORDINARY'`, the
voucher's lines, and `voucher_type`, `voucher_financial_year` and `voucher_number`. The audit chain
records it as `LEDGER_POSTED`.

Numbers look like `JV/2026-27/0001` (`PV`, `RV` and `CV` for the other types). They run per
society, type and financial year, from `0001`, with no gaps: a number is taken only when an approval
posts, under a lock on the series row, and a refused approval takes none. The database also refuses
a repeated number (`UNIQUE (tenant_id, voucher_type, voucher_financial_year, voucher_number)`) and
a number whose year is not the posting date's financial year.

## Correct

There is no `DELETE`, and the database refuses one even from the table owner.

- A draft is rejected with `{"reason": "..."}`; it becomes `REJECTED` and can never post.
- A posted voucher is corrected with `POST .../{id}/reversal {"date": "...", "narration": "..."}`
  (`narration` is optional and defaults to "Reversal of JV/..."). This drafts a voucher of the same
  type with debits and credits swapped and `reversesVoucherId` set. Once approved, its journal's
  `reverses_txn` points at the original journal, and the original shows `reversedByVoucherId`. A
  voucher has at most one reversal that is a draft or posted, a reversal cannot be reversed, and a
  reversal cannot be dated before the original. A rejected reversal draft stays in the history and
  does not count, so a corrected reversal can be drafted after it; `reversedByVoucherId` names only
  a draft or posted reversal.
- A posted or rejected voucher and every voucher line are unchangeable in the database.

## Errors

Codes carry the `ACCOUNTING-PERIOD` suffix, as for adjustments: `400 SOC-400-VALIDATION-ACCOUNTING-PERIOD`,
`404 SOC-404-NOT-FOUND-ACCOUNTING-PERIOD`, `409 SOC-409-CONFLICT-ACCOUNTING-PERIOD`.

## Not yet

- `attachmentIds` (SOC-52 private files) wait for SOC-52 (#69) to merge.
- A draft cannot be edited; reject it and draft again.
