# SOC-125 — Workers: society staff and household help

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-125** · component **Gate** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items GATE-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Daily help is the highest-frequency gate traffic in Indian societies (inferred), but the only notion of staff is a SECURITY_GUARD membership. Add worker (society staff, daily help, vendor staff), dated worker_assignment to units or employers, and worker_credential (passcode hash and validity). Check-in by staff passcode creates a DAILY_HELP visit for each assigned unit and an arrival notification, not an approval prompt. A worker serving homes in two societies keeps cross-society phone numbers private.

## Preconditions (must already exist)
SOC-17, SOC-122.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- GATE-06 attendance endpoints are a parked 'could' item that builds on this.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-08:** No biometric attendance. Attendance comes from gate entries and exits; store an ID-verification outcome (who verified, when, document type, last four digits) rather than document images unless a police-verification process requires a copy.
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Data model and contract (from the comparison review)
Restored from review item GATE-05. Field and state names are the starting design; a change needs a reason in the review register.
- `worker(tenant_id, id, kind ∈ {SOCIETY_STAFF, DAILY_HELP, VENDOR_STAFF}, display_name, phone_enc, photo_ref NULL, status)`.
- `worker_assignment(tenant_id, worker_id, unit_id NULL, employer_membership_id NULL, valid_during daterange)`.
- `worker_credential(tenant_id, worker_id, passcode_hash, valid_until, rotated_at)`.
- API: `POST /api/v1/workers` (a resident adds their own help, pending approval; the committee adds staff), `POST /api/v1/workers/{id}/assignments`, `POST /api/v1/workers/{id}/decision`, `GET /api/v1/me/workers`.
- A check-in with `entry_mode=STAFF_PASSCODE` creates a `DAILY_HELP` visit per assigned unit, with an "arrived" notification, not an approval prompt.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a resident adds their own help (pending approval); the committee adds society staff
- removing one assignment keeps the worker's other assignments
- a STAFF_PASSCODE check-in creates one DAILY_HELP visit per assigned unit and notifies residents of arrival
- worker phone numbers are encrypted and never shown across societies
- attendance is derived from gate entries and exits; no biometric data is captured

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read or write society B.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
