# SOC-104 — Defaulter reminder cadence (Day +1 to +30)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-104** · component **Treasury** · suggested sprint **W5** ·
size **3 point(s)** · priority **High**.

## Goal
Automatic chasing of unpaid bills with reminder messages only: day 1 gentle in-app/WhatsApp nudge, day 10 SMS/call, day 15 a firmer reminder, day 30 a formal notice document. Late fees and interest are not part of the cadence: they are posted by the dated billing rules in docs/api/billing.md, from the society's bylaw settings, and no statutory cap is assumed. Stops instantly when they pay. Uses the scheduled jobs (SOC-22) and notifications (SOC-30).

## Preconditions (must already exist)
SOC-22, SOC-30, SOC-40, SOC-103.
Also required after the 2026-12 review: SOC-23 (business date, job_run), SOC-53 (settings), SOC-33 (quiet hours) if merged.
If a precondition is missing, **stop and tell me** instead of building around it.

> **Accounting periods (SOC-100 part 2):** ledger postings need an accounting period that accepts
> them. Once SOC-100 part 2A has merged, resolve it through SOC-100's shared period method rather
> than querying `accounting_period` directly. This is an automated posting, so follow rule R7.5 in
> [`SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md): if the
> event's date is in a period that is not `OPEN`, post on the processing date in the current `OPEN`
> period instead of failing.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-05, FIN-06.

- FIN-05: interest_rule, interest_assessment, dues_waiver, dues_dispute and billing_deferment as in docs/api/billing.md. Interest in co-operative societies is set by bylaws and state rules (inferred); every line must be explainable.
- FIN-06: reminder_rule(step, days_after_due, channel_set, template_key, min_outstanding_minor, applies_to_bill_heads, active).

### Do-not-copy rules
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- an unpaid invoice triggers the reminder defined for each configured step (seeded +1/+10/+15/+30), claimed once per (invoice, step) in job_run
- paying mid-cadence cancels remaining reminders
- each stage change writes an event and is audited
- interest and late fees follow a dated interest_rule (method, rate, grace days, cap, rounding, bylaw reference) and post as their own invoice line or debit note
- GET /api/v1/billing/arrears?asOf returns principal, interest, late fee, advance, oldest due date and ageing bucket per unit
- a waiver needs an approver different from the requester; an open dispute or deferment stops reminders for that invoice
- non-urgent reminders respect society quiet hours
- the late-fee and interest rule (a dated bylaw rule, no assumed statutory cap) is recorded as an ADR (PLT-24)
- a dispute ends by POST /api/v1/billing/disputes/{id}/resolve (UPHELD or REJECTED) or the resident's withdraw, and reminders then resume; a waiver can be rejected by the checker or withdrawn by the requester

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.
- MANDATORY idempotency test: a repeated call/webhook/event causes no duplicate effect.


## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
