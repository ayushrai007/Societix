# SOC-142 — Resident consent and directory masking

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-142** · component **Privacy** · suggested sprint **S7** ·
size **3 point(s)** · priority **Medium**.

**Design:** read [M5 privacy design](../../../delivery/tasks/M5-privacy-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Let residents choose who can see their details (e.g. hide phone number) without losing access to security features. Store granular consent. Where to start: a consent model + applying masking in the directory API.

## Preconditions (must already exist)
SOC-13.
Also required after the 2026-12 review: SOC-144 (access log) for reveal logging; SOC-16 for names in the directory.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: RES-07, PLT-14.

- RES-07: the admin list is today the largest personal-data exposure.

### Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation.

## Data model and contract (from the comparison review)
Restored from review item RES-07: `GET /api/v1/memberships?status&role&unitId&q&limit&cursor` returns `items[]`, `nextCursor` and `phoneMasked` (for example `+91 ••••• •4321`). The export permission and watermark are in [M5 privacy design](../../../delivery/tasks/M5-privacy-design.md).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a resident can hide their phone number from the directory
- masking doesn't break their gate/visitor access
- consent choices are stored and auditable
- GET /api/v1/memberships returns phoneMasked by default, pages with limit and cursor, and filters by status, role, unit and text
- POST /api/v1/memberships/{id}/phone-reveal {purpose} returns the full number and writes an access-log row
- GET /api/v1/directory for residents applies each member's consent choices
- an export of member data needs a separate export permission and carries a watermark naming the requester and the time (RES-07)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.


- MANDATORY privacy test: data that must auto-delete is actually gone; no PII in logs.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
