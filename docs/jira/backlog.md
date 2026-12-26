# Societix — Jira Backlog (readable mirror)
**What this is:** every epic and task for the whole project, mirroring `societix-backlog.csv` exactly (same IDs). Import the CSV into Jira, or read here to plan.
**Totals:** 16 epics · 102 tasks · 322 story points (~1 point ≈ 1 developer-day). The scheduled v1 plan is the original 11 epics · 46 tasks · 135 points; the NoBrokerHood comparison review added 52 unscheduled tasks (176 points, Sprint `Backlog`, label `nbh-review`), SOC-52 added 3 follow-up tasks (SOC-56 to SOC-58, 8 points), and SOC-125 added 1 (SOC-128, 3 points). Reasons for every review change: [`../reviews/nobrokerhood-comparison-changes.md`](../reviews/nobrokerhood-comparison-changes.md).
> Task size target: 1–3 days. A few genuinely bigger items are 5 points and marked **PAIR TASK** where two of us should build together.
> Sprints W1–W8 are 1-week calendar sprints (Mon 9 Nov 2026 – Fri 1 Jan 2027) from the backend time plan in [05-building-it.md](../05-building-it.md); mobile tasks are scheduled for Post-1-Jan.

---

## Epic: Foundations: Project Setup

_Repo, build, local infra, CI skeleton, walking skeleton._

**9 tasks · 18 points**

### SOC-1 — Create the code repository and branch rules

- **Points:** 1  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,setup`

**Description:** Set up the Git repository on GitHub with a protected master branch. Add a README that points to docs/. Configure branch protection so every change goes through a Pull Request with one approval and passing checks. Where to start: create the repo, add .gitignore for Java/Node, enable branch protection in repo settings. Fits in: this is the very first task; everything else branches off it.

**Acceptance criteria:**
- master branch cannot be pushed to directly
- a PR requires 1 approval + green checks before merge
- repo README links to docs/

### SOC-2 — Scaffold the Spring Boot backend as a modular monolith

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,setup`

**Description:** Create the Java 25 + Spring Boot 4.1.2 backend using Maven 3.10.0. Add Spring Modulith 2.1.2 and create empty module packages: treasury, governance, copilot, gate, privacy, migration, platform. One runnable app that starts and serves a /health endpoint. Where to start: Spring Initializr, add WebMVC/Validation/Actuator/Modulith deps. See docs/03-tech-choices.md for why these tools.

**Acceptance criteria:**
- `cd backend && ./mvnw spring-boot:run` starts the app
- GET /actuator/health returns 200
- each module is its own package with a package-info marking the module boundary

### SOC-3 — Local dev environment with Docker Compose

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,setup`

**Description:** Write docker-compose.yml that starts PostgreSQL 18 with pgvector 0.8.7 and Redis 8.2 locally, plus a mock payment provider. Add a sample .env and document the commands in docs/01-start-here.md. No message broker (we use the outbox). Where to start: copy the compose snippet from the archived getting-started doc and trim Kafka.

**Acceptance criteria:**
- docker compose up -d starts Postgres + Redis + payment mock
- app connects to the local DB
- a new dev can go from clone to running app following docs/01-start-here.md

### SOC-4 — Set up the CI pipeline (build + test on every PR)

- **Points:** 2  |  **Priority:** High  |  **Sprint:** W1  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,setup,ci`

**Description:** Add a GitHub Actions workflow that builds the backend, runs tests, and runs static checks on every PR. Add a secret/dependency scan step. Keep it fast. Where to start: a basic Maven verify workflow, then add scans.

**Acceptance criteria:**
- every PR triggers build + test
- a failing test blocks merge
- a secret-scanning step runs

### SOC-5 — Database migrations with Flyway

- **Points:** 1  |  **Priority:** High  |  **Sprint:** W1  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,setup,db`

**Description:** Wire in Flyway so database schema changes are version-controlled SQL scripts applied automatically on startup. Add the first migration (an empty baseline). Document the naming convention (V1__description.sql). Why: so every environment has an identical, reproducible schema.

**Acceptance criteria:**
- Flyway runs migrations on app startup
- a sample V1 migration applies cleanly
- docs explain how to add a new migration

### SOC-6 — Walking skeleton: one feature end-to-end

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W1  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-0,setup`

**Description:** Prove the whole chain works with the thinnest possible slice: an endpoint that creates a dummy invoice, a call to the mock payment provider, and a record of the result in the DB. No real business logic yet. Why: de-risks the architecture before we build real features.

**Acceptance criteria:**
- can create a dummy invoice via API
- mock payment webhook updates its status
- the flow has one integration test

### SOC-7 — Machine-readable API contract (OpenAPI) and drift check

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-1,setup,api,nbh-review`

**Description:** Publish the HTTP API as OpenAPI (springdoc or a maintained docs/api/openapi.yaml) and fail CI when an endpoint is undocumented or a shape changes without the document changing. Generate the endpoint tables in docs/api from it. Why: the review found docs-versus-code drift, and the web and mobile clients need typed contracts. (Review items: PLT-10.)

**Acceptance criteria:**
- the running app or the repo publishes an OpenAPI document that covers every shipped endpoint
- CI fails when an endpoint is added or changed without the contract changing (OpenAPI diff against master)
- the docs/api endpoint tables are generated from, or checked against, the contract

### SOC-8 — Current diagrams and a Flyway-generated ERD

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,docs,diagrams,nbh-review`

**Description:** Create an active docs/diagrams/ set: a context and container view (no broker, Firebase), an ERD generated from the Flyway migrations by a script and split per module, and sequences for onboarding/approval/claims sync, payout maker-checker-execute, outbox dispatch and retry, and audit verification. Commit the HTML source of the rendered PDFs or drop the PDFs. Why: the only ERD shows tables that do not exist. (Review items: PLT-12.)

**Acceptance criteria:**
- docs/diagrams/ holds the context/container view and the four sequences, each naming the shipped tables and endpoints
- an ERD is generated from the migrations by a committed script and regenerating it on master gives no diff
- every archive diagram is labelled historical, and the rendered PDFs can be regenerated from committed sources or are removed

### SOC-9 — Label simulated demo flows

- **Points:** 1  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,web,nbh-review`

**Description:** The root demo page shows success for payment, vote, invitation and AI flows without any API call and keeps lead-form contacts in local storage. Add a visible 'Demo - simulated' label to simulated flows, remove the local lead capture (or send it to a real, consented endpoint), and add the rule 'a success state is shown only from a server response' to the web-app spec. (Review items: PLT-21.)

**Acceptance criteria:**
- every simulated flow in the demo is visibly labelled as simulated
- the demo stores no personal data in local storage
- the web-app spec states that success is shown only from confirmed server state

## Epic: Foundations: Auth & Tenancy

_Login, roles, and keeping each society's data private (RLS)._

**10 tasks · 37 points**

### SOC-10 — Define the Society (tenant) entity and onboarding

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,auth,tenancy`

**Description:** Create the Society entity (one row per apartment complex) and an admin endpoint to onboard a new society. This is the 'tenant' every other table will belong to. Where to start: entity + migration + repository + a simple create endpoint. See docs/02-how-it-works.md ('one program, one database').

**Acceptance criteria:**
- can create a society via an admin endpoint
- society has id, name, address, state (for later law rules)
- stored via a Flyway migration

### SOC-11 — User login with Firebase Phone Auth

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,auth`

**Description:** Let a user sign in with Firebase Phone Authentication. Societix accepts the Firebase ID token directly, verifies it, maps Firebase UID to a Societix user, and adds Societix-managed `userId`, `tenantId`, `roles`, and `authorizationVersion` custom claims after society approval.

**Acceptance criteria:**
- a user can log in and receive a Firebase ID token
- approved user's ID token contains Societix tenantId + roles claims
- expired/invalid tokens are rejected

### SOC-12 — Roles and permissions (RBAC)

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W2  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,auth`

**Description:** Define roles (Platform Admin, Secretary, Treasurer, Committee Member, Owner, Tenant, Guard, Auditor) and enforce them on endpoints. A resident can't hit a treasurer-only endpoint. Where to start: a role enum + method-level security annotations.

**Acceptance criteria:**
- each role is defined
- a treasurer-only endpoint rejects an owner's token (403)
- roles come only from the signed JWT, never request input

### SOC-13 — Data isolation with Row-Level Security (RLS)

- **Points:** 5  |  **Priority:** Highest  |  **Sprint:** W2  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,auth,tenancy,privacy`

**Description:** The big one for privacy. Add a tenant_id column to tenant-owned tables and PostgreSQL RLS policies that filter by the current society, set from the JWT on each request. If code forgets to filter, the DATABASE still hides other societies' rows. Why: a bug here is a privacy breach, so we enforce it at the DB. See docs/02-how-it-works.md.

**Acceptance criteria:**
- a request for society A returns zero rows from society B
- a query with no society set returns zero rows (fail-closed)
- there is an automated test proving cross-society reads are blocked

### SOC-14 — Flat/unit and member master records

- **Points:** 5 (re-estimated for approval and occupancy history)  |  **Priority:** Highest  |  **Sprint:** W2  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,tenancy`

**Description:** Residents submit an existing unit or proposed unit details with their membership request. Secretary approval creates any proposed unit and activates owner/tenant occupancy atomically with membership approval. Secretary lifecycle management follows in a stacked SOC-14 PR. SOC-14 supplies approved unit data to SOC-101; SOC-101 owns billing rates and vacant-unit eligibility. Merged in PRs #33-#36. Known limits (one society per identity, one active occupancy per membership, ownership conflated with residence, free-text wing) are follow-ups SOC-15, SOC-16, SOC-17 and SOC-18.

**Acceptance criteria:**
- resident requests identify an existing active/vacant unit or propose a unit and record OWNER/TENANT occupancy
- Secretary approval atomically creates proposed units and active occupancy with the membership; rejection creates neither
- Secretary can list/update units, vacate occupied units, and deactivate only unoccupied units; history remains available
- unit labels are unique within a society; carpet area is optional, positive when supplied, and stored as NUMERIC
- forced, fail-closed RLS and a cross-society integration test cover unit, application, and occupancy tables

### SOC-15 — Membership in more than one society

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,auth,tenancy,nbh-review`

**Description:** Today one identity can hold only one active society membership (V9 unique index) and custom claims carry one tenantId. Allow one person to belong to several societies: swap the index to (tenant_id, identity_id), keep the Firebase token society-agnostic (or a memberships claim map) and add a server-validated society selection. Do this before production data exists. Follow-up of SOC-11. (Review items: RES-01.)

**Acceptance criteria:**
- one identity can hold an approved membership in two societies; the second application no longer returns 409
- POST /api/v1/session/society selects a society that MembershipAuthorizationFilter validates against the current approved membership and authorizationVersion; an unselected or unapproved society is denied
- GET /api/v1/me/memberships lists each society with its roles and unit links
- a two-society integration test switches society, loses access to one unit and keeps its original bills; cross-tenant isolation still holds
- docs/api/membership-onboarding.md and docs/api/request-tenancy.md describe choosing a society

### SOC-16 — Member display name and optional email

- **Points:** 2  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,tenancy,nbh-review`

**Description:** Neither identity_account nor society_membership has a name, so a Secretary approves a phone number. Add society_membership.display_name (required, backfilled), an optional encrypted email and name-verification fields; collect the name in the membership request; return it with the unit label in pending and managed membership responses. Follow-up of SOC-14. (Review items: RES-02.)

**Acceptance criteria:**
- a membership request must carry a display name of at most 120 characters
- pending and managed membership responses include the display name and unit label
- email is optional, stored encrypted and never logged
- existing rows are backfilled and the column is NOT NULL after the migration

### SOC-17 — Separate unit ownership, residence and membership

- **Points:** 5  |  **Priority:** Highest  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,tenancy,nbh-review`

**Description:** unit_occupancy allows one active occupancy per membership, conflates owning and living, and vacating a unit suspends its owners. Add dated unit_ownership with shares, widen occupancy relationships (OWNER_RESIDENT, TENANT, FAMILY, CARETAKER), key active occupancy by (tenant, unit, membership), and make vacating end residence only. SOC-101 billing, SOC-161/162 voting and SOC-19 authorization depend on it. Follow-up of SOC-14. (Review items: RES-03.)

**Acceptance criteria:**
- an owner can hold two units in one society; a unit can have co-owners whose active shares sum to at most 10000 basis points
- vacating a unit ends residence only; ownership and membership remain, and a tenant is suspended only when no other active relationship exists
- GET /api/v1/units/{id}/owners, GET /api/v1/units/{id}/residents and POST /api/v1/units/{id}/household-members (pending FAMILY membership) work and are tenant-isolated
- move dates are calendar dates (DATE), and existing occupancy rows are migrated without loss
- docs/api/units.md and docs/tasks/SOC-14.md describe the new model

### SOC-18 — Blocks/wings in unit identity, and unit billing attributes

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,tenancy,nbh-review`

**Description:** Unit labels are unique per society while the wing is free text, so two towers cannot both have flat 101 and imports cannot reconcile. Add society_block and society_unit.block_id with UNIQUE NULLS NOT DISTINCT (tenant_id, block_id, unit_label), keep a label history for bills, and add the attributes billing formulas read (unit type, super built-up area, bedrooms, intercom extension, billing address, utility meters). Follow-up of SOC-14. (Review items: RES-08, RES-09.)

**Acceptance criteria:**
- two blocks can each hold a unit labelled 101; a villa society with no blocks still works
- GET/POST /api/v1/blocks and GET /api/v1/blocks/{id}/units work and are tenant-isolated
- a renamed unit keeps its earlier label in unit_label_history so issued bills keep the printed label
- unit_type, super_builtup_area_sqft, bedrooms, intercom_extension, billing_address and unit_meter are stored, and docs name which SOC-101 formula reads each
- a block has a kind (TOWER, WING, BLOCK, PHASE) and a sort_order used in lists

### SOC-19 — Unit-scoped object authorization

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,auth,privacy,nbh-review`

**Description:** Authorization is role plus tenant only; nothing says an owner may read B-1204's dues but not B-1205's. Add a UnitAccessPolicy in platform that resolves (membership, unit, purpose) from dated ownership and residence rows, call it from every /me/units/{unitId}/... endpoint, return 404 for units the caller cannot see, and document the matrix in docs/api/authorization.md. Follow-up of SOC-12. (Review items: PLT-02.)

**Acceptance criteria:**
- UnitAccessPolicy answers VIEW_DUES, PAY, APPROVE_VISITOR, RAISE_TICKET, BOOK and VOTE from dated ownership and residence
- a unit the caller cannot see returns 404, not 403
- a reusable UnitScopeIT fixture covers owner, tenant, ex-tenant after end date, co-owner, unrelated resident and guard
- docs/api/authorization.md documents the purpose x relationship matrix

## Epic: Foundations: Outbox & Jobs

_The outbox table + background jobs that power automatic behaviour._

**6 tasks · 15 points**

### SOC-20 — Create the outbox table and event model

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W1  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,events`

**Description:** Add the 'outbox' table: a simple list of 'things that happened' (event type, payload, tenant, created time, processed flag). Producers insert a row in the SAME database save as their change. Why: reliable automatic behaviour with no Kafka. See docs/02-how-it-works.md ('the outbox').

**Acceptance criteria:**
- outbox table exists via migration
- a helper lets any module write an event inside its transaction
- events carry the society id

### SOC-21 — Background job that drains the outbox

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** W2  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,events`

**Description:** Add a background job that runs every few seconds, reads unprocessed outbox rows, and calls the matching handler, then marks them processed. Guard it so only one app instance runs it at a time (ShedLock). Why: this is what makes 'automatic' happen. Handlers must be safe to run twice (idempotent).

**Acceptance criteria:**
- unprocessed events are dispatched within seconds
- only one instance processes at a time
- a handler running twice has the same effect as once

### SOC-22 — Scheduled jobs for time-based automation

- **Points:** 2  |  **Priority:** High  |  **Sprint:** W2  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,events`

**Description:** Add a scheduling mechanism for 'do X after N days' needs (defaulter reminders, 30-day data purge). A daily job queries rows that are now due. Where to start: a simple @Scheduled job + a query-due-rows pattern reused by M1 and M5.

**Acceptance criteria:**
- a scheduled job can find rows due today
- the mechanism is reusable by Treasury and Privacy
- runs once per schedule even with multiple instances

### SOC-23 — Society timezone, business date and tenant job-run ledger

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,events,jobs,nbh-review`

**Description:** The daily job runs at 02:00 in a zone that defaults to UTC, society has no timezone, and recurring jobs have no per-tenant deduplication. Add society.timezone (default Asia/Kolkata), a BusinessCalendar with today(tenant) and holidays, and job_run(tenant_id, job_kind, occurrence_key, ...) that every recurring job claims first. SOC-101/104 due dates and SLA timers depend on it. Follow-up of SOC-22. (Review items: PLT-07.)

**Acceptance criteria:**
- society has a NOT NULL IANA timezone defaulting to Asia/Kolkata
- BusinessCalendar.today(tenant) returns the society-local date and is used for due-date computation
- job_run has UNIQUE (tenant_id, job_kind, occurrence_key) with lease, attempt and terminal status; a retried or concurrent run claims an occurrence once
- docs state that dates are society-local LocalDate and instants are UTC, and SOC-22.md and the archive agree

### SOC-24 — Event type registry: no event without a consumer

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** Backlog  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,events,nbh-review`

**Description:** OutboxEventProcessor throws for an event type with no handler, so treasury.payout.* events on master (and 13 new types in PR #39) retry until parked. Add an EventTypeRegistry where each type declares schema version, owner module and consumers, or an explicit AUDIT_ONLY marker the processor acknowledges. Follow-up of SOC-20/21. (Review items: PLT-08.)

**Acceptance criteria:**
- every emitted event type is registered with its owner and consumers or AUDIT_ONLY
- a unit test fails when code emits an unregistered type or the registry and docs/api/events.md differ
- treasury.payout.requested, .approved and .executed are AUDIT_ONLY until SOC-111 adds consumers and are no longer parked; treasury.payout.submitted is never AUDIT_ONLY (it is the hand-off to the payment aggregator) and keeps retrying, then is parked, until SOC-111 adds its handler
- platform.membership.claims.sync is documented in docs/api/events.md

### SOC-25 — Asynchronous report runs with expiring downloads

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,reports,privacy,nbh-review`

**Description:** Reports are synchronous today and large ledgers will time out; exports are the main path for personal data to leave. Add report_run with immutable parameters and as-of time, POST /api/v1/report-runs (202, Idempotency-Key), status, and a download that rechecks roles and returns a 5-minute grant. Neutralise spreadsheet formulas and stamp every export with society, as-of time and requester. (Review items: RPT-01.)

**Acceptance criteria:**
- POST /api/v1/report-runs returns 202 with a status link; repeating with the same Idempotency-Key returns the same run
- GET /api/v1/report-runs/{id}/download rechecks the caller's role and returns a short-lived grant; every download is logged
- CSV cells starting with =, +, - or @ are prefixed so spreadsheets do not evaluate them
- every export carries a header row with society name, as-of time and requester; expired files are purged

## Epic: Foundations: Notifications

_Sending in-app / WhatsApp / SMS messages, with fallback._

**4 tasks · 10 points**

### SOC-30 — Notification service with channel adapters

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W2  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,notify`

**Description:** A service that sends a message to a resident via an outbox event. Support in-app delivery and a WhatsApp Cloud API adapter behind a channel interface. The WhatsApp adapter resolves an approved resident's encrypted contact through the SOC-11 identity and society-membership records in the active tenant, sends only an approved configured template, and treats provider failures as retryable. Missing configuration, unavailable contacts, and provider errors fail visibly and remain eligible for outbox retry/parking. Keep credentials in secret configuration and never log recipient or message content.

**Acceptance criteria:**
- a module can request 'notify resident X'
- in-app delivery works and is idempotent
- configured WhatsApp delivery decrypts the resident phone through SOC-11 within the society boundary and sends the configured approved template; missing configuration, an unapproved/non-resident membership, or provider failure is visible to the outbox retry/parking path
- WhatsApp request construction uses the event ID for delivery correlation and tests verify provider errors and that credentials, recipient, and message content are not logged
- sending is triggered by an outbox event (decoupled)

### SOC-31 — Channel fallback and delivery logging

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** W3  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,notify`

**Description:** If the preferred channel fails, escalate (in-app -> WhatsApp -> SMS). Log what was delivered and when (needed for legal proof of meeting notices later). Keep it idempotent so one event = one message.

**Acceptance criteria:**
- a failed channel escalates to the next
- delivery attempts are logged
- the same event never sends two duplicate messages

**Provider follow-up (PR #41):** Twilio supplies opt-in SMS and WhatsApp for the trial.
India domestic SMS rollout still requires DLT registration of the business and sender ID,
gateway support for alphanumeric sender IDs, approved matching templates, and handset verification.

### SOC-32 — Resident notification inbox with read state

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,notify,nbh-review`

**Description:** resident_notification is written for every in-app notification, but it has no read column and no GET endpoint, so residents cannot see their inbox. Add read_at (column-level UPDATE grant), a deep link (resource type and id, not a URL) and the inbox endpoints. Follow-up of SOC-30. (Review items: PLT-05.)

**Acceptance criteria:**
- GET /api/v1/me/notifications?cursor&unread=true returns only the caller's notifications in keyset pages
- GET /api/v1/me/notifications/unread-count, POST /api/v1/me/notifications/{id}/read and POST /api/v1/me/notifications/read-all work and are idempotent
- the runtime role may update only read_at; a resident cannot read or mark another resident's notification

### SOC-33 — Message classes, quiet hours, digest and a READ delivery state

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,notify,nbh-review`

**Description:** Notifications have no message class or quiet hours, and a WhatsApp or SMS read callback is stored as DELIVERED (master behaviour carried by PR #38 and PR #41). Add message_class to notification.requested, defer non-urgent sends in society quiet hours, batch COMMUNITY messages into a daily digest unless the member opts in, and, if GOV-02 is accepted (proposed, not decided yet), record READ as its own state with explicit precedence for late callbacks. Follow-up of SOC-31. (Review items: PLT-15, GOV-02.)

**Acceptance criteria:**
- notification.requested carries message_class EMERGENCY, ACTION_REQUIRED, TRANSACTIONAL or COMMUNITY
- non-urgent sends wait for the end of society quiet hours (default 22:00-07:00); EMERGENCY is never delayed
- if GOV-02 is accepted, a READ callback is stored as READ with read_at; state precedence is READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN and a late lower-precedence callback never overwrites a higher state
- docs/api/events.md documents the class x channel matrix
- a failed callback after SENT is stored as FAILED and starts the fallback; after ACCEPTED it does the same, and it never replaces DELIVERED or READ
- if GOV-02 is accepted, the V14 status check on notification_delivery_attempt, which does not allow READ, is extended in a new migration

## Epic: Foundations: Audit & Monitoring

_Tamper-proof audit log + basic health/metrics._

**5 tasks · 10 points**

### SOC-40 — Append-only, tamper-evident audit log

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W3  |  **Assignee:** Ayush  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,audit,privacy`

**Description:** A write-once audit table recording sensitive actions (money moves, votes, data deletions). Rows can't be edited or deleted; each links to the previous via a hash so tampering is detectable. Auditors read it. Why: trust + legal. See glossary (audit / hash-chain).

**Acceptance criteria:**
- sensitive actions write an audit row
- UPDATE/DELETE on the table is rejected
- the hash chain can be verified end-to-end

### SOC-41 — Health checks and basic metrics

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** W2  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-0,observability`

**Description:** Expose health and basic metrics via Spring Boot Actuator and structured logging. Enough to see if the app is up and spot errors. Full dashboards (Grafana) come later. Why: we need visibility without heavy tooling now.

**Acceptance criteria:**
- /actuator/health and basic metrics are exposed
- logs are structured (not plain text) and contain no personal data
- an error is visible in logs/metrics

### SOC-42 — Audit-log queries by business record

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,audit,nbh-review`

**Description:** GET /api/v1/audit-log only pages by position; an auditor cannot ask who changed one bill. Add indexed resourceType, resourceId, actorMembershipId, from and to filters. Bill history (joining audit and ledger reversals) follows with SOC-101. Follow-up of SOC-40. (Review items: FIN-20.)

**Acceptance criteria:**
- GET /api/v1/audit-log accepts resourceType, resourceId, actorMembershipId, from and to, all indexed
- filters never widen the caller's tenant scope and keep the existing page limit
- docs/api/audit-log.md documents the filters

### SOC-43 — Readiness probe and configuration contract

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,observability,nbh-review`

**Description:** /health and /actuator/health report overall health only. There is no readiness group, and Firebase, notification providers and outbox lag are not covered. The metrics access rule shares the society-creation switch. Add a readiness group (migrations applied, Redis, Firebase Admin, notification providers with a visible UNAVAILABLE state, outbox lag), separate the metrics flag, and document every flag in docs/standards/configuration.md. Follow-up of SOC-41. (Review items: PLT-17.)

**Acceptance criteria:**
- /actuator/health/readiness reports DOWN when migrations, Redis or Firebase Admin are not ready and reports provider UNAVAILABLE states
- metrics access has its own flag, independent of societix.security.society-creation-enabled (SOCIETIX_SOCIETY_CREATION_ENABLED)
- docs/standards/configuration.md lists every configuration flag with default and effect

### SOC-44 — Tenant-qualified foreign-key check

- **Points:** 1  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,tenancy,db,nbh-review`

**Description:** A single-column foreign key between two tenant tables lets a bug link tenant A's row to tenant B's row without error; RLS stops reads, not that link. Add a test that queries pg_constraint and fails on single-column foreign keys between RLS tables, with an allow-list for global tables (identity_account, society). The rule is documented in docs/database-migrations.md. Follow-up of SOC-13. (Review items: PLT-23.)

**Acceptance criteria:**
- a test fails when a tenant table references another tenant table without tenant_id in the key
- the allow-list names only global tables
- existing violations on master are listed and fixed by new migrations or explicitly allow-listed with a reason

## Epic: Foundations: Platform Services

_Shared API conventions, object authorization helpers, files, settings and dashboards used by every module._

**9 tasks · 23 points**

### SOC-50 — Align the code with the API conventions

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,api,nbh-review`

**Description:** docs/api/conventions.md is now the single active conventions document. Bring shipped endpoints to its Target rules: no bare-array lists, one error catalogue with traceId, expectedVersion on state changes, Idempotency-Key replay returning the original status, and a recorded decision on unknown JSON fields. (Review items: PLT-01.)

**Acceptance criteria:**
- audit log and membership lists return {items, nextCursor} (or the capped offset shape), never a bare array
- problem responses carry SOC-<status>-<SLUG> codes from one catalogue and a traceId
- a replayed create with the same Idempotency-Key returns the original status and body (the payout replay no longer returns 201 twice with different meaning)
- unknown JSON fields are rejected (or the decision to ignore them is recorded in conventions.md) and covered by a contract test
- every state-changing command takes expectedVersion and returns 409 on a stale version

### SOC-51 — Capability matrix, facility-manager and accountant roles

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,auth,nbh-review`

**Description:** Many societies employ a facility manager and an outsourced accountant (inferred); today they would have to be made Secretary or Treasurer, which breaks maker-checker. Add FACILITY_MANAGER (helpdesk, amenities, assets, gate oversight; no finance) and ACCOUNTANT (finance maker only; never approves), generate docs/api/capabilities.md from the @PreAuthorize annotations in a test, and add GET /api/v1/me/capabilities. (Review items: PLT-03.)

**Acceptance criteria:**
- FACILITY_MANAGER and ACCOUNTANT exist; an ACCOUNTANT can draft but never approve a money command
- docs/api/capabilities.md is generated by a test from the annotations and the test fails when it drifts
- GET /api/v1/me/capabilities returns action keys the client uses to hide unavailable actions

### SOC-52 — Private file and attachment service

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,files,privacy,nbh-review`

**Description:** There is no file storage, yet bill PDFs, ticket photos, documents and bylaws, receipt proofs, report exports, move documents and original import files (SOC-200, SOC-201) all need it, and PR #39 stores a contract document as free text. Add stored_file metadata (purpose, owner record, declared and sniffed type, sha256, status, retention class), object storage keyed by opaque id, signed upload intents, downloads only through the owning resource as 5-minute grants, an allow-list of content types with a malware scan, and a retention purge recorded in the audit log. Decided 2026-12-23 (ADR-0010): storage is a vendor-neutral interface with a local-disk adapter (cloud adapter: SOC-56); the scan checks the real content type only, with no antivirus engine yet (SOC-57); retention defaults are 7 days, 1 year, 8 years or until removed by retention class, unconfirmed by counsel (SOC-58). (Review items: PLT-04.)

**Acceptance criteria:**
- POST /api/v1/uploads returns a signed upload URL and fileId; POST /api/v1/uploads/{fileId}/complete moves it to SCANNING then AVAILABLE or REJECTED
- files are downloadable only through their owning resource after an authorization check, as a grant that expires in 5 minutes
- object keys are opaque ids, never file names; content types are allow-listed
- a retention job deletes expired files and writes an audit entry; cross-tenant access is denied in an integration test
- each file has a purpose (TICKET_PHOTO, DOCUMENT, CONTRACT, BILL_PDF, RECEIPT_PROOF, REPORT_EXPORT, MOVE_DOCUMENT), starts PENDING_UPLOAD, carries a retention class and delete_after, and an upload over the purpose's size limit is refused

### SOC-53 — Per-society settings registry

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Platform  |  **Labels:** `phase-1,settings,nbh-review`

**Description:** All configuration is global; billing cadence, gate retention, quiet hours and amenity rules need per-society values. Add society_setting with a typed registry in code (key, schema, default, allowed range, role allowed to change), audited changes and versions pinned by dependent records. (Review items: PLT-06.)

**Acceptance criteria:**
- GET /api/v1/society/settings and PUT /api/v1/society/settings/{key} {value, expectedVersion} work and are tenant-isolated
- a value outside the registry's schema or range is rejected with 400 SOC-400-VALIDATION
- every change writes an audit entry and increments the version

### SOC-54 — Every Location header resolves

- **Points:** 1  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Platform  |  **Labels:** `phase-1,api,nbh-review`

**Description:** POST /api/v1/societies returns a Location with no matching GET. Add GET /api/v1/societies/{id} (platform admin, or a member of that society) and a MockMvc test that follows every 201 Location header. The payout detail GET is delivered by SOC-111. (Review items: PLT-09.)

**Acceptance criteria:**
- GET /api/v1/societies/{id} works for a platform admin and for a member of that society and returns 404 otherwise
- a generic test follows the Location of every 201 response and fails when it does not resolve

### SOC-55 — Committee dashboard summary

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,reports,nbh-review`

**Description:** The committee needs one landing summary with an as-of time. Add GET /api/v1/dashboard/summary returning role-filtered counts (pending approvals by kind, open tickets by priority, dues collected this month, arrears, visitors inside now), each with asOf. (Review items: RPT-03.)

**Acceptance criteria:**
- GET /api/v1/dashboard/summary returns only the counts the caller's roles may see
- every figure carries an asOf timestamp
- the summary is computed from Societix's own data, with no third-party analytics

### SOC-56 — Cloud object storage adapter for private files

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,files,privacy`

**Description:** SOC-52 keeps file bytes on a local disk behind the ObjectStorage interface (decided 2026-12-23, ADR-0010), which suits development and one backend node only. Once hosting is chosen, add an adapter for the chosen provider's object storage with provider-signed upload and download links, server-side encryption and private buckets, select it with societix.files.storage, and move existing objects. No caller of StoredFiles changes. (Follow-up of SOC-52.)

**Acceptance criteria:**
- a second ObjectStorage adapter passes the same contract tests as the local adapter (upload link, download link, size, open, delete)
- upload and download links are signed by the provider, expire in 15 and 5 minutes, and enforce the content type and size given at upload start
- buckets are private, encrypted at rest, and reachable only with the backend's credentials; no credential is committed
- existing objects are copied from the local folder and verified by sha256 before the switch
- backups of the storage follow the retention rule: a deleted file is gone from backups within a stated period

### SOC-57 — Antivirus engine for uploaded files

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,files,privacy,security`

**Description:** SOC-52's first scanner only checks that a file's bytes are the declared, allow-listed type (decided 2026-12-23, ADR-0010). It does not detect malware inside a valid PDF, image or spreadsheet. Plug an antivirus engine in behind the FileScanner interface, move the scan out of the complete request into a job so a slow scan cannot time out, and rescan nothing that is already AVAILABLE. Choose the engine first. (Follow-up of SOC-52.)

**Acceptance criteria:**
- an engine implementation of FileScanner rejects the EICAR test file with rejection reason MALWARE and still applies the content-type check
- POST /api/v1/uploads/{fileId}/complete returns SCANNING at once and a job moves the file to AVAILABLE or REJECTED; a repeated or concurrent run scans a file once
- if the engine is unreachable the file stays SCANNING and is retried; it never becomes AVAILABLE unscanned
- readiness reports the engine's state, and docs/api/files.md no longer says there is no antivirus

### SOC-58 — Confirm file retention periods and add per-society retention

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,files,privacy`

**Description:** SOC-52 ships Societix default retention periods without legal confirmation (decided 2026-12-23, ADR-0010): report exports 7 days, ticket photos and move documents 1 year, bills, receipt proofs and contracts 8 years, society documents until removed, unowned files 24 hours. Have counsel confirm or correct each period against the DPDP Act and the accounting and society record-keeping rules, record the result in docs/api/files.md and the data map (SOC-143), and let a society shorten the operational period through the settings registry (SOC-53), never lengthen it. (Follow-up of SOC-52.)

**Acceptance criteria:**
- each retention class has a confirmed period with its legal basis recorded in docs/api/files.md, and ADR-0010 is updated
- a changed period applies to files attached after the change; files already attached keep or shorten their delete_after as counsel directs, by a migration
- a society setting can shorten the OPERATIONAL period within an allowed range and cannot lengthen it; FINANCIAL and PERMANENT cannot be changed by a society
- an incident or legal hold can stop a file's deletion and is recorded in the audit log

## Epic: Residents & Units

_Household lifecycle on top of the unit register: move-in and move-out requests and ownership transfers._

**2 tasks · 8 points**

### SOC-60 — Move-in and move-out requests with document checklists

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,tenancy,nbh-review`

**Description:** A move is implicit today: membership approval creates occupancy and vacating ends it, with no request, documents, dues check or date. Tenant turnover is the main source of resident churn (inferred). Add versioned move requirements by movement and audience, and move requests that pass document verification, a dues-clearance step and scheduling before completion atomically starts or ends occupancy. Completion can create a material gate pass and book the service lift once those exist. (Review items: RES-05.)

**Acceptance criteria:**
- GET /api/v1/move-requirements?movement&appliesTo lists the current requirement version
- POST /api/v1/move-requests, POST /api/v1/move-requests/{id}/decision (expectedVersion) and POST /api/v1/move-requests/{id}/complete work and are tenant-isolated
- a move-out cannot complete while the unit has uncleared dues unless a committee member records an override with a reason
- completion starts or ends occupancy in the same transaction; a cancelled move leaves access unchanged
- move documents are stored through the private file service, never in lists

### SOC-61 — Ownership transfer as a dated event

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Platform  |  **Labels:** `phase-2,tenancy,nbh-review`

**Description:** Changing an owner today means suspending one membership and approving another with no link between them, so the old owner's arrears could silently move to the buyer. Add an ownership-transfer command that ends the old unit_ownership rows, starts new ones on the effective date, keeps earlier invoices on the old payer, and is recorded in the audit chain. (Review items: RES-06.)

**Acceptance criteria:**
- POST /api/v1/units/{id}/ownership-transfers {fromMembershipIds, toMembershipIds, shares, effectiveOn, deedReference, documentIds} ends and starts ownership on the effective date
- invoices issued before the effective date stay with the old liable payer
- the transfer writes an audit entry and is tenant-isolated

## Epic: M1 Treasury (Money)

_Billing, auto payment collection, defaulter chasing, ledger._

**16 tasks · 72 points**

### SOC-100 — Chart of accounts and double-entry ledger tables

- **Points:** 8 (part 1: 3, merged; part 2: 5)  |  **Priority:** Highest  |  **Sprint:** W3 (part 2: W4–W6)  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury`

**Description:** Create the accounting foundation: account types and a ledger where every transaction records matching debits and credits (so books always balance). Include the statutory fund accounts (sinking/repair/reserve/maintenance). See docs/04-the-6-modules.md#m1 and the archived ledger deep-dive. Part 2 adds accounting periods: MONTHLY by default, ANNUAL (April-March), or MANUAL; generated at onboarding and kept ahead by a daily job; OPEN -> CLOSING -> CLOSED with maker-checker, a restricted reopen, and financial-year close. Spec: docs/delivery/tasks/SOC-100-accounting-periods.md. Review deltas for part 2: seal journals so balanced lines cannot be appended to an old transaction, add period read endpoints, and let SOC-200 add earlier financial years before the first period (decided 2026-12-15: full transaction history is imported; plan in docs/delivery/tasks/SOC-200-history-import.md). Manual vouchers are SOC-109.

**Acceptance criteria:**
- ledger tables exist via migration
- a posting must have equal debits and credits or it is rejected
- the standard fund accounts are seeded
- (part 2) onboarding creates the current financial year's periods (12 monthly or 1 annual) and a daily job keeps the next period created; existing societies are backfilled
- (part 2) periods never overlap or leave gaps, and a MONTHLY/ANNUAL switch affects future financial years only
- (part 2) postings need an OPEN period (CLOSING accepts adjustments only) or fail with 409
- (part 2) close, reopen, financial-year close and manual periods are maker-checker, audited, and tenant-isolated
- (part 2) a ledger line cannot be appended to a transaction committed earlier (journal sealing)
- (part 2) GET /api/v1/accounting-periods?status&from&to and GET /api/v1/accounting-periods/{id} work for treasurer, secretary and auditor
- (part 2) the schema lets SOC-200's import path add earlier financial years' periods before a society's first period, without gaps or overlaps; part 2 builds no separate endpoint for loading balances
- (part 2) a society's first manual period must start on 1 April of its financial year, or it is refused with 409 (decided 2026-12-16; PR #43)
- (part 2) a financial year closes only when its periods cover it without a break from 1 April to 31 March (decided 2026-12-16; PR #44)

### SOC-101 — Multi-formula billing engine

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** W3  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury`

**Description:** Depends on SOC-14 approved unit and occupancy records. Configure a society's base maintenance plan and rates for flat-rate or carpet-area billing. Metered water is a later add-on. The society billing policy determines whether vacant units are charged. Review deltas: model bill heads, versioned charge rules, bill series and bill runs that are previewed before posting; freeze the liable payer and a unit snapshot on each invoice (dated unit_payer, default the primary owner); carry GST fields from day one; ship cancellation and credit/debit notes as reversals with the first bill; render the bill document at posting; expose resident dues and invoices. Contract: docs/api/billing.md. Re-estimate before starting: the review sizes this scope XL and suggests splitting heads/rules, runs/posting and the invoice document.

**Acceptance criteria:**
- can generate invoices for eligible approved units in a society according to its vacant-unit billing policy
- supports flat-rate and per-sq-ft at minimum
- billing type, rate, and vacant-unit eligibility are configurable per society
- raising an invoice writes a billing.invoice.raised event
- bill heads carry income and receivable accounts, GST applicability, SAC code and an interest-bearing flag; charge rules are versioned with validity dates (bases include flat, carpet or super area, unit type and allotted parking slot)
- a bill run is previewed before posting (rows, totals, warnings for units without a payer or area); posting is 202, idempotent, unique per (run, unit) and posts one balanced journal per invoice in an OPEN period
- each invoice freezes its liable membership (from a dated unit_payer, default the primary owner) and a unit snapshot; later occupancy changes never retarget it
- invoice lines carry CGST/SGST/IGST components and a dated tax_rule; GSTIN and threshold policy are society settings
- an invoice with nothing allocated can be cancelled by a full reversal; credit and debit notes post linked balanced journals and need a second approver above a society threshold
- the bill PDF is rendered at posting, stored immutably with its SHA-256 and served as a short-lived grant
- a resident sees their unit's dues and invoices with the basis of each line (GET /api/v1/me/units/{unitId}/dues, GET /api/v1/me/units/{unitId}/invoices/{invoiceId})
- the receivable-posting rule (an invoice debits the unit's receivable and a receipt credits it) is recorded as an ADR (PLT-24)
- a run whose invoice cannot post becomes PARTIALLY_POSTED with each failed unit and reason listed, and can be retried or have its unposted rest cancelled
- GET and PUT /api/v1/units/{unitId}/payer set a dated payer (an owner of the unit or the secretary; an owner may delegate to a current tenant) and are audited; with no payer set, the first-named owner on the SOC-17 ownership record is liable
- every receivable (1200) line carries its unit_id, added in a new migration (V23 or later), so a unit's statement is built from the ledger
- GET /api/v1/billing/invoices/{id}/history (committee roles, auditor) returns the invoice's audit-chain entries joined with its ledger reversals and notes (FIN-20)

### SOC-102 — Give each flat a payment number (VAN / UPI VPA)

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** W3  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,payments`

**Description:** Integrate the payment provider to assign each flat a unique virtual account number and UPI address, so incoming money is auto-identified. Use the mock provider locally. See glossary (VAN/UPI VPA). Pairs with SOC-103. Review delta: settlement uses the single bank-account master (with a linked ASSET ledger account and a purpose) that PR #39 starts for signatories, so the books, the signatory list and settlement name the same account.

**Acceptance criteria:**
- each flat gets a unique VAN and UPI VPA
- the mapping flat<->VAN is stored
- works against the mock provider locally
- the settlement account is a bank_account row linked to its own ledger account; the full account number is encrypted and readable only by the payment adapter

### SOC-103 — Zero-touch payment matching (PAIR TASK)

- **Points:** 5  |  **Priority:** Highest  |  **Sprint:** W4  |  **Assignee:** Aditya, Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,payments`

**Description:** The headline feature. When the payment provider sends a 'money received' webhook, match it to the flat by its VAN/VPA, mark the invoice paid, and post it to the ledger - all automatically, no manual matching. Build this as a PAIR (Dev A + Dev B); it's the trickiest money path. Must be idempotent (a repeated webhook doesn't double-post). Review delta: the webhook path posts through the general receipt and allocation model of SOC-107, so there is one money-in model; the unmatched queue is the suspense account of SOC-108. 'Zero-touch' is the happy path, with an exception queue for cheques, transfers, bounces, disputes and unmatched money.

**Acceptance criteria:**
- a settlement webhook marks the right invoice paid and posts to the ledger
- a duplicate webhook causes no second posting
- a payment matching no invoice goes to an 'unmatched' queue, never lost
- a settlement webhook creates a receipt and allocations through the SOC-107 model, keyed by the provider event id
- an unmatched payment is credited to the suspense account and appears in the unmatched list
- a resident statement of account shows invoices, receipts, notes, interest and waivers with a running balance (GET /api/v1/me/units/{unitId}/statement)

### SOC-104 — Defaulter reminder cadence (Day +1 to +30)

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W5  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury`

**Description:** Automatic chasing of unpaid bills with reminder messages only: day 1 gentle in-app/WhatsApp nudge, day 10 SMS/call, day 15 a firmer reminder, day 30 a formal notice document. Late fees and interest are not part of the cadence: they are posted by the dated billing rules in docs/api/billing.md, from the society's bylaw settings, and no statutory cap is assumed. Stops instantly when they pay. Uses the scheduled jobs (SOC-22) and notifications (SOC-30). Review deltas: the cadence becomes a reminder_rule table seeded with the day +1/+10/+15/+30 defaults; interest and late fees are dated interest rules sourced from the society's registered bylaws (Societix assumes no state cap), with waivers (maker != checker), disputes that pause reminders, and deferments. Each step is claimed once in job_run and respects quiet hours.

**Acceptance criteria:**
- an unpaid invoice triggers the reminder defined for each configured step (seeded +1/+10/+15/+30), claimed once per (invoice, step) in job_run
- paying mid-cadence cancels remaining reminders
- each stage change writes an event and is audited
- interest and late fees follow a dated interest_rule (method, rate, grace days, cap, rounding, bylaw reference) and post as their own invoice line or debit note
- GET /api/v1/billing/arrears?asOf returns principal, interest, late fee, advance, oldest due date and ageing bucket per unit
- a waiver needs an approver different from the requester; an open dispute or deferment stops reminders for that invoice
- non-urgent reminders respect society quiet hours
- the late-fee and interest rule (a dated bylaw rule, no assumed statutory cap) is recorded as an ADR (PLT-24)
- a dispute ends by POST /api/v1/billing/disputes/{id}/resolve (UPHELD or REJECTED) or the resident's withdraw, and reminders then resume; a waiver can be rejected by the checker or withdrawn by the requester

### SOC-105 — Financial statements (trial balance, P&L, balance sheet)

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W3  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury`

**Description:** Generate the standard financial reports from the ledger automatically. Where to start: aggregation queries over the ledger; a report endpoint per statement. See the archived ledger deep-dive for the exact math. Later follow-up after SOC-100 part 2: statements by accounting period (provisional until the period is CLOSED).

**Acceptance criteria:**
- trial balance always balances (debits = credits)
- P&L and balance sheet generate for a date range
- reports are read-only and tenant-scoped

### SOC-106 — Maker-checker vendor payouts with tax tracking

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W3  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury`

**Description:** Pay vendors safely: one user requests a payout, a different user approves it before it executes. Track TDS (tax withheld) and GST input credit. See glossary (maker-checker, TDS/GST). Execution posts into the OPEN accounting period that contains the payout date and returns 409 otherwise; periods exist in production once SOC-100 part 2 lands.

**Acceptance criteria:**
- a payout needs a different approver than the requester
- TDS and GST are recorded on the payout
- an unapproved payout cannot execute

### SOC-107 — General receipts: manual entry, claims, allocation, advances, bounces

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,payments,nbh-review`

**Description:** Collection is designed only for virtual accounts. Many members will still pay by cheque, cash or bank transfer to the society account (inferred). Add one money-in model: receipt, receipt_allocation and a per-unit advance, a resident payment claim the treasurer accepts or rejects, and a bounce that reverses with a linked journal. SOC-103's webhook posts through the same path. (Review items: FIN-03.)

**Acceptance criteria:**
- POST /api/v1/billing/receipts (Idempotency-Key) records a receipt; without explicit allocations it pays the oldest dues first per society policy and puts any remainder in the unit's advance
- a Rs 1,200 receipt against Rs 1,000 dues posts Dr bank 1,200 / Cr receivable 1,000 / Cr advances 200 (docs/api/billing-journals.md)
- POST /api/v1/billing/receipts/{id}/bounce writes a reversal journal, re-opens the invoices and can raise a bounce-charge invoice
- POST /api/v1/me/units/{unitId}/payment-claims and POST /api/v1/billing/payment-claims/{id}/decision work; an accepted claim creates exactly one receipt
- allocation locks receipt and invoices in a stable order; concurrent allocation never over-allocates
- a CASH receipt debits 1100 Cash in hand; an unused advance is refunded by POST /api/v1/billing/units/{unitId}/advance-refunds after a different checker approves (Dr advances / Cr bank)

### SOC-108 — Bank-statement reconciliation and suspense account

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,payments,nbh-review`

**Description:** SOC-103 promises an unmatched queue without a contract, and there is no bank-statement import. Auditors ask for a bank reconciliation statement (inferred). Add statement imports and lines, reconciliation matches and an UNMATCHED_RECEIPTS suspense liability, with an allocation path from suspense to a unit. (Review items: FIN-04.)

**Acceptance criteria:**
- POST /api/v1/bank-statements uploads a statement and returns 202; re-importing the same lines creates no duplicates
- GET /api/v1/bank-statements/{id}/lines?status=UNMATCHED and POST /api/v1/reconciliation-matches work
- money with no match sits in the suspense account and POST /api/v1/billing/suspense/{lineId}/allocate moves it to a unit
- a bank reconciliation statement for a period can be produced

### SOC-109 — Manual vouchers with types, series and maker-checker

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,nbh-review`

**Description:** Ledger postings come only from code paths. Bank charges, interest received, petty cash and year-end entries need a manual path, and auditors expect voucher numbers (inferred). Add voucher_type and voucher_number to ledger transactions and a draft-then-approve voucher flow under the period rules. Follow-up of SOC-100. (Review items: FIN-08.)

**Acceptance criteria:**
- POST /api/v1/ledger/vouchers creates a DRAFT; POST /api/v1/ledger/vouchers/{id}/approve by a different user posts it
- voucher numbers are unique per (tenant, type, financial year)
- a voucher can never be deleted; it is corrected by a reversing voucher
- posting follows the SOC-100 part 2 period rules
- a voucher can carry attachmentIds from the private file service (SOC-52), checked to belong to the same society

### SOC-110 — Statutory report pack and fiscal-year statements

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,reports,nbh-review`

**Description:** Only trial balance, P&L and balance sheet exist. Add, in order: member statement of account, general ledger with running balance, cash and bank book, receivables ageing, receipt and bill registers, TDS payable by section and PAN, GST output and input summary, and day book. Rename the user-facing P&L to Income & Expenditure (keep the path), add a fiscal-year trial balance with opening and closing per account, and comparative columns. Follow-up of SOC-105. (Review items: FIN-09, RPT-05.)

**Acceptance criteria:**
- each listed report is available, read-only and tenant-scoped, with roles recorded in docs/api/reports.md
- GET /api/v1/ledger/trial-balance?financialYear=2026-27 returns openingBalanceMinor and closingBalanceMinor per account with balanced and asOf
- balance sheet and income & expenditure show previous-year comparatives
- large ranges run as asynchronous report runs (SOC-25)

### SOC-111 — Finish the payout lifecycle

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,payments,nbh-review`

**Description:** Payouts are merged but cannot complete: their events have no consumer, there is no way to reject, cancel or record a failure, and a checker cannot list payouts awaiting approval. Add REJECTED, CANCELLED, FAILED and RETURNED with reversal journals, list and detail GETs, a provider inbox keyed by (provider, merchant_ref, event_id), and a reconciliation case for a provider success in a closed period. Follow-up of SOC-106. (Review items: FIN-11.)

**Acceptance criteria:**
- GET /api/v1/payouts?status&cursor and GET /api/v1/payouts/{id} (with action history) work for treasurer, committee and auditor
- a checker can reject with a reason; a maker can cancel before approval; FAILED and RETURNED post reversal journals
- provider callbacks are stored once per (provider, merchant_ref, event_id) and replays are no-ops
- a provider success for a payout in a closed period opens a reconciliation case instead of failing
- treasury.payout.submitted has a consumer (never AUDIT_ONLY) and parked or SUBMITTED payouts are replayed to it; every other treasury.payout.* event has a consumer or the AUDIT_ONLY marker; docs/api/payouts.md and events.md are updated

### SOC-112 — Vendor master with approved bank revisions

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-1,m1,treasury,vendors,nbh-review`

**Description:** Payouts identify a vendor by free text, and PR #39 adds contracts keyed by the same free text. Changing a vendor's bank account is the classic payment-fraud vector. Add vendor (legal name, GSTIN, encrypted PAN, default TDS section, status, payable account) and vendor_bank_revision with maker-checker, and move payouts and contracts to vendor_id plus a bank-revision snapshot at approval. If PR #39 merges first, this ticket also moves vendor_contract to vendor_id and a stored-file id. (Review items: VEN-01, VEN-05.)

**Acceptance criteria:**
- GET/POST /api/v1/vendors, PATCH /api/v1/vendors/{id} (expectedVersion) and POST /api/v1/vendors/{id}/deactivate work and are tenant-isolated
- a bank revision needs approval by a different user; a payout approved before a bank change must be re-approved
- vendor_payout (and vendor_contract, if PR #39 has merged) carry vendor_id and vendor_bank_revision_id; legacy vendor_reference is kept as a display column and backfilled
- contracts link to payouts by vendor_id and date range, not by string equality
- POST /api/v1/vendors/{id}/bank-revisions proposes a bank account and POST /api/v1/vendors/{id}/bank-revisions/{rid}/approve approves it (a different user); vendors store msme_udyam, GSTIN and an encrypted PAN
- if PR #39 has merged, vendor_contract gains renewal_reminder_on, and a job claims one renewal reminder per contract and date in job_run (VEN-05)

### SOC-113 — Vendor bills and payment against bills

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-2,m1,treasury,vendors,nbh-review`

**Description:** A payout is a standalone amount with no underlying bill, partial payment or advance. Add vendor_bill (unique per vendor invoice number) whose approval posts expense, input tax, TDS payable and vendor payable, and payout_allocation so payouts settle bills. (Review items: VEN-02.)

**Acceptance criteria:**
- POST /api/v1/vendor-bills and POST /api/v1/vendor-bills/{id}/approve work; a duplicate vendor invoice number is rejected
- approval posts a balanced accrual journal; a payout against bills debits vendor payable and credits bank
- GET /api/v1/vendors/{id}/outstanding and the vendor ageing report work
- docs/api/payouts.md shows payouts referencing bills

### SOC-114 — Reusable approval chains and an approvals inbox

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Treasury  |  **Labels:** `phase-2,m1,approvals,nbh-review`

**Description:** Approvals are hard-coded per workflow. Add versioned approval policies with levels, thresholds and required approvals; pin the policy version on each approval round; reject stale decisions; and give committee members one inbox of everything waiting for them. Migrate SOC-106 payouts to it first with the same default behaviour. (Review items: VEN-03.)

**Acceptance criteria:**
- approval_policy, approval_level, approval_round and approval_decision exist; the maker can never approve
- an amount above a policy threshold adds a level; a changed subject reopens approval
- GET /api/v1/approvals/inbox lists pending items for the caller across modules
- POST /api/v1/approvals/{roundId}/decisions with a stale expectedVersion returns 409
- SOC-106 payouts run through the engine with unchanged default behaviour

### SOC-115 — Purchase requests, quotations and purchase orders

- **Points:** 8  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Treasury  |  **Labels:** `phase-2,m1,procurement,nbh-review`

**Description:** SOC-183 promises AI tender comparison but no quotation record exists, and capex from the sinking fund needs documented competitive quotes (inferred). Add purchase requests with lines, quotations per vendor, and purchase orders with HSN/SAC and GST lines, approved through SOC-114. Write docs/api/procurement.md with the state diagram before building. Estimated XL: split before starting. (Review items: VEN-04.)

**Acceptance criteria:**
- purchase_request, quotation and purchase_order (with lines) exist with revisions; approvers and commercial terms freeze at submission
- a rejected request returns to draft as a new revision; cancellation is guarded
- a receipt cannot exceed the remaining ordered quantity without a separate approval
- SOC-183 can read structured quotation rows for a request
- docs/api/procurement.md holds the state diagram

## Epic: M4 Gate (Visitors, offline)

_Offline visitor logging, QR passes, number-plate reading._

**8 tasks · 27 points**

**B2 follow-up (deferred).** SOC-120, SOC-121 and SOC-122 share one physical Android tablet run when
the reference device is available. Record offline check-in and restart, reconnect sync, and p95 timing
in the corresponding task files. [ADR-0009](../adr/0009-physical-tablet-acceptance-for-offline-gate.md)
allows PR #32 to merge while B2 is pending. Complete and review the run before deploying the gate app
to a real society.

### SOC-120 — Gate app shell with local on-device storage

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** Post-1-Jan  |  **Assignee:** Ayush  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate,mobile`

**Description:** Create the React Native gate tablet app that stores visitor records in a small on-device database first (works with no internet). See docs/04-the-6-modules.md#m4. Pairs with SOC-121 for sync. Review delta: name entrances (entry_point) and record guard shifts on a shared device, with re-authentication at handover, so two gates can be reconciled.

**Acceptance criteria:**
- the app runs on a tablet and stores a check-in locally
- works with the network switched off
- local records persist across app restarts
- each gate device belongs to a named entry point, and a guard shift (device, guard, start, end) is recorded with re-authentication at handover

### SOC-121 — Offline sync with conflict-free merge (CRDT)

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Post-1-Jan  |  **Assignee:** Ayush  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate,mobile`

**Description:** When the internet returns, the tablet syncs local changes up and server changes down, merging deterministically (operation IDs, HLC, cursor). The server ingest is idempotent. Read M4 gate design first (PR #32 sync protocol); the archived offline-gate deep-dive gives algorithm background only where they do not differ; most of this task is wiring the sync layer. Review delta: document the shipped push/pull protocol (device key binding, cursor paging, accepted and rejected arrays) and a two-gate conflict as sequence diagrams. Review delta (2026-12-20): a check-in whose personal data expired on the tablet before its first upload is still pushed, in a redacted form the server accepts as non-personal history.

**Acceptance criteria:**
- after a long offline period, all local check-ins reach the server with zero loss, including check-ins whose personal data expired on the tablet before their first upload, which arrive without personal fields
- a push that mixes an expired, redacted check-in with normal ones accepts all of them; a redacted check-in never fails the batch, and the server neither asks the current occupants to approve it nor notifies them
- a redacted replay of an operation the server already accepted with its name counts as the same operation: nothing is duplicated, and no name is restored or kept past the window
- re-syncing the same records doesn't duplicate them
- a merge conflict resolves deterministically
- the sync protocol and a two-gate conflict are documented as sequence diagrams next to the gate API

### SOC-122 — Visitor check-in and resident approval

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W3  |  **Assignee:** Ayush  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate`

**Description:** Core gate flow: guard logs a visitor, resident gets a notification to approve/deny. Must complete the local check-in in under 1.5 seconds even offline. Review deltas: a visit belongs to a unit (done in PR #32) and needs states, an exit and expiry; visitors carry a category and an entry mode; a society gate policy defines what happens when nobody answers (never silent permission); deliveries can be left at the gate without a prompt.

**Acceptance criteria:**
- guard can log a visitor with p95 under 1.5 s from scan to on-screen decision on the local path, on the reference device with N passes cached (docs/standards/nfr.md)
- resident receives an approve/deny notification when online
- visitor record is stored and later synced
- a visit moves through INVITED, ARRIVED, AWAITING_HOST, ADMITTED, DENIED, TIMED_OUT, EXPIRED, REVOKED and EXITED; POST /api/v1/gate/visits/{id}/exit records the exit
- every visit has a category (GUEST, DELIVERY, CAB, SERVICE_PROVIDER, DAILY_HELP, STAFF, CONTRACTOR, OTHER) and an entry mode; GUARD_OVERRIDE needs a reason code
- an unanswered approval follows the society gate_policy (DENY, ESCALATE_TO_COMMITTEE_ON_DUTY or GUARD_DECIDES_WITH_REASON); no response never becomes permission and the final actor is recorded
- committee can list visits by unit, state and date (GET /api/v1/gate/visits?unitId&state&from&to&cursor)
- tests cover an interrupted sync, a duplicated device event, a shift change, clock skew and host do-not-disturb
- a unit's delivery preference (ASK, LEAVE_AT_GATE, ALLOW_TO_DOOR) skips the prompt, and parcels left at the gate have a handover log
- a resident lists their unit's visits at GET /api/v1/me/visits?cursor ({items, nextCursor}); GET /api/v1/gate/visits is the committee list and never the resident one; each visit records its inviter and, when made from a pass, the pass

### SOC-123 — Pre-approved visitor QR passes

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Post-1-Jan  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate,mobile`

**Description:** Residents pre-approve a guest in their app and get a QR code; the guard scans it for instant entry. Where to start: QR generation in the resident app + scan+validate in the gate app. Review delta: a pass is a resource scoped to a unit and a time window, carried as a short signed token the offline tablet verifies with a society key it pulled earlier; offline double scans are resolved on sync by max_entries and losing scans are flagged.

**Acceptance criteria:**
- a resident can create a time-limited guest QR
- the guard app validates a scanned QR
- an expired/invalid QR is rejected
- visitor_pass has unit, issuer, category, validity window, max_entries, entries_used and revocation; POST /api/v1/visitor-passes (201, Idempotency-Key), POST /api/v1/visitor-passes/{id}/revoke and GET /api/v1/me/visitor-passes work
- the tablet verifies a pass offline from a signed token (pass id, unit, window, key id)
- two offline scans beyond max_entries are both recorded and the losing scan is flagged for review on sync

### SOC-124 — Multilingual gate UI + number-plate reading (ANPR)

- **Points:** 3  |  **Priority:** Low  |  **Sprint:** Post-1-Jan  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate,mobile`

**Description:** Localise the guard UI into the major Indian languages and add automatic vehicle number-plate reading for known vehicles. ANPR can use a third-party library/service. Where to start: i18n framework + an ANPR adapter interface. Review deltas: ANPR goes through a vendor-neutral adapter that records vehicle access events and matches against the SOC-126 vehicle register; a low-confidence read becomes a manual-review visit, never an automatic opening. Languages follow docs/standards/nfr.md (English, Hindi and the pilot state's language), which resolves the 8-versus-3 contradiction.

**Acceptance criteria:**
- guard UI is available in the language set defined in docs/standards/nfr.md (English, Hindi and the pilot state's language)
- a known vehicle plate is recognised and logged
- an unknown plate falls back to manual entry
- vehicle_access_event (source ANPR/RFID/FASTAG/MANUAL, hashed raw plate, matched vehicle, confidence, vendor event id) is unique per (tenant, source, vendor event id)
- a low-confidence match creates a manual-review visit and never opens a barrier automatically

### SOC-125 — Workers: society staff and household help

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-2,m4,gate,nbh-review`

**Description:** Daily help is the highest-frequency gate traffic in Indian societies (inferred), but the only notion of staff is a SECURITY_GUARD membership. Add worker (society staff, daily help, vendor staff), dated worker_assignment to units or employers, and worker_credential (passcode hash and validity). Check-in by staff passcode creates a DAILY_HELP visit for each assigned unit and an arrival notification, not an approval prompt. A worker serving homes in two societies keeps cross-society phone numbers private. Delivered as a backend only; the tablet screen, sync and offline acceptance are SOC-128. (Review items: GATE-05.)

**Acceptance criteria:**
- a resident adds their own help (pending approval); the committee adds society staff
- removing one assignment keeps the worker's other assignments
- a STAFF_PASSCODE check-in creates one DAILY_HELP visit per assigned unit and notifies residents of arrival
- worker phone numbers are encrypted and never shown across societies
- attendance is derived from gate entries and exits; no biometric data is captured

### SOC-126 — Vehicle register

- **Points:** 3  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-1,m4,gate,parking,nbh-review`

**Description:** SOC-124 (recognise a known plate) and SOC-201 (import residents and vehicles) both assume a vehicle table that does not exist. Add vehicle per unit with a normalised registration number unique while active, vehicle_tag (RFID, FASTag, sticker) with issue and return dates, and resident and committee endpoints. Registration numbers are personal data: mask them in guard and visitor lists, and keep visitor vehicle numbers under the 30-day rule. (Review items: PRK-01.)

**Acceptance criteria:**
- GET/POST /api/v1/units/{id}/vehicles, GET /api/v1/me/vehicles and DELETE (soft retire) work and are tenant-isolated
- an active registration number is unique per society after normalisation
- guard and visitor lists show masked registration numbers
- SOC-124 and SOC-201 can match and import against this table
- a vehicle has a kind (TWO_WHEELER, FOUR_WHEELER, EV_FOUR_WHEELER, OTHER), the same values SOC-101's PER_ALLOTTED_SLOT basis and SOC-127 slots use, and tags (RFID, FASTAG, STICKER) are stored as hashes with issue and return dates

### SOC-127 — Parking areas, slots and dated allotments

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Gate  |  **Labels:** `phase-2,m4,parking,nbh-review`

**Description:** Parking disputes are common and history matters. Add parking areas (resident or visitor), slots unique per area label, and dated allotments to units with an exclusion constraint against overlap; retire rather than delete. Publish docs/api/parking.md with the allotment state diagram and an ER fragment. (Review items: PRK-02, PRK-05.)

**Acceptance criteria:**
- two overlapping allotments of one slot are rejected by the database
- POST /api/v1/parking-areas/{id}/slots:bulk creates slots from a prefix and number range
- retiring an area or slot with an active allotment returns 409
- docs/api/parking.md holds the ACTIVE -> RELEASED diagram and the area -> slot -> allotment -> unit/vehicle fragment

### SOC-128 — Worker passcode entry on the gate tablet, with sync and offline acceptance

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Gate  |  **Labels:** `phase-2,m4,gate,mobile`

**Description:** SOC-125 delivered worker passcode entry as a backend only: the passcode is checked by the server, the visits it creates are written without check-in operations so they never reach the tablet sync feed, and the gate app has no passcode screen. The gate design (docs/delivery/tasks/M4-gate-design.md, GATE-05) has a tablet decide a staff passcode locally, including offline. Add the passcode screen to the gate app, write worker visits through gate operations so they sync, and let a tablet accept a passcode offline from a synced, revocable credential list that never holds a passcode in the clear. GATE-05 is complete only when this is done. (Follow-up of SOC-125.)

**Acceptance criteria:**
- a guard enters a worker passcode on the tablet and sees the worker's name and kind, online and offline
- an offline entry syncs later as one arrival per worker, with the same visits and arrival notices as an online entry
- a deactivated worker or a replaced passcode stops being accepted offline after the tablet's next sync, and the limit on wrong passcodes holds offline
- worker visits and their expiry appear in the tablet sync feed, and docs/api/workers.md no longer lists the tablet limits

## Epic: M5 Privacy Shield

_No ads, 30-day auto-delete of visitor data, resident consent._

**5 tasks · 16 points**

### SOC-140 — CI check: no ads or third-party trackers

- **Points:** 2  |  **Priority:** Highest  |  **Sprint:** W2  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Privacy  |  **Labels:** `phase-0,m5,privacy,ci`

**Description:** Add an automated check in the build pipeline that fails if any ad/tracking SDK appears in the apps. This enforces our zero-ads promise forever. Why: brand + DPDP law. See docs/04-the-6-modules.md#m5. Review delta: the check also enforces the no-advertising and no-cross-selling rule for transactional and governance flows.

**Acceptance criteria:**
- a known tracker dependency makes the build fail
- the check runs on every PR
- the allowed/blocked list is documented
- the documented blocked list covers ad, tracking and marketing SDKs, and the docs state the no-ads, no-cross-selling rule

### SOC-141 — 30-day automatic deletion of visitor data

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W4  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Privacy  |  **Labels:** `phase-1,m5,privacy`

**Description:** Visitor photos and phone numbers must be hard-deleted 30 days after the visit. Driven by the scheduled jobs. The deletion itself is audited (so we can prove it happened). See glossary (DPDP). Review deltas: define what the deletion keeps. At visit end + 30 days delete name, phone, photo, vehicle number and free-text notes; if no end is recorded within 24 hours of arrival (proposed default), the daily job closes the visit and the 30 days count from arrival; keep unit, category, entry point, times, decision actor and device event ids as non-personal history. A society may choose a shorter window, never longer. Each purge run is recorded in the audit chain, and a restore replays purge records before going live. The gate tablet's copies follow the same window: PR #32 keeps visitor names in the tablet's encrypted SQLite operation log, including check-ins pulled from other devices. They expire on the tablet even while it is offline, and a reconnect never restores a purged name. A check-in that expires before its first accepted upload is not deleted: it is uploaded without personal fields and kept as non-personal history.

**Acceptance criteria:**
- visitor personal data (name, phone, photo, vehicle number, notes) is deleted 30 days after the visit ends (or after arrival, when no end is recorded), or sooner if the society chose a shorter window
- deletion covers primary data (and is documented for backups)
- each deletion writes an audit entry
- the retention table (deleted vs kept fields) is in the task doc and docs/api/gate.md
- a society setting can shorten but never lengthen the window; an incident hold is recorded explicitly
- a restore re-applies purge records before the system goes live
- a visit with no recorded end is closed by the daily job 24 hours after arrival (proposed default; the team can change it), and its personal data is deleted no later than 30 days after arrival
- the gate tablet removes the personal fields of every locally stored operation (including check-ins pulled from other devices) whose visit is past the society's retention window, using the device clock and the last server time, even while offline; an operation the server has accepted, or one pulled from the server, may be deleted whole, but one the server has not yet accepted is never deleted: it keeps its non-personal fields, is marked as expired and stays queued for upload; a test runs with the network disabled
- a check-in that expires before its first accepted upload reaches the server exactly once, without personal fields, under its original operation ID and HLC (sync contract in SOC-121)
- on reconnect the server never sends personal fields for a visit past retention, so a pull cannot restore a purged name; pulled operations carry personal fields only while within the window
- the server purge covers gate_operation.visitor_name (PR #32, V18)

### SOC-142 — Resident consent and directory masking

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W4  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Privacy  |  **Labels:** `phase-1,m5,privacy`

**Description:** Let residents choose who can see their details (e.g. hide phone number) without losing access to security features. Store granular consent. Where to start: a consent model + applying masking in the directory API. Review deltas: the admin member list returns every verified phone in clear; mask phones by default, add a purpose-limited reveal that writes an access-log row, page the list with filters, and add a resident directory that applies the consent choices. Exports need a separate permission and carry a watermark.

**Acceptance criteria:**
- a resident can hide their phone number from the directory
- masking doesn't break their gate/visitor access
- consent choices are stored and auditable
- GET /api/v1/memberships returns phoneMasked by default, pages with limit and cursor, and filters by status, role, unit and text
- POST /api/v1/memberships/{id}/phone-reveal {purpose} returns the full number and writes an access-log row
- GET /api/v1/directory for residents applies each member's consent choices
- an export of member data needs a separate export permission and carries a watermark naming the requester and the time (RES-07)

### SOC-143 — DPDP data-principal rights service and data map

- **Points:** 5  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Privacy  |  **Labels:** `phase-1,m5,privacy,nbh-review`

**Description:** M5 promises consent, purge and masking, but no access, correction, erasure, grievance or nomination workflow exists. Write docs/privacy/data-map.md (every table and column with personal-data class, purpose, lawful basis, retention class, erasable or retained), add data_rights_request with due dates, run erasure as a job that tombstones personal fields and cascades to files and embeddings, and record deletion records that a restore must re-apply. Access and erasure also cover retained import data (SOC-200, SOC-201): the original export files and the unmapped records. The DPDP Rules were notified in November 2025 with phased commencement (inferred); counsel must confirm dates and duties. (Review items: PLT-13.)

**Acceptance criteria:**
- docs/privacy/data-map.md covers every migration's tables and columns
- POST /api/v1/me/privacy/requests and GET /api/v1/privacy/requests (grievance officer) work with due dates
- an erasure tombstones personal fields, removes files and embeddings, keeps statutory accounting records, and writes a deletion record
- a restore drill re-applies deletion records before the system goes live
- the grievance contact is published in-app
- access and erasure requests cover retained import data: a person's fields are removed from retained records, and the original export is replaced by a redacted copy or deleted

### SOC-144 — Access log for reveals, exports and downloads

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Privacy  |  **Labels:** `phase-1,m5,privacy,audit,nbh-review`

**Description:** The audit log records mutations only, yet GET /api/v1/memberships returns every verified phone in clear. Add an append-only access_log (phone reveal, export, download, copilot query, directory search, read of retained import data) separate from the mutation chain, optionally checkpointed daily into audit_log, and an auditor read endpoint. (Review items: PLT-14.)

**Acceptance criteria:**
- phone reveals, exports, downloads, copilot queries and directory searches each write one access_log row with purpose and trace id
- access_log rejects UPDATE and DELETE
- GET /api/v1/access-log?cursor is readable by AUDITOR only
- a daily checkpoint hash is written to the audit chain

## Epic: M2 Governance & e-AGM

_Meeting notices, live quorum, secret verifiable voting._

**10 tasks · 27 points**

### SOC-160 — AGM meeting notices with proof of delivery

- **Points:** 2  |  **Priority:** High  |  **Sprint:** W6  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance`

**Description:** Create and send the legally-required meeting notices the right number of days in advance, and record proof they were delivered (via the notification service). See docs/04-the-6-modules.md#m2. Review delta (proposed; GOV-02 is not decided yet): record READ separately from DELIVERED so statutory proof can show both delivery to the registered channel and reading; the proof endpoint reports delivered_at, read_at and channel per recipient. General notices are SOC-166.

**Acceptance criteria:**
- a notice can be scheduled with the required notice period
- delivery is recorded as proof
- residents receive it on their preferred channel
- if GOV-02 is accepted: a read callback is stored as READ with read_at, never folded into DELIVERED, and the proof shows delivered_at and read_at per recipient

### SOC-161 — Live quorum engine

- **Points:** 3  |  **Priority:** High  |  **Sprint:** W6  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance`

**Description:** During a meeting, track attendance and voting weight live (owners vs validated proxies) against the legal threshold, so the committee knows when voting can start. State laws set the weights. See glossary (quorum/proxy). Review delta: the electorate comes from dated unit ownership (SOC-17) on a record date, frozen in a voter roll when the notice is issued; proxies are validated authorisations per unit.

**Acceptance criteria:**
- attendance updates the quorum count live
- owners and proxies are weighted correctly
- the UI shows 'quorum met' when the threshold is reached
- a voter_roll per meeting is frozen when the notice is issued, from unit ownership valid on the record date
- proxies are proxy_authorisation rows per unit with a validating actor and document (dropped on 2026-12-25: Kanha chose Shree's plan, where the Secretary's voter pool decides who takes part and no proxy records are kept; see docs/tasks/SOC-161.md)

### SOC-162 — Secret, verifiable e-voting (PAIR TASK)

- **Points:** 5  |  **Priority:** High  |  **Sprint:** W7  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance`

**Description:** The hardest governance piece: online ballots that are secret (no member, committee member or auditor sees how you voted) yet verifiable (the count can be proven correct and not tampered with). Build as a PAIR. Uses a commit-reveal scheme + the hash-chained audit log - see the archived e-voting deep-dive. Don't start this in a phase's last sprint. Review delta: eligibility comes from the frozen voter roll (unit ownership), not from roles.

**Acceptance criteria:**
- an eligible owner casts exactly one weighted vote per unit
- the tally is verifiable without revealing individual votes to members, the committee or auditors (accepted for this release, 2026-12-27: the server sees the choice as it is cast, and someone with full database access can match a ballot to its voter)
- duplicate or ineligible votes are rejected and logged
- eligibility is checked against the frozen voter roll, never against roles

### SOC-163 — Capex voting linked to live fund balances

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** W7  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance`

**Description:** When voting on spending from a fund, show the live balance from the Treasury ledger (not a stale copy) so owners vote with real numbers. Depends on M1 ledger (SOC-100). Review note: a budget-versus-actual view (FIN-10, parked) and procurement quotations (SOC-115) can later feed capex resolutions; this task uses the live fund balance only.

**Acceptance criteria:**
- a spending resolution shows the current fund balance from the ledger
- the balance is live, not cached stale
- the resolution result is recorded and audited

### SOC-164 — Committee handover pack

- **Points:** 2  |  **Priority:** Low  |  **Sprint:** W8  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance`

**Description:** When a committee changes, produce a pack transferring records, vendor contracts, bank signatory info, and open items to the incoming committee. Where to start: a report that bundles the relevant records. Review deltas for PR #39 before merge: move tickets to a helpdesk module (SOC-220), key vendor contracts by vendor_id with a stored-file id (SOC-112, SOC-52), use tenant-qualified foreign keys, register the new event types (SOC-24), link bank accounts to the ledger (FIN-12), and add post titles (SOC-169).

**Acceptance criteria:**
- an outgoing committee can generate a handover pack
- it includes contracts, signatories, and open tickets
- access transfers to the incoming committee
- foreign keys between tenant tables include tenant_id
- every new event type is registered with a consumer or as audit-only

### SOC-165 — Society document repository

- **Points:** 3  |  **Priority:** Highest  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance,nbh-review`

**Description:** SOC-180 indexes bylaws and the archived copilot design has a bylaw-conflict advisor, but there is nowhere to upload a bylaw. Add folders with visibility (all members, owners, committee, auditor) and versioned documents (bylaw, registration, audit report, minutes, contract, policy) with effective_from so the copilot can cite the version in force. Members have a right to inspect society records (inferred). (Review items: GOV-04.)

**Acceptance criteria:**
- GET/POST /api/v1/documents and POST /api/v1/documents/{id}/versions work and are tenant-isolated
- GET /api/v1/documents/{id}/download returns a short-lived grant and is logged
- folder visibility is enforced for every role
- a bylaw carries effective_from and superseded_by, and publishing or superseding emits an event SOC-180 consumes

### SOC-166 — General notices and circulars

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance,nbh-review`

**Description:** A notice exists only as an AGM meeting notice, one per meeting. Circulars are the most frequent committee task (inferred). Introduce one notice model (CIRCULAR, MEETING_NOTICE, MINUTES, EMERGENCY) with drafts, audience frozen at publication, expiry, corrections, attachments and per-recipient read state; SOC-160's meeting notice becomes the MEETING_NOTICE kind with its append-only and proof guarantees kept. Follow-up of SOC-160. (Review items: GOV-01.)

**Acceptance criteria:**
- POST /api/v1/notices, POST /api/v1/notices/{id}/publish {expectedVersion} and POST /api/v1/notices/{id}/corrections work
- the audience is frozen at publication and recipients are written in the same transaction as the outbox events
- GET /api/v1/me/notices and POST /api/v1/me/notices/{id}/read work; GET /api/v1/notices/{id}/recipients?read=false lists unread recipients
- the body is Markdown rendered with an allow-list, never raw HTML

### SOC-167 — Non-binding polls

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance,nbh-review`

**Description:** Committees run many small opinion checks, and the SOC-162 machinery is wrong for them. Add polls with options, audience, one response per member or unit, open and close times and result visibility, each labelled non-binding in the API and UI. (Review items: GOV-05.)

**Acceptance criteria:**
- POST /api/v1/polls, POST /api/v1/polls/{id}/responses and GET /api/v1/polls/{id}/results work
- a second response by the same respondent key is rejected
- every poll is labelled non-binding and can never be used as a resolution
- results_visibility is LIVE, AFTER_CLOSE or COMMITTEE_ONLY, and one_response_per is MEMBER or UNIT

### SOC-168 — Minutes as versioned records

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance,nbh-review`

**Description:** SOC-183 drafts minutes 'editable before saving', but there is nowhere to save them. Add minutes per meeting with revisions and DRAFT, CIRCULATED and CONFIRMED states; circulate through the notice model and freeze a PDF in the document repository on confirmation. (Review items: GOV-07.)

**Acceptance criteria:**
- minutes are stored per meeting with revisions
- confirmation at a later meeting freezes the text and stores a PDF in the document repository
- an AI draft from SOC-183 lands as a DRAFT revision that a person edits and approves

### SOC-169 — Committee posts, delegation and public roster

- **Points:** 2  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Governance  |  **Labels:** `phase-2,m2,governance,nbh-review`

**Description:** PR #39 adds committee terms and seats with SECRETARY, TREASURER and COMMITTEE_MEMBER roles, but no post titles such as Chairman or Joint Secretary and no leave cover. Add post_title separate from the access role, a dated delegation for leave cover, and a member-readable roster. Do it in PR #39 if possible; otherwise this ticket carries it. Follow-up of SOC-164. (Review items: GOV-03.)

**Acceptance criteria:**
- a seat carries a free-text post title separate from its access role
- a dated delegation grants a role for a period with a reason and is audited
- GET /api/v1/committee returns current seats to all members

## Epic: M3 AI Copilot

_Plain-English Q&A, auto minutes, bylaw & tender help._

**4 tasks · 14 points**

### SOC-180 — Set up pgvector and the knowledge index

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W5  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Copilot  |  **Labels:** `phase-2,m3,copilot,ai`

**Description:** Enable the pgvector extension and build the index of searchable society knowledge (bylaws, state-law rules, ledger summaries) as embeddings. This is what the AI searches. See docs/04-the-6-modules.md#m3 and glossary (RAG/embedding). Review deltas: index a HELP corpus of Societix-authored how-to articles first; list each corpus kind with its owning table, version or effective date and re-index trigger; remove deleted sources (and those under an erasure) within 24 hours and remove or flag superseded ones, and cascade DPDP erasure to embeddings. BYLAW needs the document repository (SOC-165).

**Acceptance criteria:**
- pgvector is enabled via migration
- society documents can be embedded and stored
- search returns the most relevant chunks for a query, tenant-scoped
- each corpus kind (HELP, LEDGER, BYLAW, NOTICE, MOM, QUOTE) names its owning table, version or effective date and re-index trigger; kinds without a store are not indexed
- a deleted source, or one covered by an erasure, is removed with its embeddings within 24 hours; a superseded source is removed or flagged as superseded within 24 hours
- HELP articles are platform rows with tenant_id NULL, readable by every society and written only by a platform migration; the RLS policy allows tenant_id IS NULL OR tenant_id = app.tenant_id for reads only

### SOC-181 — Natural-language financial Q&A (RAG)

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** W5  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Copilot  |  **Labels:** `phase-2,m3,copilot,ai`

**Description:** Let a committee member ask plain-English questions and get grounded answers with citations, built on retrieval (find relevant data) + generation (AI writes the answer). Must stay within the user's society and answer in under 2.5s (cache repeats). See the archived RAG deep-dive. Review deltas: the first slice answers how-to questions from the HELP corpus with links to screens; financial Q&A follows once billing data exists. Answers cite sources with versions or abstain with an 'ask the committee' handoff; turns are deduplicated by client message id; retrieval is filtered by role and unit; a ticket is created only from a draft the user confirms.

**Acceptance criteria:**
- a NL question returns an answer grounded in the society's own data with citations
- it never surfaces another society's data
- a repeated query returns within 2.5s
- every answer carries citations (source kind, id, version or effective date) or abstains with a handoff
- retrieval filters by the caller's role and unit scope (SOC-19); other members' names and phones are redacted unless the caller holds a committee role
- a retried turn with the same clientMessageId creates no second message
- a ticket is created only by confirming a draft; every turn writes an access-log row (SOC-144)
- a role downgrade mid-conversation narrows the next answer
- the first slice answers how-to questions from the HELP corpus, with links to screens, before any ledger retrieval; financial Q&A follows once billing data exists (AI-01)

### SOC-182 — Safe natural-language to data queries

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W6  |  **Assignee:** Aditya  |  **Status:** In Progress  |  **Component:** Copilot  |  **Labels:** `phase-2,m3,copilot,ai`

**Description:** Make the NL->data path safe: never run raw AI-generated SQL on production. Use an allow-listed, parameterised, tenant-scoped query layer. Build as a pair with SOC-181. Why: an AI writing arbitrary SQL is a security hole. Review delta: all query templates are SELECT-only views run under the runtime role with RLS, filtered by role and unit scope; no tool can write.

**Acceptance criteria:**
- AI cannot execute arbitrary SQL
- all generated queries are validated + parameterised + tenant-scoped
- an injection attempt is blocked and logged
- every query template is a SELECT-only view run under the runtime role with RLS and the caller's unit scope
- no copilot tool can write data

### SOC-183 — Auto-draft meeting minutes + tender comparison

- **Points:** 3  |  **Priority:** Low  |  **Sprint:** W8  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Copilot  |  **Labels:** `phase-2,m3,copilot,ai`

**Description:** Two smaller copilot features: turn meeting notes into a formatted draft of minutes, and turn a set of vendor quotes into a comparison table. Where to start: a summarise prompt + a structured-extraction prompt. Review deltas: draft minutes land as a DRAFT revision in the minutes record (SOC-168); tender comparison reads structured quotation rows (SOC-115) rather than free text.

**Acceptance criteria:**
- notes produce a readable draft of minutes
- multiple vendor quotes produce a comparison table
- outputs are editable by the user before saving
- draft minutes are saved as a DRAFT revision of the meeting's minutes record
- tender comparison reads structured quotation rows for one purchase request

## Epic: M6 Smart-Switch Migration

_Import old data (Tally/Excel/MyGate), verify, parallel run._

**5 tasks · 13 points**

### SOC-200 — Import engine for Tally / Excel exports

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W5  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Migration  |  **Labels:** `phase-2,m6,migration`

**Description:** Build the importer that reads a society's old accounting data (Tally XML / Excel) and loads it into our ledger and member records. Produce a mapping report. See docs/04-the-6-modules.md#m6. Review deltas: imports run as jobs with a preview, row-level errors, stable source keys and a commit that needs expectedVersion (and a second reviewer for financial kinds); Tally ledgers map explicitly to accounts, bill heads or units, and commit is refused while a source ledger with a non-zero balance is unmapped. Decided 2026-12-15: import the full transaction history and keep all other source data for later features. Earlier financial years' periods are created through a dedicated import path, the export's starting balances are posted as one balanced journal, vouchers are posted as ordinary entries tagged with the import source, and the periods are then closed with maker-checker. Plan: docs/delivery/tasks/SOC-200-history-import.md. Waits for SOC-100 part 2. Re-estimate before starting: 3 points predates this decision.

**Acceptance criteria:**
- a Tally/Excel export is parsed and loaded
- records map to our ledger and member master
- a mapping/summary report is produced
- POST /api/v1/imports returns 202 and a job; GET /api/v1/imports/{id} previews rows and errors; POST /api/v1/imports/{id}/commit needs expectedVersion and, for financial kinds, a second reviewer
- re-running the same file posts nothing twice because every entry carries the import source and a stable source key; a known key with different content is reported as a conflict, never overwritten
- commit is refused while any source ledger that has a non-zero balance, or is used by a voucher being posted, is unmapped (external_account_map, PUT /api/v1/imports/mappings/{system}); retaining the ledger as source data does not satisfy this
- the full transaction history is posted on its original dates, into earlier financial years' periods created through the import path in the society's mode, without gaps or overlaps
- the export's starting balances are posted as one balanced journal on its first date; if they do not balance, commit is refused
- the import sends no resident messages and creates no bills, reminders, late fees or payouts
- the original export file is kept in private storage (SOC-52) with its checksum, and every unmapped record or field is kept per society, keyed by source key, queryable and re-processable by a later importer version
- retained source data never appears in ledgers, statements, reports, search or copilot answers
- retained source data has tenant RLS with a cross-tenant test, restricted and logged access, a stated purpose and a retention rule, and is covered by SOC-143 access and erasure requests; the retention period is 1 year after the import is verified, held as a setting, with a download offered before deletion (decided by the product owner on 2026-12-25; a lawyer confirms it before launch, and Ayush and Shree agree before a real export is imported)

### SOC-201 — Import from MyGate exports

- **Points:** 2  |  **Priority:** Low  |  **Sprint:** W7  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Migration  |  **Labels:** `phase-2,m6,migration`

**Description:** Add an importer for a competitor (MyGate) export - residents, vehicles, visitor history - so switching societies don't re-enter residents. Where to start: a MyGate format adapter reusing the SOC-200 pipeline. Review deltas: reuse the SOC-200 job model; vehicles import into the SOC-126 vehicle register. Leftover source data is kept the same way as in SOC-200 (docs/delivery/tasks/SOC-200-history-import.md), except visitor personal data, which follows the 30-day gate limit. Retained MyGate files and rows follow SOC-200's period: 1 year after the import is verified (decided 2026-12-25).

**Acceptance criteria:**
- a MyGate export imports residents and vehicles
- duplicates are detected, not doubled
- unmapped resident, unit and vehicle fields are reported and retained under SOC-200's source-data rules, not silently dropped
- vehicles import into the vehicle register with masked display and the uniqueness rule
- visitor personal data is never kept beyond 30 days after the visit ended (or after arrival, when no end is recorded), in imported records, retained records or the stored file; the report counts what was dropped

### SOC-202 — Balance verification after import

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** W6  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Migration  |  **Labels:** `phase-2,m6,migration`

**Description:** After import, check the imported history against the source totals and flag any mismatch line-by-line so the Treasurer trusts the numbers. Never silently drop a discrepancy. Review delta: compare totals per mapped account using the import mapping and the period read API. The full transaction history is imported (decided 2026-12-15), so check the starting date, each period end and the last imported date.

**Acceptance criteria:**
- imported totals are compared to source totals
- any variance is flagged line-by-line
- a zero-variance import is marked verified
- totals are compared per mapped account (external_account_map) at the export's starting date, at every period end the source can report, and at the last imported date
- the imported earlier periods cannot be closed until the import is marked verified, and are then closed with maker-checker

### SOC-203 — Parallel-run comparison for safe cut-over

- **Points:** 2  |  **Priority:** Low  |  **Sprint:** W8  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Migration  |  **Labels:** `phase-2,m6,migration`

**Description:** Let a society run old + Societix side-by-side for a period and compare outputs before switching fully, so cut-over is zero-risk. Where to start: a daily comparison report of the two systems' key figures. Review note: compare ledger-level reports (statement of account, general ledger), not only three totals. Full history is imported up to the cut-over date (decided 2026-12-15); after it, the old system's entries are compared, not imported, so nothing is counted twice.

**Acceptance criteria:**
- both systems can process the same period
- a comparison report highlights differences
- cut-over is gated on a clean comparison
- the comparison covers per-member statements of account and per-account general ledger totals
- old-system entries dated after the last imported date are compared only and never posted

### SOC-204 — Society data export package

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** To Do  |  **Component:** Migration  |  **Labels:** `phase-2,m6,migration,privacy,nbh-review`

**Description:** M6 covers import only. Offer an exit path: POST /api/v1/exports/society runs a report job producing a ZIP with a manifest, versioned CSVs per entity with stable ids, a Tally-importable ledger, files with SHA-256 and a reconciliation summary. It needs Secretary and Treasurer approval and the package stays available for 24 hours; each download is a 5-minute grant. A trust signal for committees that switch provider. The DPDP Act 2023 has no data-portability right, so this is a product choice (confirm with counsel). (Review items: PLT-18.)

**Acceptance criteria:**
- the export needs Secretary and Treasurer approval before it runs
- the package contains a manifest, versioned CSV headers, stable ids, file checksums and a reconciliation summary
- importing the package's Tally-importable ledger into a new tenant via SOC-200 reproduces the balances (full-package restore awaits its own importer)
- the package expires after 24 hours, each download is a 5-minute grant, and every download is logged

## Epic: Helpdesk

_Resident complaints with categories, priorities, assignment rules, SLA timers and escalation._

**3 tasks · 10 points**

### SOC-220 — Helpdesk module owns tickets

- **Points:** 2  |  **Priority:** High  |  **Sprint:** Backlog  |  **Assignee:** Aditya  |  **Status:** Done  |  **Component:** Helpdesk  |  **Labels:** `phase-2,helpdesk,nbh-review`

**Description:** PR #39 builds ticket and ticket_event inside governance because no other ticket owned them. Complaints are daily resident value, and Modulith boundaries are hard to move later. Move the tables and /api/v1/tickets into a helpdesk module that exposes a named interface (helpdesk::open-tickets) for the handover pack. Cheapest inside PR #39 before merge (same migration, different package); otherwise this ticket does it. (Review items: HD-01.)

**Acceptance criteria:**
- a helpdesk module owns ticket, ticket_event and /api/v1/tickets
- governance reads open tickets only through the named interface; ModularityTest passes
- docs/04-the-6-modules.md describes helpdesk as an operations module

### SOC-221 — Complaint tickets: categories, priority, reference, unit, reopen

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Helpdesk  |  **Labels:** `phase-2,helpdesk,nbh-review`

**Description:** The PR #39 ticket has no unit or location, priority, subcategory, reference, attachments, due times or reopen path; its category is a CHECK enum and its foreign keys omit tenant_id. Add ticket_category, a society-scoped reference, unit or location, priority, visibility, due timestamps, version and a reopen event; use composite tenant keys and stored-file attachments. Publish docs/api/helpdesk.md with the state diagram. (Review items: HD-02, HD-06.)

**Acceptance criteria:**
- a resident raises a ticket for their unit or a common area and sees its reference (and its due time once SOC-222 ships)
- categories are rows, not a CHECK enum; foreign keys include tenant_id
- POST /api/v1/tickets/{id}/comments, /transitions {target, reason, expectedVersion} and /reopen work; reopening keeps the history
- docs/api/helpdesk.md shows OPEN -> ASSIGNED -> IN_PROGRESS <-> PAUSED -> RESOLVED -> CLOSED -> REOPENED

### SOC-222 — Assignment rules, SLA timers and escalation

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Helpdesk  |  **Labels:** `phase-2,helpdesk,jobs,nbh-review`

**Description:** An SLA without a timer is a label. Add assignment rules by category (assignee may be a member, worker or vendor), SLA policies by priority with a business calendar, up to three escalation steps, explicit pauses and a visible unassigned queue. A job emits each (ticket, level) escalation once through job_run; the rule version is pinned on the ticket. (Review items: HD-03.)

**Acceptance criteria:**
- a new ticket is assigned by rule or lands in GET /api/v1/tickets?assignee=none
- first-response and resolution due times follow the pinned SLA policy and pause only for a recorded reason
- each escalation level fires once per ticket even after retries
- no more than three escalation levels can be configured

## Epic: Amenities

_Bookable shared facilities with versioned policies, conflict-safe bookings, fees and deposits._

**3 tasks · 11 points**

### SOC-240 — Amenity resources, slots and versioned policy

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Amenities  |  **Labels:** `phase-3,amenities,nbh-review`

**Description:** Amenities are absent from every Societix document although they are the most-used resident feature after gate and dues in most societies (inferred). Decision recorded in docs/04-the-6-modules.md: ship exclusive-slot booking with optional approval and fee after billing and receipts. Add amenity, amenity_unit (court 1, court 2), weekly slot templates, a versioned policy of about ten fields, and closures; store slot times as local time plus the society zone. (Review items: AMN-01, AMN-02.)

**Acceptance criteria:**
- a committee member defines an amenity, its units, slot templates and a policy version
- a booking keeps the policy version it was made under
- the policy has at most about ten fields; closures block availability

### SOC-241 — Amenity holds and conflict-safe bookings

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Amenities  |  **Labels:** `phase-3,amenities,nbh-review`

**Description:** Double-booking the party hall on a festival weekend is a visible failure that only a database constraint prevents. Add amenity_booking with an exclusion constraint on active slots, holds that expire on server time, separate booking and payment status, committee decisions and cancellation. Publish docs/api/amenities.md with the state diagram and a two-client race sequence. (Review items: AMN-03, AMN-06.)

**Acceptance criteria:**
- two parallel requests for the last slot produce at most one winner; the loser gets 409 SOC-409-CONFLICT-SLOT-UNAVAILABLE
- POST /api/v1/amenity-bookings creates a HELD booking with a 10-minute expiry (Idempotency-Key) and a job expires holds
- confirm, decision and cancel endpoints work; booking status and payment status are separate
- docs/api/amenities.md shows HELD -> PENDING_APPROVAL/PENDING_PAYMENT -> CONFIRMED -> COMPLETED / CANCELLED / EXPIRED / NO_SHOW
- GET /api/v1/amenities/{id}/availability?date lists free slots; only HELD, PENDING_APPROVAL, PENDING_PAYMENT and CONFIRMED bookings block a slot

### SOC-242 — Amenity fees and refundable deposits

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Amenities  |  **Labels:** `phase-3,amenities,treasury,nbh-review`

**Description:** Keep amenity money inside the same auditable books. Confirmation raises an ad-hoc invoice with a fee line (income) and a deposit line (account 2400 Refundable deposits from members); completion releases the deposit through a refund or a credit to the member's advance; cancellation follows the policy's refund schedule. (Review items: AMN-04.)

**Acceptance criteria:**
- a paid booking raises one ad-hoc invoice with fee and deposit lines
- releasing a deposit posts a balanced journal from the deposit liability
- cancelling after payment yields exactly one booking state and one refund or an assigned dispute

## Epic: Assets & Maintenance

_Asset register and planned preventive maintenance with one task per occurrence._

**2 tasks · 8 points**

### SOC-260 — Asset register

- **Points:** 3  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** In Progress  |  **Component:** Assets  |  **Labels:** `phase-3,assets,nbh-review`

**Description:** Decision recorded in docs/04-the-6-modules.md: build the asset register and service schedules first; store inventory later. Add asset categories and assets (parent asset, make, model, serial, location, vendor, AMC contract, purchase date and cost, warranty, depreciation rate, status) and retire rather than delete, so service history survives. The handover pack can then include assets and warranties. (Review items: INV-01, INV-02.)

**Acceptance criteria:**
- GET/POST /api/v1/assets, PATCH /api/v1/assets/{id} and POST /api/v1/assets/{id}/retire work and are tenant-isolated
- a retired asset keeps its service history
- dates are date-only values and money is in minor units

### SOC-261 — Planned preventive maintenance schedules

- **Points:** 5  |  **Priority:** Medium  |  **Sprint:** Backlog  |  **Assignee:** Shree  |  **Status:** To Do  |  **Component:** Assets  |  **Labels:** `phase-3,assets,jobs,nbh-review`

**Description:** Prove to the AGM and to insurers that lifts and fire systems were serviced. Add maintenance schedules (recurrence rule, timezone, checklist, assignee, reminders, version) that generate one task per occurrence through the scheduled-job framework with job_run deduplication, and completion with checklist results. (Review items: INV-03.)

**Acceptance criteria:**
- re-running the scheduler creates no second task for the same (schedule, due date)
- each task freezes its assignee and schedule version
- POST /api/v1/maintenance-tasks/{id}/complete records checklist results and the actor; a failed item can raise a helpdesk ticket
- POST /api/v1/maintenance-schedules creates a schedule and GET /api/v1/maintenance-tasks?status&from&to lists tasks (SCHEDULED, DUE, OVERDUE, DONE, CANCELLED, SKIPPED)
