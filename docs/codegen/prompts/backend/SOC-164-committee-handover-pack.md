# SOC-164 — Committee handover pack

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-164** · component **Governance** · suggested sprint **S10** ·
size **2 point(s)** · priority **Low**.

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
When a committee changes, produce a pack transferring records, vendor contracts, bank signatory info, and open items to the incoming committee. Where to start: a report that bundles the relevant records.

## Preconditions (must already exist)
SOC-160.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: HD-01, VEN-05, GOV-03, FIN-12, PLT-08, PLT-23.

- HD-01, VEN-05, GOV-03, FIN-12, PLT-08 and PLT-23 are listed per change in the register under PR #39.

### Do-not-copy rules
- **DNC-14:** One vendor master with roles; never a second, unrelated vendor list.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- an outgoing committee can generate a handover pack
- it includes contracts, signatories, and open tickets
- access transfers to the incoming committee
- foreign keys between tenant tables include tenant_id
- every new event type is registered with a consumer or as audit-only

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.



## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
