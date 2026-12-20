# SOC-181 — Natural-language financial Q&A (RAG)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-181** · component **Copilot** · suggested sprint **W5** ·
size **5 point(s)** · priority **Medium**.

> **Hard internals:** the [M3 AI copilot design](../../../delivery/tasks/M3-ai-copilot-design.md) comes first. The archived
> [deep-dive](../../../archive/deep-dives/dd-04-ai-copilot-rag.md) gives algorithm background only; where they differ, the design page wins.

**Design:** read [M3 AI copilot design](../../../delivery/tasks/M3-ai-copilot-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Let a committee member ask plain-English questions and get grounded answers with citations, built on retrieval (find relevant data) + generation (AI writes the answer). Must stay within the user's society and answer in under 2.5s (cache repeats). See the archived RAG deep-dive.

## Preconditions (must already exist)
SOC-100, SOC-180.
Also required after the 2026-12 review: SOC-19 (unit scope), SOC-144 (access log).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: AI-01, AI-02, AI-03, AI-04.

- AI-02: copilot_conversation and copilot_message with citations jsonb and abstained; POST /api/v1/copilot/conversations/{id}/messages returns 202.
- AI-03: two destinations: platform support (to the Societix team) and the helpdesk ticket (to the society).
- AI-04: privacy is the brand; an assistant that tells resident A that B is a defaulter breaks it.

### Do-not-copy rules
- **DNC-13:** The assistant never raises a ticket on its own. It proposes a draft that the user confirms, and the conversation stays in its own access-controlled store.
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a NL question returns an answer grounded in the society's own data with citations
- it never surfaces another society's data
- a repeated query returns within 2.5s
- every answer carries citations (source kind, id, version or effective date) or abstains with a handoff
- retrieval filters by the caller's role and unit scope (SOC-19); other members' names and phones are redacted unless the caller holds a committee role
- a retried turn with the same clientMessageId creates no second message
- a ticket is created only by confirming a draft; every turn writes an access-log row (SOC-144)
- a role downgrade mid-conversation narrows the next answer
- the first slice answers how-to questions from the HELP corpus, with links to screens, before any ledger retrieval; financial Q&A follows once billing data exists (AI-01)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
