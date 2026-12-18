# SOC-124 — Multilingual gate UI + number-plate reading (ANPR)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-124** · component **Gate** · suggested sprint **S6** ·
size **3 point(s)** · priority **Low**.

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Localise the guard UI into the major Indian languages and add automatic vehicle number-plate reading for known vehicles. ANPR can use a third-party library/service. Where to start: i18n framework + an ANPR adapter interface.

## Preconditions (must already exist)
SOC-120.
Also required after the 2026-12 review: SOC-126 (vehicle register).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-13, PRK-01, PLT-19.

- GATE-13: procure hardware only after a vendor-neutral acceptance test; normalise vendor event ids.

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- guard UI is available in the language set defined in docs/standards/nfr.md (English, Hindi and the pilot state's language)
- a known vehicle plate is recognised and logged
- an unknown plate falls back to manual entry
- vehicle_access_event (source ANPR/RFID/FASTAG/MANUAL, hashed raw plate, matched vehicle, confidence, vendor event id) is unique per (tenant, source, vendor event id)
- a low-confidence match creates a manual-review visit and never opens a barrier automatically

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
