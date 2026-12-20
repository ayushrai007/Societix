# SOC-160 — AGM meeting notices with proof of delivery

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-160** · component **Governance** · suggested sprint **S8** ·
size **2 point(s)** · priority **High**.

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Create and send the legally-required meeting notices the right number of days in advance, and record proof they were delivered (via the notification service). See docs/04-the-6-modules.md#m2.

## Preconditions (must already exist)
SOC-30.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GOV-02, GOV-01.

- GOV-02: `master` stores a WhatsApp read callback as `DELIVERED` in `notification_delivery_attempt`, which PR #38 reads; PR #41 does the same for Twilio. Proposed, not decided yet: if GOV-02 is accepted, SOC-33 records `READ` separately, with state precedence `READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN`. Open question: whether GOV-02 is accepted. Until it is, build delivery proof only, and do not fold any new read status into `DELIVERED`. A `failed` callback after `SENT` or `ACCEPTED` is applied and still starts the channel fallback. It never replaces `DELIVERED` or `READ`. What counts as legal proof (delivery to the registered channel, not reading) is inferred; confirm with counsel.
- GOV-01: keep SOC-160's append-only and proof guarantees so the notice can later become the MEETING_NOTICE kind of SOC-166.

### Do-not-copy rules
- **DNC-10:** Only the committee sends notices. Vendors never message residents through Societix.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a notice can be scheduled with the required notice period
- delivery is recorded as proof
- residents receive it on their preferred channel
- if GOV-02 is accepted: a read callback is stored as READ with read_at, never folded into DELIVERED, and the proof shows delivered_at and read_at per recipient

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
