# Accounting periods API

Every ledger posting belongs to one accounting period of its society. SOC-100 part 2A creates the
periods automatically, lets a society change how they are laid out, and decides which postings a
period accepts. Closing, rejecting, reopening, the financial-year close and the adjustments endpoint
are SOC-100 part 2B; see the [plan](../delivery/tasks/SOC-100-accounting-periods.md).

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

## Change periods: raise a request

`POST /api/v1/accounting-period-requests` with an `Idempotency-Key` header. Role: `TREASURER`. It
returns `201` with a `PENDING` request and a `Location` header, and nothing changes until a different
user approves. `GET /api/v1/accounting-period-requests/{id}` (`TREASURER`, `SECRETARY` or `AUDITOR`)
reads one request whatever its status; an unknown id, or another society's, returns `404`.

```json
{"kind": "MODE_CHANGE", "mode": "ANNUAL", "reason": "One period a year is enough"}
{"kind": "MANUAL_CREATE", "startsOn": "2026-04-01", "endsOn": "2026-06-30"}
{"kind": "MANUAL_EDIT", "periodId": 12, "endsOn": "2026-07-31"}
```

`reason` is optional, up to 500 characters. A field that does not belong to the `kind` returns `400`, and
so does a `periodId` that is not a whole number.

| Kind | Rules (otherwise `409`) |
|---|---|
| `MODE_CHANGE` | Applies from `effectiveFrom`, the first financial year without periods. Existing periods never change. Leaving `MANUAL` needs the last period to end on 31 March. |
| `MANUAL_CREATE` | The year must use `MANUAL` mode. The period starts the day after the latest one ends. A society's first period must start on 1 April of its financial year. |
| `MANUAL_EDIT` | Moves the end of an `OPEN` manual period. If another period follows, its start moves too, and it must also be `OPEN` and manual. No existing posting may end up outside its period. |

## Decide a request

Both calls take an `Idempotency-Key` header. Role: `SECRETARY`, and never the user who raised the
request, whatever roles they hold.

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

After `MANUAL_CREATE` is approved, `periodId` is the new period. Repeating a call with the same key,
user and body returns the same result; reusing a key for something else returns `409`. Space around a
`reason` is ignored, but a different reason is a different body.

There is no endpoint to list requests yet, so the checker needs the request ID from the maker.

## Errors

| Status | Code | When |
|---|---|---|
| `400` | `SOC-400-VALIDATION-ACCOUNTING-PERIOD` | Invalid filter, kind, dates or missing `Idempotency-Key` |
| `400` | `SOC-400-VALIDATION` | A body field fails validation, such as a blank rejection reason |
| `403` | | The role is missing |
| `404` | `SOC-404-NOT-FOUND-ACCOUNTING-PERIOD` | No such period or request in this society |
| `409` | `SOC-409-CONFLICT-ACCOUNTING-PERIOD` | A rule above refuses the change, the maker decides their own request, or it was already decided |

The outbox events are in [events.md](events.md#treasuryperiod).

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
