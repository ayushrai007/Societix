# Accounting periods API

Every ledger posting belongs to one accounting period of its society. Periods are created
automatically. A society can change how they are laid out, and closes each one with two people once it
has ended. The status of a period decides which postings it accepts. The rules come from the
[SOC-100 plan](../delivery/tasks/SOC-100-accounting-periods.md).

The society always comes from the verified sign-in token ([request tenancy](request-tenancy.md)).
Another society's period or request returns `404`. Errors are `application/problem+json`.

## Modes

| Mode | Periods |
|---|---|
| `MONTHLY` (default) | Twelve calendar months per financial year |
| `ANNUAL` | One period per Indian financial year, 1 April to 31 March |
| `MANUAL` | The society defines its own date ranges |

The mode is chosen at [onboarding](societies.md). `MONTHLY` and `ANNUAL` societies get every period of
the current financial year at once, all `OPEN`, including months that have already passed. From
1 March (India date) the daily job adds the next financial year. A `MANUAL` society gets no periods;
its treasurer requests the first one, starting on 1 April, before anything can post. Periods never
overlap, never leave a gap, and never cross 31 March.

## Which postings a period accepts

| Period status | `ORDINARY` entry | `ADJUSTMENT` entry |
|---|---|---|
| `OPEN` | Accepted | Accepted |
| `CLOSING` | Refused | Accepted |
| `CLOSED` | Refused | Refused |
| No period covers the date | Refused | Refused |

`AccountingPeriodService.resolveForPosting` applies this rule and locks the period until the posting
commits. Every new posting path must call it inside its own transaction. A database trigger checks the
same rule on each journal, so direct SQL cannot bypass it. A user's refused posting returns `409`. An
automated one (`PostingSource.AUTOMATED`) is moved to today's `OPEN` period instead, so that an event is
not lost; the caller records the returned `valueDate` in the journal.

A journal is sealed when its transaction commits: no line can be added to it later, not even a
balanced pair. A correction is a new journal.

## Read periods

Roles: `TREASURER`, `SECRETARY`, `AUDITOR`.

`GET /api/v1/accounting-periods` lists periods in date order.

| Query parameter | Meaning |
|---|---|
| `financialYear` | Calendar year in which the financial year starts: `2026` is April 2026 to March 2027 |
| `status` | `OPEN`, `CLOSING` or `CLOSED` |
| `from`, `to` | Keep periods that overlap this inclusive date range; either may be left out |
| `limit` | Page size, 1 to 100, default 50 |
| `cursor` | `nextCursor` from the previous page |

```json
{
  "items": [
    {
      "id": 12,
      "label": "Apr 2026",
      "startsOn": "2026-04-01",
      "endsOn": "2026-04-30",
      "financialYearStart": "2026-04-01",
      "status": "OPEN",
      "origin": "GENERATED",
      "closingStartedBy": null,
      "closingStartedAt": null,
      "closedBy": null,
      "closedAt": null
    }
  ],
  "nextCursor": null
}
```

`nextCursor` is `null` on the last page. Keep the same filters while paging. `label` is derived from the
dates: `Apr 2026`, `FY 2026-27`, or `1 Apr 2026 - 15 Jun 2026`.

`GET /api/v1/accounting-periods/{periodId}` returns one period in the same shape.

`GET /api/v1/accounting-periods/policy` returns the mode now, and the first financial year that a mode
change could still affect, with the mode currently planned for it:

```json
{
  "financialYearStart": "2026-04-01",
  "mode": "MONTHLY",
  "nextChangeFrom": "2027-04-01",
  "nextMode": "ANNUAL"
}
```

`nextChangeFrom` and `nextMode` are `null` while a manual period ends before 31 March, because its
financial year is only partly covered.

## Close a period

```mermaid
stateDiagram-v2
    [*] --> OPEN
    OPEN --> CLOSING: start-close
    CLOSING --> OPEN: reject-close
    CLOSING --> CLOSED: confirm-close
    CLOSED --> CLOSING: approved REOPEN request
```

Each call takes an `Idempotency-Key` header and returns the period.

| Call | Role | Rules (otherwise `409`) |
|---|---|---|
| `POST /api/v1/accounting-periods/{id}/start-close` | `TREASURER` | The period is `OPEN` and has ended (India date), and every earlier period is `CLOSED`. |
| `POST /api/v1/accounting-periods/{id}/confirm-close` | `SECRETARY` or `AUDITOR` | The period is `CLOSING`, somebody else started the close, and the period's total debits equal its total credits. |
| `POST /api/v1/accounting-periods/{id}/reject-close` with `{"reason": "..."}` | The starter, or any `SECRETARY` or `AUDITOR` | The period is `CLOSING` and was never reopened. It returns to `OPEN`. |

People are compared by user ID, so a treasurer who is also the secretary cannot confirm their own close.
Another treasurer who did not start the close gets `403` when rejecting it.

While a period is `CLOSING`, only adjustments can be posted into it. Closing does not post a journal, and
it does not yet check for unmatched payments; SOC-103 adds that check.

## Post an adjustment

`POST /api/v1/ledger/adjustments` with an `Idempotency-Key` header. Role: `TREASURER`. It returns `201`
with a `Location` of `/api/v1/ledger/adjustments/{id}`, which `GET` reads (`TREASURER`, `SECRETARY` or
`AUDITOR`; `404` for another society's adjustment or a journal that is not an adjustment).

```json
{
  "date": "2026-04-30",
  "reason": "Accrue the April water bill",
  "lines": [
    {"accountCode": "5000", "debitMinor": 50000, "memo": "April water"},
    {"accountCode": "1000", "creditMinor": 50000}
  ]
}
```

Amounts are whole paise: a decimal such as `10.9` is refused with `400`, never rounded. Each line has either a positive `debitMinor` or a positive `creditMinor`, there are 2
to 100 lines, and total debits equal total credits. Every `accountCode` is an active account of the society.
`reason` is required, up to 500 characters; `memo` is optional, up to 200. A date in a `CLOSED` period, or in
no period, returns `409`: correct a closed month with an adjustment in an open one, or reopen it.

The response repeats the input with the journal's `id`, `periodId`, `postedBy` and `postedAt`. A posted
adjustment cannot be changed; post another one to correct it.

## Change periods: raise a request

`POST /api/v1/accounting-period-requests` with an `Idempotency-Key` header. Role: `TREASURER`. It
returns `201` with a `PENDING` request and a `Location` header, and nothing changes until a different
user approves. `GET /api/v1/accounting-period-requests/{id}` (`TREASURER`, `SECRETARY` or `AUDITOR`)
reads one request whatever its status; an unknown id, or another society's, returns `404`.

```json
{"kind": "MODE_CHANGE", "mode": "ANNUAL", "reason": "One period a year is enough"}
{"kind": "MANUAL_CREATE", "startsOn": "2026-04-01", "endsOn": "2026-06-30"}
{"kind": "MANUAL_EDIT", "periodId": 12, "endsOn": "2026-07-31"}
{"kind": "REOPEN", "periodId": 12, "reason": "The April electricity bill was missing"}
{"kind": "FINANCIAL_YEAR_CLOSE", "financialYear": 2026}
```

`reason` is required for `REOPEN` and optional for the rest, up to 500 characters. A field that does not
belong to the `kind` returns `400`, and so does a `periodId` that is not a whole number.

| Kind | Rules (otherwise `409`) |
|---|---|
| `MODE_CHANGE` | Applies from `effectiveFrom`, the first financial year without periods. Existing periods never change. Leaving `MANUAL` needs the last period to end on 31 March. |
| `MANUAL_CREATE` | The year must use `MANUAL` mode. The period starts the day after the latest one ends. A society's first period must start on 1 April of its financial year. |
| `MANUAL_EDIT` | Moves the end of an `OPEN` manual period. If another period follows, its start moves too, and it must also be `OPEN` and manual. No existing posting may end up outside its period. |
| `REOPEN` | The period is the most recent `CLOSED` one, its financial year is open, and no later period is `CLOSING`. |
| `FINANCIAL_YEAR_CLOSE` | Every period of the year is `CLOSED`, the periods cover every day from 1 April to 31 March without a gap, and no other request is pending. |

An approved `REOPEN` puts the period back to `CLOSING`, not `OPEN`, so it accepts adjustments only. Its
close cannot be rejected; it is closed again with `confirm-close`, by somebody other than the treasurer who
requested the reopen.

An approved `FINANCIAL_YEAR_CLOSE` is permanent. No period of that year can be added, changed or reopened.
Post later corrections as adjustments in the current `OPEN` period.

## Decide a request

Both calls take an `Idempotency-Key` header. Role: `SECRETARY`; an `AUDITOR` may also decide `REOPEN` and
`FINANCIAL_YEAR_CLOSE`. The user who raised the request can never decide it, whatever roles they hold.

- `POST /api/v1/accounting-period-requests/{id}/approve` checks the request again and applies it.
- `POST /api/v1/accounting-period-requests/{id}/reject` with `{"reason": "..."}` (required).

Both return the request:

```json
{
  "id": "uuid",
  "kind": "MODE_CHANGE",
  "status": "APPROVED",
  "mode": "ANNUAL",
  "effectiveFrom": "2027-04-01",
  "financialYearStart": null,
  "periodId": null,
  "startsOn": null,
  "endsOn": null,
  "reason": "One period a year is enough",
  "makerId": "uuid",
  "requestedAt": "2026-12-15T06:00:00Z",
  "checkerId": "uuid",
  "decisionReason": null,
  "decidedAt": "2026-12-15T07:00:00Z"
}
```

`effectiveFrom` is set for `MODE_CHANGE`, and `financialYearStart` for `FINANCIAL_YEAR_CLOSE`. After
`MANUAL_CREATE` is approved, `periodId` is the new period. Repeating a call with the same key, user and
body returns the same result; reusing a key for something else returns `409`. Space around a `reason`
is ignored, but a different reason is a different body.

There is no endpoint to list requests yet, so the checker needs the request ID from the maker.

## Repeating a call

Repeating a call with the same `Idempotency-Key`, user and input never repeats the action. An adjustment
returns the posted journal, even after its period has closed. A close step or a request returns the period or
the request as it is now. Reusing a key for something else returns `409`.

## Errors

| Status | Code | When |
|---|---|---|
| `400` | `SOC-400-VALIDATION-ACCOUNTING-PERIOD` | Invalid filter, kind, dates or adjustment lines, or missing `Idempotency-Key` |
| `400` | `SOC-400-VALIDATION` | A body field fails validation, such as a blank rejection reason |
| `403` | | The role is missing, or it may not decide this kind of request or reject this close |
| `404` | `SOC-404-NOT-FOUND-ACCOUNTING-PERIOD` | No such period, request or financial year in this society |
| `409` | `SOC-409-CONFLICT-ACCOUNTING-PERIOD` | A rule above refuses the change or posting, the same person acts twice, the request was already decided, or the key was used for something else |

The outbox events are in [events.md](events.md#treasuryperiod-and-treasuryfinancial-yearclosed).

## Try it locally

Start the backend and sign in as described in
[getting started](../standards/getting-started.md#8-test-firebase-authentication-and-onboarding). You
need one user with `TREASURER` and a different one with `SECRETARY` in the same society.

```bash
API=http://localhost:8080/api/v1
curl -s "$API/accounting-periods?limit=5" -H "Authorization: Bearer $TREASURER_TOKEN"
curl -s "$API/accounting-periods/policy" -H "Authorization: Bearer $TREASURER_TOKEN"
curl -s -X POST "$API/accounting-period-requests" -H "Authorization: Bearer $TREASURER_TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: mode-1' \
  -d '{"kind":"MODE_CHANGE","mode":"ANNUAL"}'
curl -s -X POST "$API/accounting-period-requests/$REQUEST_ID/approve" \
  -H "Authorization: Bearer $SECRETARY_TOKEN" -H 'Idempotency-Key: mode-1-approve'
```

To close a period, pick the earliest one and post an adjustment while it is `CLOSING`. A period can close only
after its last day: a new `MONTHLY` society can close its first one from 1 May, and an `ANNUAL` one from the next
1 April.

```bash
PERIOD_ID=$(curl -s "$API/accounting-periods?limit=1" -H "Authorization: Bearer $TREASURER_TOKEN" | jq '.items[0].id')
PERIOD_DATE=$(curl -s "$API/accounting-periods/$PERIOD_ID" -H "Authorization: Bearer $TREASURER_TOKEN" | jq -r .startsOn)
curl -s -X POST "$API/accounting-periods/$PERIOD_ID/start-close" \
  -H "Authorization: Bearer $TREASURER_TOKEN" -H 'Idempotency-Key: close-1'
curl -s -X POST "$API/ledger/adjustments" -H "Authorization: Bearer $TREASURER_TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: adjust-1' \
  -d "{\"date\":\"$PERIOD_DATE\",\"reason\":\"Accrue the water bill\",\"lines\":[
       {\"accountCode\":\"5000\",\"debitMinor\":50000},{\"accountCode\":\"1000\",\"creditMinor\":50000}]}"
curl -s -X POST "$API/accounting-periods/$PERIOD_ID/confirm-close" \
  -H "Authorization: Bearer $SECRETARY_TOKEN" -H 'Idempotency-Key: confirm-1'
```
