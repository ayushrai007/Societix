# SOC-143 — DPDP data-principal rights service and data map

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-143** · component **Privacy** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PLT-13). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M5 privacy design](../../../delivery/tasks/M5-privacy-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
M5 promises consent, purge and masking, but no access, correction, erasure, grievance or nomination workflow exists. Write docs/privacy/data-map.md (every table and column with personal-data class, purpose, lawful basis, retention class, erasable or retained), add data_rights_request with due dates, run erasure as a job that tombstones personal fields and cascades to files and embeddings, and record deletion records that a restore must re-apply. Access and erasure also cover retained import data (SOC-200, SOC-201): the original export files and the unmapped records. The DPDP Rules were notified in November 2025 with phased commencement (inferred); counsel must confirm dates and duties.

## Preconditions (must already exist)
SOC-40, SOC-52, SOC-23.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation.
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Open questions (decide before building; do not guess)
- "Grievance officer" is not a role in Role.java: either add it (SOC-51) or name an existing role.
- The number of days each rights request must be answered in.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- docs/privacy/data-map.md covers every migration's tables and columns
- POST /api/v1/me/privacy/requests and GET /api/v1/privacy/requests (grievance officer) work with due dates
- an erasure tombstones personal fields, removes files and embeddings, keeps statutory accounting records, and writes a deletion record
- a restore drill re-applies deletion records before the system goes live
- the grievance contact is published in-app
- access and erasure requests cover retained import data: a person's fields are removed from retained records, and the original export is replaced by a redacted copy or deleted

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
