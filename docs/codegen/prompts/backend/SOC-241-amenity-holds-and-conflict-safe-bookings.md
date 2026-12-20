# SOC-241 — Amenity holds and conflict-safe bookings

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-241** · component **Amenities** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items AMN-03, AMN-06). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Double-booking the party hall on a festival weekend is a visible failure that only a database constraint prevents. Add amenity_booking with an exclusion constraint on active slots, holds that expire on server time, separate booking and payment status, committee decisions and cancellation. Publish docs/api/amenities.md with the state diagram and a two-client race sequence.

## Preconditions (must already exist)
SOC-240, SOC-19.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- AMN-05 classes and amenity visitors are a parked 'could' item.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Data model and contract (from the comparison review)
Restored from review item AMN-03. Field and state names are the starting design; a change needs a reason in the review register.
- `amenity_booking(tenant_id, id, amenity_unit_id, unit_id, booked_by, slot tstzrange, headcount, status ∈ {HELD, PENDING_APPROVAL, PENDING_PAYMENT, CONFIRMED, CANCELLED, EXPIRED, COMPLETED, NO_SHOW}, hold_expires_at, policy_version, payment_status ∈ {NOT_REQUIRED, DUE, PAID, REFUND_DUE, REFUNDED}, version)`.
- `EXCLUDE USING gist (tenant_id WITH =, amenity_unit_id WITH =, slot WITH &&) WHERE (status IN ('HELD','PENDING_APPROVAL','PENDING_PAYMENT','CONFIRMED'))`: only those four states block a slot.
- API: `GET /api/v1/amenities/{id}/availability?date` (lists free slots), `POST /api/v1/amenity-bookings` (10-minute `HELD`, `Idempotency-Key`), `POST /api/v1/amenity-bookings/{id}/confirm`, `POST /api/v1/amenity-bookings/{id}/decision`, and `POST /api/v1/amenity-bookings/{id}/cancel`.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- two parallel requests for the last slot produce at most one winner; the loser gets 409 SOC-409-CONFLICT-SLOT-UNAVAILABLE
- POST /api/v1/amenity-bookings creates a HELD booking with a 10-minute expiry (Idempotency-Key) and a job expires holds
- confirm, decision and cancel endpoints work; booking status and payment status are separate
- docs/api/amenities.md shows HELD -> PENDING_APPROVAL/PENDING_PAYMENT -> CONFIRMED -> COMPLETED / CANCELLED / EXPIRED / NO_SHOW
- GET /api/v1/amenities/{id}/availability?date lists free slots; only HELD, PENDING_APPROVAL, PENDING_PAYMENT and CONFIRMED bookings block a slot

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
