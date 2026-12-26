# SOC-162 — Secret, verifiable e-voting (PAIR TASK)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-162** · component **Governance** · suggested sprint **S9** ·
size **5 point(s)** · priority **High**.

> **Hard internals:** the [M2 governance design](../../../delivery/tasks/M2-governance-design.md) comes first. The archived
> [deep-dive](../../../archive/deep-dives/dd-03-crypto-evoting.md) gives algorithm background only; where they differ, the design page wins.

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
The hardest governance piece: online ballots that are secret (no member, committee member or auditor sees how you voted) yet verifiable (the count can be proven correct and not tampered with). Build as a PAIR. Uses a commit-reveal scheme + the hash-chained audit log - see the archived e-voting deep-dive. Don't start this in a phase's last sprint.

## Preconditions (must already exist)
SOC-40, SOC-161.
Also required after the 2026-12 review: SOC-17 (unit ownership).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GOV-06.

- GOV-06: define co-owner handling per bylaw; abstentions and recount need an independent review before claiming binding secret voting.

### Do-not-copy rules
- **DNC-16:** Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist.

## Open questions (decide before building; do not guess)
- The co-owner bylaw setting and record date, as in SOC-161.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- an eligible owner casts exactly one weighted vote per unit
- the tally is verifiable without revealing individual votes to members, the committee or auditors (accepted for this release, 2026-12-27: the server sees the choice as it is cast, and someone with full database access can match a ballot to its voter)
- duplicate or ineligible votes are rejected and logged
- eligibility is checked against the frozen voter roll, never against roles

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
