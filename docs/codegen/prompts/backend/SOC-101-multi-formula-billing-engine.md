# SOC-101 — Multi-formula billing engine

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-101** · component **Treasury** · suggested sprint **W3** ·
size **3 point(s)** · priority **Highest**.

## Goal
Generate monthly invoices for approved SOC-14 units. Configure each society's base maintenance plan and rates for flat-rate or carpet-area billing. SOC-101 owns the policy for whether vacant units are billed. Metered water is a later add-on; keep charge composition extensible for a future decorator without adding meter data to SOC-14.

## Preconditions (must already exist)
SOC-14 (approved unit and occupancy records), SOC-20, SOC-100.
If a precondition is missing, **stop and tell me** instead of building around it.

> **Accounting periods (SOC-100 part 2):** ledger postings need an accounting period that accepts
> them. Once SOC-100 part 2A has merged, resolve it through SOC-100's shared period method rather
> than querying `accounting_period` directly. This is an automated posting, so follow rule R7.5 in
> [`SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md): if the
> event's date is in a period that is not `OPEN`, post on the processing date in the current `OPEN`
> period instead of failing.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- can generate invoices for eligible approved units in a society according to its vacant-unit billing policy
- supports flat-rate and per-sq-ft at minimum
- billing type, rate, and vacant-unit eligibility are configurable per society
- raising an invoice writes a billing.invoice.raised event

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
