# SOC-183 — Auto-draft meeting minutes + tender comparison

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-183** · component **Copilot** · suggested sprint **W8** ·
size **3 point(s)** · priority **Low**.

**Design:** read [M3 AI copilot design](../../../delivery/tasks/M3-ai-copilot-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Two smaller copilot features: turn meeting notes into a formatted draft of minutes, and turn a set of vendor quotes into a comparison table. Where to start: a summarise prompt + a structured-extraction prompt.

## Preconditions (must already exist)
SOC-160, SOC-180.
Also required after the 2026-12 review: SOC-168 (minutes record) and SOC-115 (quotations).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GOV-07, VEN-04.

- GOV-07 and VEN-04: without these stores the outputs have nowhere to land and nothing to compare.

### Do-not-copy rules
- **DNC-13:** The assistant never raises a ticket on its own. It proposes a draft that the user confirms, and the conversation stays in its own access-controlled store.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- notes produce a readable draft of minutes
- multiple vendor quotes produce a comparison table
- outputs are editable by the user before saving
- draft minutes are saved as a DRAFT revision of the meeting's minutes record
- tender comparison reads structured quotation rows for one purchase request

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
