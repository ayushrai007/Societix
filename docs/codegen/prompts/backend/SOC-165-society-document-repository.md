# SOC-165 — Society document repository

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-165** · component **Governance** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Highest**.
Added by the NoBrokerHood comparison review (items GOV-04). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
SOC-180 indexes bylaws and the archived copilot design has a bylaw-conflict advisor, but there is nowhere to upload a bylaw. Add folders with visibility (all members, owners, committee, auditor) and versioned documents (bylaw, registration, audit report, minutes, contract, policy) with effective_from so the copilot can cite the version in force. Members have a right to inspect society records (inferred).

## Preconditions (must already exist)
SOC-52, SOC-19.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Data model and contract (from the comparison review)
Restored from review item GOV-04. Field and state names are the starting design; a change needs a reason in the review register.
- `document_folder(tenant_id, id, parent_id, name, visibility ∈ {ALL_MEMBERS, OWNERS, COMMITTEE, AUDITOR})`.
- `document(tenant_id, id, folder_id, kind ∈ {BYLAW, REGISTRATION, AUDIT_REPORT, MINUTES, CONTRACT, POLICY, OTHER}, title, file_id, effective_from NULL, superseded_by NULL, uploaded_by, version)`. Files go through `SOC-52` (`PLT-04`).
- API: `GET/POST /api/v1/documents`, `POST /api/v1/documents/{id}/versions`, `GET /api/v1/documents/{id}/download` (a short-lived, logged grant). Bylaws carry `effective_from` so `SOC-180` can cite the version in force (`AI-05`).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET/POST /api/v1/documents and POST /api/v1/documents/{id}/versions work and are tenant-isolated
- GET /api/v1/documents/{id}/download returns a short-lived grant and is logged
- folder visibility is enforced for every role
- a bylaw carries effective_from and superseded_by, and publishing or superseding emits an event SOC-180 consumes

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
