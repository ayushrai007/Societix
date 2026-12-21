# API conventions

**Status:** Active. This is the one API conventions document for Societix (PLT-01).

It replaces the archived [`../archive/standards/api-guidelines.md`](../archive/standards/api-guidelines.md)
and the conventions table in [`../archive/04-api-specification.md`](../archive/04-api-specification.md).
Those files are kept for history only. Where they disagree with this page, this page wins.

Each rule has a label:

- **Current** means the shipped code on `master` already does this.
- **Target (SOC-50)** means new code must do this, and SOC-50 aligns the existing endpoints.
  Some targets name a different ticket. Until that ticket lands, the shipped behaviour described
  next to the rule is what clients see.

Item ids such as PLT-01 point to the NoBrokerHood comparison register,
`docs/reviews/nobrokerhood-comparison-changes.md`, which records the reasons.

## 1. One API surface

- **Current.** Every **versioned product API** lives under `/api/v1`: the endpoints that Societix's own
  clients call. The major version is in the path. There is no second product API (DNC-04).
- **Current.** Operational endpoints and provider callbacks are outside `/api/v1` and have no version.
  These are all of them:

  | Path | Purpose | Access |
  |---|---|---|
  | `GET /health` | Overall health: `200` when up, otherwise `503` | Public |
  | `GET /actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | Spring Boot health; details for `PLATFORM_ADMIN` only | Public |
  | `GET /actuator/metrics/**` | Metrics | `PLATFORM_ADMIN`, and only while `SOCIETIX_METRICS_ENABLED` is on; otherwise denied |
  | `GET` and `POST /webhooks/whatsapp` | Meta's setup check and delivery callbacks. Exists only when WhatsApp is enabled. | No user token: `GET` needs the verify token, `POST` needs Meta's `X-Hub-Signature-256` |

  All other `/actuator/**` paths are denied.
- **Target.** A new provider callback goes under `/webhooks/<provider>` and must verify the provider's
  signature, because the provider, not Societix, sets the format. Nothing else is added outside
  `/api/v1`. The other rules on this page (paging, errors, versions) do not apply to these paths.
- **Current.** Within `v1`, changes are additive: new endpoints and new optional fields. A breaking
  change needs `/api/v2`.
- **Proposed (reviewers to confirm).** Exception: until the first pilot society or external client uses
  the API, SOC-50 may make the breaking changes listed on this page within `v1`. After that this rule
  applies without exception.
- **Target (SOC-50).** List endpoints take domain filters (`status`, `unitId`, `from`, `to`) plus a
  cursor. They never take UI-table parameters such as column indexes, grid sort models or free-form
  query strings (DNC-04).
- **Target (SOC-7).** A machine-readable OpenAPI contract and a drift check. None exists today
  (PLT-10).

## 2. Society (tenant) scope

- **Current.** The society always comes from the verified membership.
  `MembershipAuthorizationFilter` matches the token's `tenantId` claim to the caller's current
  approved membership, then binds it for the request. The society is never read from a body, path,
  query parameter or header on a society-scoped request (DNC-06). See
  [request society context](request-tenancy.md).
- **Planned (SOC-15).** When one person can belong to more than one society, the selected society
  becomes a server-validated session choice. It is never a trusted request parameter (RES-01,
  DNC-06).
- **Current.** A record from another society usually returns `404`, as if it did not exist. Membership
  reject and suspension return `409` instead (see [request-tenancy.md](request-tenancy.md)).
  **Target (SOC-50):** always `404`.
- **Target (SOC-19).** The same rule applies inside a society. A unit-scoped object that the caller
  cannot see (for example another flat's dues) returns `404`, not `403`, so the API cannot be used
  to find out which records exist (PLT-02). `403` stays for "your role may not do this action at
  all".

## 3. Resource paths and verbs

- **Current.** Resources are plural nouns in `kebab-case`. Identifiers in paths are opaque UUIDs.
  Exception: PR #43 (open) uses numeric period IDs, `/api/v1/accounting-periods/{periodId}`.
- **Current.** Command sub-resources are an accepted style for state changes, for example
  `POST /api/v1/payouts/{id}/approve` and `POST /api/v1/payouts/{id}/execute`. The archived "no
  verbs in paths" rule is dropped.
- **Current.** `PUT` replaces a whole resource or one whole setting (for example
  `PUT /api/v1/units/{id}` and `PUT /api/v1/memberships/{id}/roles`).
- **Current.** `PATCH` makes a partial update: absent or `null` fields keep their values. Only
  `PATCH /api/v1/vendors/{id}` uses it (SOC-112).

## 4. Lists

| Kind of list | Request | Response | Status |
|---|---|---|---|
| Unbounded or append-only (audit log, ledger lines, visits, tickets, notices, notifications) | `?limit=50&cursor=<opaque>`; `limit` default 50, max 100 | `{"items": [...], "nextCursor": "opaque or null"}` | Target (SOC-50) |
| Small admin list whose page size is capped at 100 | `?page=0&size=50`; `size` max 100 | `{"items": [...], "page": 0, "size": 50, "totalElements": 123}` | Current for units and occupancy history |

Rules:

- **Target (SOC-50).** Never return a bare JSON array from a list endpoint. A bare array cannot add
  paging later without a breaking change.
- Cursors are opaque. Clients must not parse them. The server orders by a stable key with the
  record ID as tie-breaker.

Shipped endpoints that do not follow the target yet:

| Endpoint | Today | Target |
|---|---|---|
| `GET /api/v1/audit-log?after=<position>` | Bare array of up to 100 entries; `after` is a chain position | `{items, nextCursor}` with `cursor` (SOC-50; filters in SOC-42) |
| `GET /api/v1/memberships` | Bare array, no paging, phones in clear | `{items, nextCursor}` with filters and masked phones (SOC-50, SOC-142) |
| `GET /api/v1/membership-requests/pending` | Bare array, no paging | `{items, nextCursor}` (SOC-50) |
| `GET /api/v1/societies/{id}/first-secretary-candidates` | Bare array, no paging | `{items, nextCursor}` (SOC-50) |

Open PR #39 uses a fourth list shape, `{items, page, size, hasMore}`. It should use one of the two
shapes above before it merges.

## 5. Errors

- **Current.** Every handled error returns `Content-Type: application/problem+json` (RFC 9457) with
  the real HTTP status. A failure is never returned as `200` with a status field in the body
  (DNC-05).
- **Current.** The body has `type`, `title`, `status`, `detail`, `instance`, `code` and, for field
  validation, `errors[]` with `field` and `message`.
- **Target (SOC-50).** Add `traceId` to every problem body, so support can find the request in the
  logs. Today `ProblemResponse` has no `traceId`.
- **Target (SOC-50).** An unhandled exception also returns problem+json, with
  `SOC-500-INTERNAL` and no stack trace, SQL or personal data. (Inferred: today it falls through
  to the framework's default error body.)
- Never put stack traces, SQL, phone numbers or other personal data in any member.

### Error code catalogue

Codes have the form `SOC-<status>-<SLUG>`. A module may add a suffix after a shared slug to give
detail, for example `SOC-404-NOT-FOUND-PAYOUT`. Clients match on the shared slug.

| Shared code | Status | Current or target | Meaning |
|---|---|---|---|
| `SOC-400-VALIDATION` | 400 | Current | A field or parameter is invalid. `errors[]` lists the fields. |
| `SOC-401-UNAUTHENTICATED` | 401 | Current | Missing, invalid or expired token. |
| `SOC-403-FORBIDDEN` | 403 | Current | The caller's role may not perform this action, or the token is stale. |
| `SOC-404-NOT-FOUND` | 404 | Current | The record does not exist or is outside the caller's scope. |
| `SOC-409-STALE-VERSION` | 409 | Target (SOC-50) | `expectedVersion` (or `If-Match`) does not match the current version. |
| `SOC-409-INVALID-TRANSITION` | 409 | Target (SOC-50) | The record's state does not allow this command. |
| `SOC-409-IDEMPOTENCY-CONFLICT` | 409 | Target (SOC-50) | The `Idempotency-Key` was already used with a different request. |
| `SOC-409-MAKER-CHECKER` | 409 | Target (SOC-50) | The checker is the same person as the maker. |
| `SOC-409-CONFLICT` | 409 | Current | Another conflict, such as a duplicate unit label. |
| `SOC-429-RATE-LIMITED` | 429 | Current | Too many requests. A `Retry-After` header gives the wait in seconds. |
| `SOC-500-INTERNAL` | 500 | Target (SOC-50) | Unexpected fault. |
| `SOC-503-SERVICE-UNAVAILABLE` | 503 | Current | A required dependency is down and the request fails closed. |
| `SOC-503-REQUEST` | 503 | Current | Any other `503` raised as a `ResponseStatusException`. `GlobalExceptionHandler` builds `SOC-<status>-REQUEST` for statuses it has no code for. |

Status choices: field validation is `400`, not `422`. Maker equals checker is `409`, not `422`.
These match the shipped code. The archived guide said otherwise.

Shipped codes that change under SOC-50:

| Shipped code | Where | Target code |
|---|---|---|
| `SOC-400-REQUEST` | Generic `400` from `ResponseStatusException` | `SOC-400-VALIDATION` |
| `SOC-400-PAYOUT` | Invalid payout request | `SOC-400-VALIDATION-PAYOUT` |
| `SOC-400-FINANCIAL-STATEMENT` | Reversed date range | `SOC-400-VALIDATION-FINANCIAL-STATEMENT` |
| `SOC-403-PAYOUT-AUTH` | Payout caller has no valid society user | `SOC-403-FORBIDDEN` |
| `SOC-404-PAYOUT` | Payout not found | `SOC-404-NOT-FOUND-PAYOUT` |
| `SOC-409-PAYOUT` | Every payout conflict, including maker equals checker | `SOC-409-MAKER-CHECKER`, `SOC-409-INVALID-TRANSITION-PAYOUT` or `SOC-409-IDEMPOTENCY-CONFLICT` |
| `SOC-409-CONFLICT` | Generic conflict | Kept for conflicts with no more specific slug |

The vendor endpoints (SOC-112) already use the target codes: `SOC-400-VALIDATION-VENDOR`,
`SOC-404-NOT-FOUND-VENDOR`, `SOC-409-STALE-VERSION`, `SOC-409-IDEMPOTENCY-CONFLICT`,
`SOC-409-MAKER-CHECKER`, `SOC-409-INVALID-TRANSITION-VENDOR`, `SOC-409-CONFLICT` (duplicate GSTIN),
`SOC-403-FORBIDDEN` and `SOC-503-SERVICE-UNAVAILABLE` (vendor encryption key missing).

New codes are added to this table in the same PR that introduces them.

## 6. Concurrency

- **Target (SOC-50).** Every state-changing request carries the version it was based on, either as
  `expectedVersion` in the body or as an `If-Match` header. A mismatch returns
  `409 SOC-409-STALE-VERSION` and changes nothing.
- **Current.** `PATCH /api/v1/vendors/{id}` and `POST /api/v1/vendors/{id}/deactivate` take
  `expectedVersion` (SOC-112). No other endpoint takes a version yet. Payout commands are protected
  by their state checks only.
  The archived `423` response for conflicts is not used.

## 7. Idempotency

- **Target (SOC-50).** Every create and every money command accepts an `Idempotency-Key` header
  (1 to 200 characters). Money commands require it.
- **Target (SOC-50).** The key is stored in PostgreSQL, in the same transaction as the business
  change, with a hash of the request, the original status code and a reference to the original
  response. Redis may be a short-lived fast path, but never the only record.
- Same key and same request: the original status and body are returned, and nothing happens twice.
- Same key and a different request: `409 SOC-409-IDEMPOTENCY-CONFLICT`.
- **Current.** Only the payout endpoints, `POST /api/v1/vendors` and
  `POST /api/v1/vendors/{id}/bank-revisions` take `Idempotency-Key`. Keys are kept by database unique
  constraints on the payout and vendor tables, and a create replay is matched by comparing the
  stored fields. A replay re-reads the record and returns its *current* state with the endpoint's usual status. A
  replayed `POST /api/v1/payouts` answers `201 Created` again, even though nothing new was
  created. No original response is stored.
- Webhooks and outbox consumers are idempotent by provider event ID or outbox event ID
  (see [events](events.md)).

## 8. Request bodies

- **Current.** Unknown JSON fields are ignored (the Jackson default).
- **Decision. Target (SOC-50).** Unknown fields are rejected with `400 SOC-400-VALIDATION`, using
  `DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES`. A misspelt field must not be silently
  dropped, and a client must not think it set a value that the server ignored.
- **Current.** Field names are `lowerCamelCase`. Enum values are `UPPER_SNAKE` strings.

## 9. Dates, times and money

- **Current.** A calendar date is an ISO-8601 `LocalDate` (`2026-11-23`) and means a date in the
  society's local calendar. Examples: `payoutDate`, and `from`/`to` on the financial statements.
- **Current.** An instant is ISO-8601 in UTC (`2026-11-23T04:30:00Z`). Never a locale string or
  epoch milliseconds.
- **Planned (SOC-23).** Each society gets a stored timezone (default `Asia/Kolkata`) and a business
  calendar. Due dates, reminders and interest use the society's local date (PLT-07). Today the
  daily job runs in `SOCIETIX_JOBS_ZONE`, which defaults to `UTC`.
- **Current.** Money is an integer number of paise in a field ending in `Minor`
  (`netAmountMinor: 116000` is ₹1,160.00). Never a float. All v1 amounts are INR, so no
  `currency` field is sent.

## 10. Success statuses and async work

- **Current.** `200` for reads and commands that finish now; `201 Created` for creates, with a
  `Location` header; `204 No Content` when there is no body.
- **Current.** `202 Accepted` when the work is not finished, for example a membership request
  (`PENDING`) or a payout execute (`SUBMITTED`).
- **Target (SOC-50).** A `202` response says where to check progress: a `Location` header or a
  status link to a resource that can be read. Report runs follow this (Planned, SOC-25). Today a
  payout execute has no status link, because no payout `GET` exists yet (Planned, SOC-111).
- **Target (SOC-54).** Every `Location` header resolves to a working `GET` (PLT-09). Two do not
  today: `POST /api/v1/societies` points to `/api/v1/societies/{id}`, and `POST /api/v1/payouts`
  points to `/api/v1/payouts/{id}`. SOC-54 adds a test that follows every `201` `Location`.

## 11. Files

- **Target (SOC-52).** Files are downloaded only through the resource that owns them, for example
  `GET /api/v1/tickets/{id}/attachments/{fileId}`. That endpoint checks the caller's access and
  returns a short-lived grant (about 5 minutes). There are no public or permanent file URLs, and
  no list returns file contents (PLT-04).
- Every export and download is logged (Planned, SOC-144). See [reports](reports.md).

## 12. Rate limits

- **Current.** Onboarding endpoints are rate limited. A limit returns
  `429 SOC-429-RATE-LIMITED` with `Retry-After`. If Redis is down, onboarding fails closed with
  `503 SOC-503-SERVICE-UNAVAILABLE`. See [membership onboarding](membership-onboarding.md).

## Superseded rules

These archived rules no longer apply:

| Archived rule | Now |
|---|---|
| Collections use `{data, page{limit, nextCursor, hasMore}}` | §4: `{items, nextCursor}` or the capped offset shape |
| No verbs in paths | §3: command sub-resources are accepted |
| Maker equals checker is `422 SOC-422-MAKER-CHECKER` | §5: `409 SOC-409-MAKER-CHECKER` |
| `SOC-404-RESOURCE`, `SOC-409-STATE`, `SOC-429-RATE-LIMIT` | §5: `SOC-404-NOT-FOUND`, `SOC-409-INVALID-TRANSITION`, `SOC-429-RATE-LIMITED` |
| Idempotency keys stored in Redis for 24 hours | §7: stored in PostgreSQL with a request hash |
| OIDC token with a `tenant_id` claim and an `X-Tenant-Id` gateway header | §2: Firebase ID token, `tenantId` claim checked against the membership, no tenant header |
| Role list includes `RESIDENT` | Roles are `PLATFORM_ADMIN`, `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT`, `GUARD`, `AUDITOR` (`Role.java`) |
| `ETag` + `If-Match`, `423` on conflict | §6: `expectedVersion` or `If-Match`, `409 SOC-409-STALE-VERSION` |
| OpenAPI published at `/v3/api-docs` or `/api/v1/openapi.json` | Not built. Planned (SOC-7) |
