# Planned maintenance API

A maintenance schedule says how often an asset from the [asset register](assets.md) is serviced.
Societix writes one task for each service date. A task is completed with a result for every
checklist item, or skipped with a reason, so the society can show the AGM and its insurers that
lifts and fire systems were serviced.

General rules (errors, paging, `Idempotency-Key`, versions) are in [conventions](conventions.md).

## Who can do what

| Action | Roles |
|---|---|
| Read schedules and tasks | Secretary, Treasurer, Committee member, Facility manager, Auditor |
| Create or change a schedule; complete or skip a task | Secretary, Treasurer, Committee member, Facility manager |

## Endpoints

| Method and path | What it does |
|---|---|
| `GET /api/v1/maintenance-schedules` | Lists schedules by title. `assetId` and `active=true|false` are optional |
| `GET /api/v1/maintenance-schedules/{id}` | One schedule |
| `POST /api/v1/maintenance-schedules` | Creates a schedule. `201`. Needs `Idempotency-Key` |
| `PATCH /api/v1/maintenance-schedules/{id}` | Changes a schedule. Needs `expectedVersion` or `If-Match` |
| `GET /api/v1/maintenance-tasks` | Lists tasks by due date. `status`, `from`, `to`, `assetId`, `cursor` and `limit` are optional |
| `GET /api/v1/maintenance-tasks/{id}` | One task |
| `POST /api/v1/maintenance-tasks/{id}/complete` | Records the result of the service. Needs `Idempotency-Key` |
| `POST /api/v1/maintenance-tasks/{id}/skip` | Records that the service was deliberately not done. Needs `Idempotency-Key` |

Nothing is deleted. A schedule is switched off with `"active": false`.

## Schedule

```json
{
  "assetId": "…",
  "title": "Lift service",
  "rrule": "FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=1",
  "startsOn": "2027-01-01",
  "checklist": ["Brakes", "Doors", "Alarm"],
  "assigneeKind": "MEMBER",
  "assigneeId": "…",
  "reminderDaysBefore": 7
}
```

| Field | Meaning |
|---|---|
| `assetId` | An asset of this society that is not retired. It cannot be changed later |
| `title` | Up to 120 characters |
| `rrule` | How often the service falls due; see below |
| `startsOn` | The first date the rule can fall on. Today when left out. It cannot be changed later |
| `checklist` | 1 to 50 items of up to 200 characters |
| `assigneeKind`, `assigneeId` | `MEMBER` with a society membership id, or `VENDOR` with a vendor id. Changed together |
| `reminderDaysBefore` | 0 to 60. A task is written, and a member assignee told, this many days before it is due. 0 when left out |

The response adds `id`, `timezone`, `version`, `active` and `createdAt`. `timezone` is the
society's time zone when the schedule was created, and decides which day "today" is.

### The recurrence rule

`rrule` is a small subset of RFC 5545. Parts are separated by `;`.

| Part | Values |
|---|---|
| `FREQ` (required) | `DAILY`, `WEEKLY`, `MONTHLY`, `YEARLY` |
| `INTERVAL` | 1 to 366; 1 when left out. `FREQ=MONTHLY;INTERVAL=3` is every third month |
| `BYDAY` | With `WEEKLY` only: `MO,TH`. Without it, the weekday of `startsOn` |
| `BYMONTHDAY` | With `MONTHLY` only: 1 to 31, or -1 for the last day. Without it, the day of `startsOn` |

- A day that a month does not have falls on the month's last day: the 31st falls on 30 April, and a
  yearly 29 February falls on 28 February in a common year. This differs from RFC 5545, which
  skips such dates; a service is late, never skipped.
- Weeks run Monday to Sunday.
- `COUNT`, `UNTIL` and every other part are refused with `400`.
- The rule is stored and returned in one spelling, such as `FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,TH`.

## Tasks

A task is written when its due date enters the reminder window: `reminderDaysBefore` days before
it is due. Tasks further ahead do not exist yet. Creating or changing a schedule writes the tasks
already inside the window at once; after that the daily job writes them.

| Status | Meaning |
|---|---|
| `SCHEDULED` | Due on a later day |
| `DUE` | Due today |
| `OVERDUE` | The due date has passed |
| `DONE` | Completed, with checklist results |
| `SKIPPED` | Deliberately not done, with a reason |
| `CANCELLED` | Its schedule was switched off before it fell due |

`status` in a response is what the task is today in the schedule's time zone, even if the daily
job has not run yet. `DONE`, `SKIPPED` and `CANCELLED` are final.

### What a task keeps

A task keeps the schedule's `scheduleVersion`, assignee and `checklist` from the moment it was
written. Later changes to the schedule apply only to tasks written afterwards. The application
cannot change these columns or the due date.

Switching a schedule off cancels its `SCHEDULED` tasks. Tasks that are `DUE` or `OVERDUE` stay
open, to be completed or skipped.

### Completing a task

```json
{
  "results": [
    { "outcome": "PASS" },
    { "outcome": "FAIL", "note": "Door sensor does not stop the door" },
    { "outcome": "NOT_APPLICABLE" }
  ],
  "remarks": "Vendor informed",
  "raiseTicket": true
}
```

- `results` has one entry for each checklist item, in checklist order. `outcome` is `PASS`, `FAIL`
  or `NOT_APPLICABLE`; `note` is optional.
- The task becomes `DONE` with `completedAt`, `completedBy` (the caller's membership) and
  `checklistResult`, which repeats each item's text beside its outcome.
- With `"raiseTicket": true`, one [helpdesk](helpdesk.md) ticket is raised in the `MAINTENANCE`
  category listing the failed items, and its id is returned as `ticketId`. It needs at least one
  `FAIL`.
- A task that is `SCHEDULED` can be completed early.
- Completing or skipping a finished task answers `409`.

### Skipping a task

`POST .../skip` with `{ "remarks": "Lift is being replaced" }`. `remarks` is required.

## The daily job

The job `assets.maintenance-tasks` runs once a day. For each society with a schedule in use it:

1. claims the society's date in the job-run ledger, so a second run that day does nothing;
2. writes a task for every date a schedule falls on from seven days ago to the end of the reminder
   window, skipping dates that already have a task and schedules whose asset is retired;
3. stores `DUE` and `OVERDUE` on open tasks.

The database allows one task for one schedule and due date, so a repeated or concurrent run cannot
write a second one. The seven days cover a job that did not run for a few days: the missed
services appear as `OVERDUE`. Dates before the schedule was created are never written.

## Reminders

When a task is written and the assignee is a member, that member gets one in-app notification
("Lift service is due on 2027-04-01."). A vendor has no Societix account and is not told.

## Errors

| Status | Code | When |
|---|---|---|
| 400 | `SOC-400-VALIDATION` | A field is missing or out of range, the rule is outside the subset, the asset is retired, the assignee is not usable, `results` does not match the checklist |
| 403 | `SOC-403-…` | The caller's role may not do this |
| 404 | `SOC-404-…` | The schedule or task is not in this society |
| 409 | `SOC-409-…` | The task is already done, skipped or cancelled |
| 409 | `SOC-409-STALE-VERSION` | The schedule changed since the caller read it |
| 409 | `SOC-409-IDEMPOTENCY-CONFLICT` | The same `Idempotency-Key` was used with a different request |
