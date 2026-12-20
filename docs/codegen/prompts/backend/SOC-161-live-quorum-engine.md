# SOC-161 — Live quorum engine

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-161** · component **Governance** · suggested sprint **S8** ·
size **3 point(s)** · priority **High**.

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
During a meeting, track attendance and voting weight live (owners vs validated proxies) against the legal threshold, so the committee knows when voting can start. State laws set the weights. See glossary (quorum/proxy).

## Preconditions (must already exist)
SOC-160.
Also required after the 2026-12 review: SOC-17 (unit ownership).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GOV-06.

- GOV-06: co-owners share one vote per unit, or the first-named owner votes, per bylaw. A count from roles cannot be defended at the registrar (inferred).

### Do-not-copy rules
- **DNC-16:** Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist.

## Open questions (decide before building; do not guess)
- The bylaw setting for co-owner voting (one vote per unit, and who casts it), and where the record date for the roll comes from.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- attendance updates the quorum count live
- owners and proxies are weighted correctly
- the UI shows 'quorum met' when the threshold is reached
- a voter_roll per meeting is frozen when the notice is issued, from unit ownership valid on the record date
- proxies are proxy_authorisation rows per unit with a validating actor and document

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
