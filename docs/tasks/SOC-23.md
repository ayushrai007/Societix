# SOC-23 — Society timezone, business date and tenant job-run ledger

Merge state: **Open**, not merged. Owner: Ayush. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V25.

## What was built

- **V25** adds `society.timezone` (NOT NULL, default `Asia/Kolkata`) with a trigger that refuses a
  zone PostgreSQL does not know, `society_holiday`, and `job_run`. Both tables have forced RLS on
  `tenant_id`. The runtime role may update only `society.timezone` and the outcome columns of
  `job_run`, and may not delete `job_run` rows.
- **`POST /api/v1/societies`** takes an optional `timezone` and returns it. Only region-based IANA
  zones are accepted.
- **`platform.jobs.BusinessCalendar`**: `zone(tenant)`, `today(tenant)`, `dateOf(tenant, instant)`,
  `isHoliday`, `onOrAfterHolidays` and `dueDate(tenant, days)`, which counts from the society's
  today and moves past its holidays, however many follow in a row.
- **`platform.jobs.JobRuns`**: `claim(tenant, jobKind, occurrenceKey, lease)`, `succeed`, `fail`.
  A claim commits on its own. An occurrence that succeeded is never claimed again. A failed one, or
  one whose lease ran out because its run died, is claimed again with the next attempt number. After
  five attempts it is `ABANDONED`. A run whose claim was taken over cannot record an outcome.
  `succeedWith(claim)` records success inside the job's own transaction, the one that writes its
  effect. It locks the occurrence and checks the claim, so a run whose lease ran out while it was
  still working cannot commit a second effect after a takeover, and a takeover that starts while the
  first run commits waits for it and then finds the occurrence done. `JobRunsIT` covers both cases
  with an outbox event as the effect.
- The contract renewal reminder job turns its run instant into each society's own date, so a
  reminder due on 30 January goes out once on 30 January where the society is.
- The scheduler's default zone (`SOCIETIX_JOBS_ZONE`) is now `Asia/Kolkata`. It only sets when the
  scheduler wakes; jobs compute dates per society.

## Acceptance criteria

| Criterion | Test |
|---|---|
| `society` has a NOT NULL IANA timezone defaulting to `Asia/Kolkata` | `SocietyOnboardingIT.aSocietyStoresItsTimeZoneAndDefaultsToKolkata`, `anUnknownOrFixedOffsetTimeZoneIsRejected`; `BusinessCalendarIT.theDatabaseRefusesAnUnknownTimeZone` |
| `BusinessCalendar.today(tenant)` returns the society-local date and is used for due-date computation | `BusinessCalendarIT.todayIsTheSocietyLocalDateNotTheServers` (20:00 UTC on 20 Dec is 21 Dec in Kolkata, 20 Dec in London) and `aDueDateIsCountedFromTheLocalDateAndSkipsHolidays`. No code on master computes a due date yet; `dueDate` is the method SOC-101 and SOC-104 use, and `docs/api/conventions.md` section 9 says so. |
| `job_run` has UNIQUE (tenant_id, job_kind, occurrence_key) with lease, attempt and terminal status; a retried or concurrent run claims an occurrence once | `JobRunsIT.concurrentRunsClaimAnOccurrenceOnce` (8 threads, 1 claim), `aSucceededOccurrenceIsNeverClaimedAgain`, `aFailedOccurrenceIsRetriedWithTheNextAttemptThenAbandoned`, `aRunThatDiedIsTakenOverOnlyAfterItsLease`, `occurrencesAreTenantIsolated` |
| Docs state that dates are society-local `LocalDate` and instants are UTC, and SOC-22.md and the archive agree | `docs/api/conventions.md` section 9, `docs/tasks/SOC-22.md`, `docs/archive/README.md`, `docs/standards/getting-started.md`, `.env.example` |

`BusinessCalendarIT.holidaysAreTenantIsolated` covers RLS on holidays.

## Not in this ticket

- No endpoint manages holidays yet; SOC-53 (per-society settings) can add one.
- Weekly days off are not modelled: only listed holidays are skipped.
