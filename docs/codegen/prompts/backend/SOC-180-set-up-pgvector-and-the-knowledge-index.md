# SOC-180 — Set up pgvector and the knowledge index

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-180** · component **Copilot** · suggested sprint **W5** ·
size **3 point(s)** · priority **Medium**.

> **Hard internals:** the [M3 AI copilot design](../../../delivery/tasks/M3-ai-copilot-design.md) comes first. The archived
> [deep-dive](../../../archive/deep-dives/dd-04-ai-copilot-rag.md) gives algorithm background only; where they differ, the design page wins.

**Design:** read [M3 AI copilot design](../../../delivery/tasks/M3-ai-copilot-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Enable the pgvector extension and build the index of searchable society knowledge (bylaws, state-law rules, ledger summaries) as embeddings. This is what the AI searches. See docs/04-the-6-modules.md#m3 and glossary (RAG/embedding).

## Preconditions (must already exist)
SOC-5, SOC-13.
Also required after the 2026-12 review: SOC-165 for BYLAW; SOC-168 for MOM; SOC-115 for QUOTE. Index only kinds whose store exists.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: AI-01, AI-05.

- AI-05: an index built from sources that do not exist is a demo. Mark BYLAW blocked on SOC-165.
- The embedding size is an open decision recorded in docs/archive/README.md.
- Migration number: V21 is proposed for this task. Use it only if no higher version has merged; otherwise take the next free number. See [the order rule](../../../database-migrations.md#order-of-the-reserved-versions).

### Do-not-copy rules
- **DNC-13:** The assistant never raises a ticket on its own. It proposes a draft that the user confirms, and the conversation stays in its own access-controlled store.
- **DNC-16:** Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- pgvector is enabled via migration
- society documents can be embedded and stored
- search returns the most relevant chunks for a query, tenant-scoped
- each corpus kind (HELP, LEDGER, BYLAW, NOTICE, MOM, QUOTE) names its owning table, version or effective date and re-index trigger; kinds without a store are not indexed
- a deleted source, or one covered by an erasure, is removed with its embeddings within 24 hours; a superseded source is removed or flagged as superseded within 24 hours
- HELP articles are platform rows with tenant_id NULL, readable by every society and written only by a platform migration; the RLS policy allows tenant_id IS NULL OR tenant_id = app.tenant_id for reads only

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
