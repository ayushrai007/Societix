# Societix pull request review

**PR status snapshot · 15 December 2026**

> This snapshot is for historical reference and is no longer updated. [View the HTML overview](societix-pr-review/index.html).

All 10 PRs by `ssharan100` covered in this review had merged into `ayushrai007/Societix` by 15 December 2026. The SOC objectives come from the [Societix backlog](jira/backlog.md). Status and database changes come from GitHub PR metadata and changed files.

| SOC | What the PRs deliver | Status |
| --- | --- | --- |
| SOC-2 | Maven baseline and modular Spring Boot backend scaffold | #3 and #4 merged |
| SOC-11 | Firebase authentication, resident and guard onboarding, and membership approval | #19 and #21 merged |
| SOC-12 | Signed role claims and endpoint authorization | #19 and #22 merged |
| SOC-14 | Society-scoped unit directory and resident occupancy history | #33–#36 merged |
| SOC-41 | Health, request metrics, and structured logging | #15 merged |

## SOC-2 · Backend scaffold

### PR #3 · Maven build conventions · Merged

**What it achieves.** Updates the README, engineering guides, and code-generation prompts from Gradle to Maven. ADR-0007 records the Maven and supported-version baseline. This gives SOC-2 and follow-on setup and CI work a common build convention.

**Endpoints.** No endpoints added or modified.

**Database.** No schema or runtime data changes.

[GitHub PR #3](https://github.com/ayushrai007/Societix/pull/3)

### PR #4 · Spring Boot modular monolith · Merged

**What it achieves.** Adds the runnable Java 25 and Spring Boot backend, the Maven wrapper, and the initial Spring Modulith package structure. Architecture tests verify module boundaries. The scaffold exposes `/health` and `/actuator/health`, and tests that the application health endpoint returns HTTP 503 when health is down. This gives SOC-2 a buildable and testable starting point for the backend modules.

**Endpoints.**

- `GET /health` — Returns application health and responds with HTTP 503 when health is down.
- `GET /actuator/health` — Exposes Spring Boot Actuator’s health status.

**Database.** No schema or runtime data changes. Testcontainers dependencies establish the testing baseline.

[GitHub PR #4](https://github.com/ayushrai007/Societix/pull/4)

## SOC-41 · Health checks and basic metrics

### PR #15 · Actuator observability · Merged

**What it achieves.** Exposes Actuator health and metrics on the application port and configures ECS JSON console logs. Tests confirm that an HTTP 400 appears in the request metrics and that a phone-like value submitted with the failing request stays out of the captured logs. This supports basic availability checks and error diagnosis.

**Endpoints.**

- `GET /actuator/metrics` — Lists available metrics on the application port.
- `GET /actuator/metrics/{metricName}` — Returns measurements and available tags for a metric. For example, query `http.server.requests` with `tag=status:400` to see client errors.

**Database.** No schema or runtime data changes.

[GitHub PR #15](https://github.com/ayushrai007/Societix/pull/15)

## SOC-11 and SOC-12 · Authentication and role-based access

### PR #19 · Firebase authentication foundation · Merged

**What it achieves.** Configures the backend to verify Firebase bearer tokens and derive Spring authorities from signed role claims. Society creation requires authenticated platform-admin access, replacing trust in the caller-supplied admin-role header. This supplies the token verification required by SOC-11 and the trusted role source required by SOC-12.

**Endpoints.**

- `POST /api/v1/societies` — Now requires a verified Firebase token with the Platform Admin role to create a society.
- `GET /actuator/metrics` and `GET /actuator/metrics/{metricName}` — Now require Platform Admin access when Firebase is configured. Metrics access is denied when it is unconfigured.
- `GET /health` and `GET /actuator/health` — Explicitly remain accessible without a token under the new security configuration.

**Database.** No schema or data migration. The existing society creation endpoint receives a new authorization gate.

[GitHub PR #19](https://github.com/ayushrai007/Societix/pull/19)

### PR #21 · Identity and membership onboarding · Merged

**What it achieves.** Maps Firebase phone-authenticated users to Societix identities and adds membership requests, approval and rejection, first-secretary appointment, role updates, and suspension or reactivation. Approval queues Firebase custom-claim synchronization through the outbox. Request authorization checks current membership or platform-admin status and version so stale tokens lose access after suspension or role changes. This connects SOC-11 sign-in to approved society access.

**Endpoints.**

| Endpoint added | Purpose |
| --- | --- |
| `POST /api/v1/onboarding/membership-requests` | Submits a resident or guard membership request using a Firebase-verified phone identity. |
| `GET /api/v1/onboarding/status?societyId={societyId}` | Returns the caller’s onboarding status for the selected society. |
| `PUT /api/v1/me/contact-phone` | Updates the caller’s stored contact number from the verified Firebase token. |
| `GET /api/v1/membership-requests/pending` | Lets the Secretary list pending requests for their society. |
| `GET /api/v1/memberships` | Lets the Secretary list memberships for administration. |
| `GET /api/v1/societies/{societyId}/first-secretary-candidates` | Lists first-Secretary candidates for a Platform Admin. |
| `POST /api/v1/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary` | Lets a Platform Admin approve a candidate and appoint the first Secretary. |
| `POST /api/v1/membership-requests/{membershipId}/approve` | Lets the Secretary approve a request and assign roles. |
| `POST /api/v1/membership-requests/{membershipId}/reject` | Lets the Secretary reject a pending request. |
| `PUT /api/v1/memberships/{membershipId}/roles` | Lets the Secretary change a member’s assigned roles. |
| `PUT /api/v1/memberships/{membershipId}/suspension` | Lets the Secretary suspend or reactivate a member. |

Protected routes also begin checking current authorization status and versions against the token.

**Database.** Flyway `V9__create_identity_and_membership.sql` creates:

- `identity_account` for the unique Firebase UID and encrypted phone number.
- `platform_admin_account` for platform-admin status and authorization version.
- `society_membership` for tenant-scoped resident and guard applications, status, JSONB roles, authorization and claims-sync versions, and decision history.

The migration adds `society.initial_secretary_assigned_at`, enforces tenant isolation with forced row-level security (RLS) on memberships, and grants runtime access. A partial unique index allows only one pending, approved, or suspended membership per identity while retaining rejected applications. A second index supports the pending queue by society.

[GitHub PR #21](https://github.com/ayushrai007/Societix/pull/21) · [Migration diff](https://github.com/ayushrai007/Societix/pull/21/files)

### PR #22 · Role-based access control · Merged

**What it achieves.** Uses a shared `Role` enum across Firebase claims, Spring authorities, endpoint guards, and membership role APIs. It validates role assignments and handles unknown persisted roles without granting access through them. A method-security test verifies that an owner gets HTTP 403 on a treasurer-only endpoint. This delivers SOC-12’s common role definitions and server-side enforcement.

**Endpoints.**

The existing routes below now use the shared role definitions. Membership approval, appointment, and role updates also use typed role values.

| Existing endpoint modified | Change |
| --- | --- |
| `GET /api/v1/membership-requests/pending` and `GET /api/v1/memberships` | Use the shared Secretary guard for list access. |
| `POST /api/v1/membership-requests/{membershipId}/approve` and `POST /api/v1/membership-requests/{membershipId}/reject` | Use the shared Secretary guard for membership decisions. Approval validates the assigned roles. |
| `PUT /api/v1/memberships/{membershipId}/roles` and `PUT /api/v1/memberships/{membershipId}/suspension` | Use the shared Secretary guard for role and suspension changes. Role updates validate the assigned roles. |
| `GET /api/v1/societies/{societyId}/first-secretary-candidates` and `POST /api/v1/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary` | Use the shared Platform Admin guard for first-Secretary setup. |
| `POST /api/v1/societies`, `GET /actuator/metrics`, and `GET /actuator/metrics/{metricName}` | Use the shared Platform Admin role for society creation and metrics access. |

The PR adds `POST /api/v1/test/treasurer` in the test suite to verify that owners receive HTTP 403.

**Database.** No schema or data migration. Role handling uses the existing `society_membership.roles` JSONB column introduced in V9.

[GitHub PR #22](https://github.com/ayushrai007/Societix/pull/22)

## SOC-14 · Unit and member master records

PR #33 introduced the database schema. PRs #34–#36 merged on 13 December 2026. Together they cover unit creation on approval, owner and tenant assignment, Secretary directory management, and occupancy history.

### PR #33 · Unit schema and tenant isolation · Merged

**What it achieves.** Establishes the unit master data and resident-to-unit relationships needed for SOC-14 and downstream billing. Integration tests exercise cross-society read and write isolation and fail-closed access when the tenant context is missing or invalid.

**Endpoints.** No endpoints added or modified. This PR supplies the schema used by #34–#36.

**Database.** The merged diff adds Flyway `V16__create_units_and_occupancy.sql`.

| Table | Change |
| --- | --- |
| `society_unit` | Adds a unit label unique within the society, wing, floor, optional positive carpet area, timestamps, and an `ACTIVE`, `VACANT`, or `INACTIVE` lifecycle state. |
| `unit_application` | Stores one application per membership, referencing an existing unit or recording proposed unit details, with an `OWNER` or `TENANT` relationship. |
| `unit_occupancy` | Records unit and membership links with relationship and start/end timestamps. A partial unique index limits a membership to one active occupancy. A separate index supports unit history queries. |
| `society_membership` | Adds a unique `(tenant_id, id)` key so new tables can reference memberships within the same tenant. |

Composite foreign keys enforce same-society links. All three new tables enable and force RLS and grant the application role select, insert, and update access.

[GitHub PR #33](https://github.com/ayushrai007/Societix/pull/33) · [Migration diff](https://github.com/ayushrai007/Societix/pull/33/files)

### PR #34 · Link membership approval to units · Merged

**What it achieves.** Residents select an existing unit or propose one and apply as an owner or tenant. The Secretary sees those details when reviewing the application. Approval creates or links the unit and records occupancy in the same transaction. Guard applications continue without unit information. This delivers unit creation and resident-to-unit assignment through SOC-14’s approval workflow.

**Endpoints.**

- `POST /api/v1/onboarding/membership-requests` — Resident submissions now include a unit selection or proposal and an owner or tenant relationship. Guard submissions omit the unit application.
- `GET /api/v1/membership-requests/pending` and `GET /api/v1/societies/{societyId}/first-secretary-candidates` — Pending application responses now include associated unit details.
- `POST /api/v1/membership-requests/{membershipId}/approve` — Records occupancy on approval. The Secretary can supply an existing unit ID to link a proposed-unit application to that unit.

**Database.** No new migration. Submission writes `unit_application`. Approval inserts `unit_occupancy` and either reuses the selected unit, activates it if vacant, or inserts the approved proposal into `society_unit`. Rejection leaves the proposed unit and occupancy uncreated.

[GitHub PR #34](https://github.com/ayushrai007/Societix/pull/34)

### PR #35 · Secretary unit directory · Merged

**What it achieves.** Adds Secretary-only paginated listing and editing for units in the verified society. The Secretary can update the label, wing, floor, and carpet area. Input validation and cross-society integration coverage support the listing and editing criteria for SOC-14.

**Endpoints.**

- `GET /api/v1/units` — Lists units in the Secretary’s society with `page` and `size` parameters.
- `PUT /api/v1/units/{unitId}` — Updates the unit label, wing, floor, and carpet area with input validation.

**Database.** No new migration. Reads and updates the existing `society_unit` rows in the request tenant, including the update timestamp when details change.

[GitHub PR #35](https://github.com/ayushrai007/Societix/pull/35)

### PR #36 · Unit lifecycle and occupancy history · Merged

**What it achieves.** Adds Secretary-only lifecycle updates and paginated occupancy history. Vacating an occupied unit closes its current occupancies and suspends the affected memberships while preserving the historical records. The workflow rejects transitions to active or inactive while current occupancies exist. This lets Secretaries manage resident turnover and retain the history of unit assignments.

**Endpoints.**

- `GET /api/v1/units/{unitId}/occupancy-history` — Returns paginated current and ended occupancies for the unit, including the member relationship and start and end timestamps.
- `PUT /api/v1/units/{unitId}/lifecycle` — Changes the unit lifecycle state. Vacating ends active occupancies and suspends applicable memberships.

**Database.** No new migration. Lifecycle changes update `society_unit`. Vacating sets `unit_occupancy.ended_at`, suspends applicable `society_membership` rows, and queues Firebase claims synchronization through the existing outbox in the same transaction.

[GitHub PR #36](https://github.com/ayushrai007/Societix/pull/36)
