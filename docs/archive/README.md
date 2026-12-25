# Archive — detailed reference docs

These are the **original, detailed engineering docs** for Societix. They are thorough but dense —
written as deep technical reference.

**If you're getting started, don't read these first.** Start with the simplified docs one level up
(`../README.md` → `../01-start-here.md`). Come here only when you're actually building a specific
piece and want the deep detail (exact schemas, algorithms, edge cases).

| Folder / file | What's in it |
|---|---|
| `00`–`06-*.md` | Product overview, architecture, system design, data model, API spec, security, frontend |
| `modules/` | Full specs for the 6 modules |
| `deep-dives/` | The hard internals: ledger, offline gate sync, e-voting, AI copilot |
| `delivery/` | Original delivery/planning docs (phases, estimation, testing, CI/CD) |
| `standards/` | Coding standards, API rules, git workflow, getting-started |
| `adr/` | Architecture Decision Records — *why* each big choice was made |

The simplified docs link into these files wherever you'd want the full detail.

## Historical ID Schemes

These archived documents retain their original identifier schemes:
- **Document numbers:** `SOC-DOC-*` (e.g., `SOC-DOC-00`, `SOC-DOC-M1`–`M6`, `SOC-DOC-DEL-01`–`07`, `SOC-DOC-ADR`, `SOC-DOC-CS`, `SOC-DOC-GS`, `SOC-DOC-GIT`, `SOC-DOC-API`)
- **Functional requirements:** `FR-x.y` (e.g., `FR-1.1`, `FR-4.1`)
- **Legacy story codes:** `F1.x` / `M1.x` (e.g., `F1.1`, `M1.3`)
- **Legacy milestones:** `MS0`, `M0`, `M1A`, `M1B`, `M2A`, etc.

**Canonical IDs:** All active engineering and project management work uses the unified **`SOC-n`** issue identifier scheme defined in the Jira backlog ([`../jira/societix-backlog.csv`](../jira/societix-backlog.csv)) and time plan ([`../05-building-it.md`](../05-building-it.md)).

## Known contradictions with the active docs and code

The archive is still read by people and by agents. Where it disagrees with the active docs or the
code, use the "Current answer" below (PLT-24). Where the answer is not settled, the row names the
ticket that decides it. Do not build from the archive text in those rows.

| Topic | Archive says | Active docs or code say | Current answer | Source of truth |
|---|---|---|---|---|
| Sign-in | OIDC provider, Keycloak-compatible (`02-system-design.md` §1.1, `04-api-specification.md`) | Firebase Authentication | Firebase phone sign-in; the backend validates Firebase ID tokens | `backend/.../platform/security/FirebaseSecurityConfiguration.java`; [`../api/membership-onboarding.md`](../api/membership-onboarding.md) |
| Society in the request | `tenant_id` claim plus a gateway `X-Tenant-Id` header (`02-system-design.md`, `04-api-specification.md`) | `tenantId` claim, no header | The `tenantId` claim, checked against the current approved membership. No tenant header is read. | `MembershipAuthorizationFilter.java`; [`../api/request-tenancy.md`](../api/request-tenancy.md) |
| Missing tenant setting | `current_setting` throws (`adr/0002-postgres-rls-multitenancy.md`) | Zero rows (backlog SOC-13) | Zero rows. Policies use `current_setting('app.tenant_id', true)` and match nothing when it is missing or invalid. | RLS policies in `backend/src/main/resources/db/migration/`; [`../tasks/SOC-13.md`](../tasks/SOC-13.md) |
| Gate system of record | The device's operation log is the source of truth (`deep-dives/dd-02-offline-gate-crdt.md`) | The backend is the central system of record | The backend PostgreSQL database. The gate device queues and syncs. | [`../jira/design/backend-architecture-and-deployment.md`](../jira/design/backend-architecture-and-deployment.md) §1 |
| Gate clocks | Lamport clock (`modules/module-4-gate-infra.md` §4.1) | Hybrid logical clock (`deep-dives/dd-02-offline-gate-crdt.md`) | Operation IDs plus a hybrid logical clock, as in PR #32. Open until PR #32 merges — confirm in SOC-121. | PR #32; [`../delivery/tasks/M4-gate-design.md`](../delivery/tasks/M4-gate-design.md) |
| Posting a resident payment | Dr Bank / Cr Maintenance Income (`modules/module-1-treasury-erp.md` §4) | Dr Bank / Cr Accounts Receivable (`deep-dives/dd-01-double-entry-ledger.md` §3.2) | Cr Accounts Receivable. Income is recognised when the bill is raised; the payment clears the member receivable. This is the planned posting rule (SOC-101, SOC-103); an ADR should record it. | [`../api/billing-journals.md`](../api/billing-journals.md) |
| Day 15 of an unpaid bill | Compounding interest at the state cap (`modules/module-1-treasury-erp.md`) | A late fee (backlog SOC-104, `../04-the-6-modules.md`) | Decided: reminders only send messages; a late fee or interest is a dated rule from the society's bylaws, with no assumed state cap ([`../api/billing.md`](../api/billing.md)). SOC-104 records it as an ADR (FIN-05, PLT-24). | — |
| Zero-touch payment matching | 99.8% (`modules/module-1-treasury-erp.md`) | 95% or more auto-allocated (`../delivery/development-plan.md`) | 95% or more is the pilot exit target, as a hypothesis to measure in SOC-103. | [`../delivery/development-plan.md`](../delivery/development-plan.md) |
| Default copilot model | `claude-sonnet-5-5` (`modules/module-3-ai-copilot.md`, `deep-dives/dd-04-ai-copilot-rag.md`, `standards/getting-started.md`) | Claude Haiku 5.5 on Amazon Bedrock in India (SOC-181) | `in.anthropic.claude-haiku-5-5`, the configured default pending the product owner's choice, with GPT-5.6 Luna (`in.openai.gpt-5.6-luna`) as the fallback; set by configuration, and any use case can name another Bedrock model. The port is `TextGenerator`, not `LlmProvider` | [`../api/copilot-models.md`](../api/copilot-models.md) |
| Embedding size | `vector(1536)` (`03-data-model.md`) | `VECTOR(1024)` (`deep-dives/dd-04-ai-copilot-rag.md`) | `vector(1024)` (V50, SOC-180), with a local hashing embedder until the product owner picks a provider. A provider of another size needs a new migration and a re-index. | [`../api/knowledge-index.md`](../api/knowledge-index.md) |
| Outbox "done" marker | `processed` flag (`adr/0004-kafka-event-driven-cadence.md`; also the wording in active ADR-0008) | `processed_at` timestamp | `processed_at IS NULL` means pending. `failed_at` marks a parked event. | `backend/src/main/resources/db/migration/V4__create_outbox.sql`; `OutboxEventProcessor.java` |
| Container platform | Kubernetes Secrets and pods (`05-security-compliance.md`, `01-architecture.md`) | No self-managed Kubernetes in v1 | Stateless app instances behind managed ingress, with managed PostgreSQL, Redis and secrets. | [`../jira/design/backend-architecture-and-deployment.md`](../jira/design/backend-architecture-and-deployment.md) §3; [`../03-tech-choices.md`](../03-tech-choices.md) |
| Daily job timezone | IST calendar days (`modules/module-1-treasury-erp.md` §8) | Society-local dates ([`../tasks/SOC-23.md`](../tasks/SOC-23.md)) | Each society stores its time zone (default `Asia/Kolkata`) and jobs compute dates through `BusinessCalendar`. The scheduler wakes at 02:00 in `SOCIETIX_JOBS_ZONE`, default `Asia/Kolkata` since SOC-23 (it was `UTC` under SOC-22). | `backend/src/main/resources/application.yml`; [`../api/conventions.md`](../api/conventions.md) §9 |
| Availability | 99.95% (`00-product-overview.md`, `01-architecture.md`) | 99.5% pilot | 99.5% per month, single region, as a hypothesis | [`../standards/nfr.md`](../standards/nfr.md) |
| Migration versions | Timestamps, `V20261027__…` (`standards/git-workflow.md` §6) | Whole numbers from a reservation table | The next free whole number. A timestamp version would block every later whole number. | [`../database-migrations.md`](../database-migrations.md) |
| API conventions | `standards/api-guidelines.md`, `04-api-specification.md` §1 | Shipped code differs | See the active conventions page | [`../api/conventions.md`](../api/conventions.md) |

**Diagrams.** Every diagram in this archive is historical, and each one is labelled so. Several show
tables, services or flows that do not exist. The current diagrams are in
[`../diagrams/`](../diagrams/README.md) (SOC-8).

