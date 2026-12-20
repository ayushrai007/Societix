# SOC-166 — General notices and circulars

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-166** · component **Governance** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items GOV-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
A notice exists only as an AGM meeting notice, one per meeting. Circulars are the most frequent committee task (inferred). Introduce one notice model (CIRCULAR, MEETING_NOTICE, MINUTES, EMERGENCY) with drafts, audience frozen at publication, expiry, corrections, attachments and per-recipient read state; SOC-160's meeting notice becomes the MEETING_NOTICE kind with its append-only and proof guarantees kept. Follow-up of SOC-160.

## Preconditions (must already exist)
SOC-160, SOC-33, SOC-52.
Also required after the 2026-12 review: SOC-18 (blocks, for block audiences).
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-10:** Only the committee sends notices. Vendors never message residents through Societix.

## Data model and contract (from the comparison review)
Restored from review item GOV-01. Field and state names are the starting design; a change needs a reason in the review register.
- `notice(tenant_id, id, kind ∈ {CIRCULAR, MEETING_NOTICE, MINUTES, EMERGENCY}, meeting_id NULL, title, body_markdown, audience jsonb {all | blockIds | roles | unitIds}, attachments, status ∈ {DRAFT, SCHEDULED, PUBLISHED, WITHDRAWN, SUPERSEDED}, publish_at, expires_on, revision, supersedes_id)`.
- `notice_recipient(tenant_id, notice_id, membership_id, unit_id, first_channel, event_id, read_at NULL, acknowledged_at NULL)`. (`read_at` is supporting evidence; whether `READ` is tracked as its own delivery state follows `GOV-02` if accepted.)
- `SOC-160`'s meeting notice becomes the `MEETING_NOTICE` kind, keeping its append-only record, notice-period check, and proof guarantees.
- API: `POST /api/v1/notices`, `POST /api/v1/notices/{id}/publish {expectedVersion}`, `POST /api/v1/notices/{id}/corrections`, `GET /api/v1/me/notices`, `POST /api/v1/me/notices/{id}/read`, `GET /api/v1/notices/{id}/recipients?read=false`. Store body as Markdown rendered with an allow-list, never raw HTML.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/notices, POST /api/v1/notices/{id}/publish {expectedVersion} and POST /api/v1/notices/{id}/corrections work
- the audience is frozen at publication and recipients are written in the same transaction as the outbox events
- GET /api/v1/me/notices and POST /api/v1/me/notices/{id}/read work; GET /api/v1/notices/{id}/recipients?read=false lists unread recipients
- the body is Markdown rendered with an allow-list, never raw HTML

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
