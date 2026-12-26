# Societix — Developer Docs

**What this is:** the simple, plain-English guide for the 3 of us building Societix from scratch.
**New here? Read the docs in order, starting with [01-start-here](01-start-here.md).**

Societix is software that helps Indian housing societies (apartment complexes) run themselves —
collecting maintenance money, running online society meetings & votes, managing the security gate,
and keeping resident data private. Think "the operating system for a gated community."

## Read these in order

| # | Doc | What you'll learn | Time |
|---|-----|-------------------|------|
| 1 | [Start Here](01-start-here.md) | What we're building, who it's for, how to run it on your laptop | 10 min |
| 2 | [How It Works](02-how-it-works.md) | The big picture — how the pieces fit together | 10 min |
| 3 | [Tech Choices](03-tech-choices.md) | Every tool we use, what it is, and why we picked it | 15 min |
| 4 | [The 6 Modules](04-the-6-modules.md) | What each part of the product does | 15 min |
| 5 | [Building It](05-building-it.md) | The plan: who does what, in what order, how we work | 15 min |
| 6 | [Glossary](06-glossary.md) | Plain-English meaning of every term and acronym | reference |

## Want to start working right now?

The task list is in **[jira/](jira/README.md)** — import `jira/societix-backlog.csv` into Jira, or
read **[jira/backlog.md](jira/backlog.md)** to see every task with a full description.

## Want Claude to write the code?

**[codegen/](codegen/README.md)** turns the backlog into a code-generation playbook: shared rules
for how Claude builds, plus one ready-to-paste prompt per task. It builds the codebase incrementally
(task-by-task, tests gating each step) — the realistic, trustworthy path, not a one-shot dump.

## Changing the database?

Read **[Database Migrations](database-migrations.md)** — how Flyway applies schema changes on
startup and how to add a new `V<n>__<description>.sql` migration.

## Looking for a diagram?

**[Current diagrams](diagrams/README.md)** show what is built: the context and containers, four
sequences (onboarding and claims sync, payouts, outbox, audit) and an ERD generated from the
migrations. Diagrams under `archive/` are historical.

## Building or calling an API?

- **[Gate operations](api/gate.md)** covers visitors and incident holds. See also the
  [vehicle register](api/vehicles.md), [parking](api/parking.md) and [workers](api/workers.md).
- **[API conventions](api/conventions.md)** — the one active rule set for lists, errors, versions,
  idempotency and dates. Each shipped area has its own page under [`api/`](api/), including the
  [audit log](api/audit-log.md), the [access log](api/access-log.md), the [capability matrix](api/capabilities.md), the [directory and privacy choices](api/directory-and-privacy.md), the [notification inbox](api/notifications.md), the [asset register](api/assets.md), the [report catalogue](api/reports.md), the [copilot model settings](api/copilot-models.md), [copilot answers](api/copilot-answers.md) and the planned
  [billing contract](api/billing.md) with its [worked journals](api/billing-journals.md).
  See also [private files](api/files.md) and [society documents](api/documents.md).
- **[Non-functional requirements](standards/nfr.md)** — accessibility, languages and the measured
  (or still hypothetical) performance and availability targets.
- **[Web-app rules](standards/web-app.md)** — success only from a server response, labelled
  simulated flows, and no personal data in the browser.
- **[Personal-data map](privacy/data-map.md)** — every table and column, why it is kept and what an
  erasure does to it; **[privacy requests](api/privacy-requests.md)** and the
  **[restore drill](privacy/restore-drill.md)** for deletion records.
- **[No ads, no trackers](privacy/no-ads-no-trackers.md)** — the rule, the blocked SDK list and
  the check that runs on every pull request.

## Why did the 2026-12 review change things?

The **[NoBrokerHood comparison register](reviews/nobrokerhood-comparison-changes.md)** lists every
change the review asks of merged and open PRs and upcoming tasks, with the reason, priority and
ticket, plus the do-not-copy rules.

## Looking for deep technical detail?

The original, detailed docs (exact schemas, algorithms, decision records) live in
**[archive/](archive/README.md)**. The simple docs link into them where useful. You don't need them
to get started.

## Completed task notes

- [SOC-1 — repository process](tasks/SOC-1.md)
- [SOC-3 — local development environment](tasks/SOC-3.md)
- [SOC-4 — pull-request CI](tasks/SOC-4.md)
- [SOC-5 — Flyway baseline](tasks/SOC-5.md)
- [DOCS — architecture and SOC brief PDFs](tasks/DOCS-soc-artifact-pdfs.md)
