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
- **Current (SOC-50).** List endpoints take domain filters (`status`, `unitId`, `from`, `to`) plus a
  cursor or a capped page. They never take UI-table parameters such as column indexes, grid sort models or free-form
  query strings (DNC-04).
- **Current (SOC-7).** The API has a machine-readable contract: [openapi.json](openapi.json), built from
  the controllers and also served at `GET /api/v1/openapi.json` to signed-in callers. The build fails
  when the committed file differs from the controllers, so an endpoint or a shape cannot change
  without the contract changing in the same pull request. [endpoints.md](endpoints.md) lists every
  endpoint and is generated from the contract. See [the contract page](openapi.md) (PLT-10).

## 2. Society (tenant) scope

- **Current.** The society always comes from the verified membership.
  `MembershipAuthorizationFilter` matches the token's `tenantId` claim to the caller's current
  approved membership, then binds it for the request. The society is never read from a body, path,
  query parameter or header on a society-scoped request (DNC-06). See
  [request society context](request-tenancy.md).
- **Current (SOC-15).** One person can belong to more than one society. The token speaks for the
  selected society, a server-validated choice made with `POST /api/v1/session/society`. It is never a
  trusted request parameter (RES-01, DNC-06).
- **Current (SOC-50).** A record from another society returns `404`, as if it did not exist (see
  [request-tenancy.md](request-tenancy.md)).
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
| Unbounded or append-only (audit log, memberships, ledger lines, visits, tickets, notices, notifications) | `?limit=50&cursor=<opaque>`; `limit` default 50, max 100 | `{"items": [...], "nextCursor": "opaque or null"}` | Current for the audit log and membership lists (SOC-50) |
| Small admin list whose page size is capped at 100 | `?page=0&size=50`; `size` max 100 | `{"items": [...], "page": 0, "size": 50, "totalElements": 123}` | Current for units, occupancy history and vendors |

Rules:

- **Current (SOC-50).** No list endpoint returns a bare JSON array. A bare array cannot add paging
  later without a breaking change. Short lists that are not paged yet, such as gate entry points,
  a member's meeting notices and a handover's pack versions, are `{items, nextCursor}` with
  `nextCursor` always `null`. `ApiConventionsIT.noGetRouteReturnsABareArray` checks every `GET`
  route. The one exception is `GET /api/v1/gate/sync`, the gate device feed, whose position is the
  last operation's `cursor` that the tablet stores ([gate](gate.md)); changing it needs a gate app
  release, tracked under "Not done" in [SOC-50](../tasks/SOC-50.md).
- **Current.** Cursors are opaque. Clients must not parse them. The server orders by a stable key
  with the record ID as tie-breaker, and the cursor holds the key of the last item returned. A
  `nextCursor` of `null` means there are no more items. A cursor that the server did not issue
  returns `400 SOC-400-VALIDATION`.

| Endpoint | Order |
|---|---|
| `GET /api/v1/audit-log` | Chain position |
| `GET /api/v1/memberships` | Membership type, then request time, then ID. Phones are still in clear (SOC-142). |
| `GET /api/v1/membership-requests/pending` | Request time, then ID |
| `GET /api/v1/societies/{id}/first-secretary-candidates` | Request time, then ID |
| `GET /api/v1/documents` | Newest first: creation time, then ID |
| `GET /api/v1/document-folders` | Name (ignoring case), then ID |

Open PR #39 uses a fourth list shape, `{items, page, size, hasMore}`. It should use one of the two
shapes above before it merges.

## 5. Errors

- **Current.** Every error returns `Content-Type: application/problem+json` (RFC 9457) with the
  real HTTP status. A failure is never returned as `200` with a status field in the body (DNC-05).
- **Current.** The body has `type`, `title`, `status`, `detail`, `instance`, `code`, `traceId` and,
  for field validation, `errors[]` with `field` and `message`.
- **Current (SOC-50).** `traceId` is also sent as the `X-Trace-Id` response header and is in every
  log line of the request. A valid W3C `traceparent` header supplies it; otherwise the server makes
  one. Support finds the request in the logs by it.
- **Current (SOC-50).** An unhandled exception returns `500 SOC-500-INTERNAL` with a generic detail
  and no stack trace, SQL or personal data; the cause is logged with the trace ID. Framework errors
  (unknown path, wrong method, unparsable body, a path variable of the wrong type, a missing header)
  keep their real status with a catalogue code.
- Never put stack traces, SQL, phone numbers or other personal data in any member.

### Error code catalogue

`platform.error.ProblemCode` is the one catalogue. Codes have the form `SOC-<status>-<SLUG>`. A
module may add a suffix after a shared slug to give detail, for example `SOC-404-NOT-FOUND-PAYOUT`.
Clients match on the shared slug. `type` is `https://errors.societix.dev/<slug>` for the shared slug.

| Shared code | Status | Meaning |
|---|---|---|
| `SOC-400-VALIDATION` | 400 | A field, parameter, header or cursor is invalid, or the body has an unknown field. `errors[]` lists the fields. |
| `SOC-401-UNAUTHENTICATED` | 401 | Missing, invalid or expired token. |
| `SOC-403-FORBIDDEN` | 403 | The caller's role may not perform this action, or the token is stale. |
| `SOC-404-NOT-FOUND` | 404 | The record or path does not exist, or the record is outside the caller's scope. |
| `SOC-405-METHOD-NOT-ALLOWED` | 405 | The path does not accept this method. |
| `SOC-406-NOT-ACCEPTABLE` | 406 | The `Accept` header asks for a type the endpoint cannot return. |
| `SOC-409-STALE-VERSION` | 409 | `expectedVersion` (or `If-Match`) does not match the current version. |
| `SOC-409-INVALID-TRANSITION` | 409 | The record's state does not allow this command. |
| `SOC-409-IDEMPOTENCY-CONFLICT` | 409 | The `Idempotency-Key` was already used with a different request or by another caller. |
| `SOC-409-MAKER-CHECKER` | 409 | The checker is the same person as the maker. |
| `SOC-409-CONFLICT` | 409 | Another conflict, such as a duplicate unit label. |
| `SOC-413-PAYLOAD-TOO-LARGE` | 413 | The request body is too large. |
| `SOC-415-UNSUPPORTED-MEDIA-TYPE` | 415 | The body is not `application/json`. |
| `SOC-429-RATE-LIMITED` | 429 | Too many requests. A `Retry-After` header gives the wait in seconds. |
| `SOC-500-INTERNAL` | 500 | Unexpected fault. |
| `SOC-503-SERVICE-UNAVAILABLE` | 503 | A required dependency is down and the request fails closed. |

A status with no catalogue entry keeps its real status and the code `SOC-<status>-REQUEST`.

Not yet on the catalogue: the gate codes (`SOC-404-GATE-VISIT`, `SOC-409-GATE-DECISION`) and the
meeting codes (`SOC-404-MEETING`, `SOC-409-MEETING`, `SOC-422-NOTICE-PERIOD`,
`SOC-422-NOTICE-POLICY-REQUIRED`), which merged before this convention. Their handlers already send a
`traceId`; moving them to catalogue codes, including the two `422`s, is a follow-up for their owners.

Status choices: field validation is `400`, not `422`. Maker equals checker is `409`, not `422`.

Codes changed in SOC-50:

| Old code | Where | Code now |
|---|---|---|
| `SOC-400-REQUEST` | Generic `400` from `ResponseStatusException` | `SOC-400-VALIDATION` |
| `SOC-400-PAYOUT` | Invalid payout request | `SOC-400-VALIDATION-PAYOUT` |
| `SOC-400-FINANCIAL-STATEMENT` | Reversed date range | `SOC-400-VALIDATION-FINANCIAL-STATEMENT` |
| `SOC-403-PAYOUT-AUTH` | Payout caller has no valid society user | `SOC-403-FORBIDDEN` |
| `SOC-404-PAYOUT` | Payout not found | `SOC-404-NOT-FOUND-PAYOUT` |
| `SOC-409-PAYOUT` | Every payout conflict | `SOC-409-MAKER-CHECKER`, `SOC-409-INVALID-TRANSITION-PAYOUT`, `SOC-409-IDEMPOTENCY-CONFLICT` or `SOC-409-STALE-VERSION` |
| `SOC-503-REQUEST` | Other `503` from `ResponseStatusException` | `SOC-503-SERVICE-UNAVAILABLE` |

The vendor endpoints (SOC-112) use `SOC-400-VALIDATION-VENDOR`, `SOC-404-NOT-FOUND-VENDOR`,
`SOC-409-INVALID-TRANSITION-VENDOR` and the shared codes. The vendor-bill endpoints (SOC-113) use
`SOC-400-VALIDATION-VENDOR-BILL`, `SOC-404-NOT-FOUND-VENDOR-BILL`,
`SOC-409-INVALID-TRANSITION-VENDOR-BILL` and the shared codes.
The poll endpoints (SOC-167) use
`SOC-400-VALIDATION-POLL`, `SOC-404-NOT-FOUND-POLL`, `SOC-409-INVALID-TRANSITION-POLL` and the shared codes.
The e-voting endpoints (SOC-162) use `SOC-400-VALIDATION-RESOLUTION`, `SOC-404-NOT-FOUND-RESOLUTION`,
`SOC-404-NOT-FOUND-BALLOT`, `SOC-409-INVALID-TRANSITION-RESOLUTION`, `SOC-403-FORBIDDEN-BALLOT` (not on
the frozen roll), `SOC-409-CONFLICT-BALLOT` (already voted, or a commitment already used),
`SOC-409-INVALID-TRANSITION-BALLOT` (outside the voting window) and the shared codes.

The copilot answer endpoint (SOC-181) uses `SOC-400-VALIDATION-COPILOT-ANSWER` and
`SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT` (with `Retry-After`, when the question's access-log row
cannot be written within the answer deadline).

New codes are added to `ProblemCode` and this table in the same PR that introduces them.

## 6. Concurrency

- **Current (SOC-50).** Every state-changing command carries the version it was based on. A command
  with a body takes `expectedVersion` in the body; a command without a body takes an `If-Match`
  header (`If-Match: "3"`, `3` or `W/"3"`). It is required: without it the command returns
  `400 SOC-400-VALIDATION`. A mismatch returns `409 SOC-409-STALE-VERSION` and changes nothing.
- **Current.** Every resource that a command changes returns its `version` (memberships return
  `authorizationVersion`). The database raises it on every change, including changes made by
  another path, such as a payout approval revoked by a bank account change.

| Command | Version |
|---|---|
| `POST /api/v1/payouts/{id}/approve`, `POST /api/v1/payouts/{id}/execute` | `If-Match`: the payout's `version` |
| `POST /api/v1/vendors/{id}/bank-revisions/{rid}/approve` | `If-Match`: the revision's `version` |
| `PATCH /api/v1/vendors/{id}`, `POST /api/v1/vendors/{id}/deactivate` | `expectedVersion`: the vendor's `version` |
| `PUT /api/v1/units/{id}`, `PUT /api/v1/units/{id}/lifecycle` | `expectedVersion`: the unit's `version` |
| `PUT /api/v1/bank-accounts/{id}/signatories` | `expectedVersion`: the account's `version` (a handover's signatory change advances it too) |
| `POST /api/v1/vendor-contracts/{id}/termination` | `expectedVersion`: the contract's `version` |
| `POST /api/v1/documents/{id}/versions` | `expectedVersion`: the document's `version`, the number of its newest version |
| `POST /api/v1/membership-requests/{id}/approve`, `PUT /api/v1/memberships/{id}/roles`, `PUT /api/v1/memberships/{id}/suspension` | `expectedVersion`: the membership's `authorizationVersion` |
| `POST /api/v1/membership-requests/{id}/reject`, `POST /api/v1/societies/{sid}/membership-requests/{id}/appoint-first-secretary` | `If-Match`: the membership's `authorizationVersion` |

Not versioned, by design: creates (they take `Idempotency-Key` or are unique by nature),
`PUT /api/v1/me/contact-phone` (it copies the verified phone from the caller's own token, so there
is no lost update), `POST /api/v1/audit-log/verification` (it changes nothing), and the inbox read
markers `POST /api/v1/me/notifications/{id}/read` and `POST /api/v1/me/notifications/read-all`
(idempotent by nature; see [notifications](notifications.md)). The archived
`423` response for conflicts is not used.

The following gate commands also omit `If-Match` and `expectedVersion` by design.
Paths are relative to `/api/v1`.

| Command | Why a retry is safe |
|---|---|
| `POST /gate/visits/{id}/holds` and `POST /gate/holds/{id}/release` | A visit has at most one open hold. Releasing a hold preserves the first release. |
| `POST /units/{id}/vehicles` and `DELETE /units/{id}/vehicles/{vehicleId}` | Active registrations are unique within the society. Retirement is final and returns outstanding tags. |
| `PUT /units/{id}/vehicles/{vehicleId}/tags/{tagId}` and `POST .../tags/{tagId}/return` | The client chooses the tag ID. A different tag cannot replace it and a return is final. |
| `POST /parking-areas` and `POST /parking-areas/{id}/slots:bulk` | Area names and slot labels within each area are unique. Bulk creation skips existing labels. |
| `POST /parking-areas/{id}/retire` and `POST /parking-slots/{id}/retire` | A retired area or slot cannot reopen. |
| `POST /parking-allotments` and `POST /parking-allotments/{id}/release` | Identical open allotments are reused. Overlaps fail and a release cannot be changed. |

## 7. Idempotency

- **Current (SOC-50).** `POST /api/v1/payouts`, `POST /api/v1/payouts/{id}/approve`,
  `POST /api/v1/payouts/{id}/execute`, `POST /api/v1/assets`, `POST /api/v1/asset-categories`,
  `POST /api/v1/vendors`,
  `POST /api/v1/vendors/{id}/bank-revisions`, and (SOC-165) `POST /api/v1/document-folders`,
  `POST /api/v1/documents` and `POST /api/v1/documents/{id}/versions` require an `Idempotency-Key`
  header (1 to 200 characters). A missing key returns `400 SOC-400-VALIDATION`.
- **Current.** The first successful response is stored in `idempotency_record` (V24), in the same
  transaction as the business change, with a SHA-256 hash of the caller, the path variables and the
  body, and the original status, body and `Location` header. Records are per society.
- **Current.** Same key, same caller and same request: the original status, body and `Location`
  are returned with `Idempotent-Replayed: true`, so a client that lost a `201` can still follow the
  resource URL, and nothing happens twice. A replayed approval returns the
  approval's response even after the payout has moved on.
- **Current.** Same key with a different request or another caller:
  `409 SOC-409-IDEMPOTENCY-CONFLICT`.
- **Current.** A command that fails stores nothing, so the same key can be retried after a fix.
- **Planned.** Other creates (a society, a membership request) are unique by nature and take no key
  yet. Stored responses are not purged yet; a retention period is open.
- Webhooks and outbox consumers are idempotent by provider event ID or outbox event ID
  (see [events](events.md)).

## 8. Request bodies

- **Decision. Current (SOC-50).** Unknown fields are rejected with `400 SOC-400-VALIDATION` and an
  `errors[]` entry naming the field (`spring.jackson.deserialization.fail-on-unknown-properties`). A
  misspelt field must not be silently dropped, and a client must not think it set a value that the
  server ignored. Webhook payloads are read as raw JSON and are not affected. `ApiConventionsIT`
  covers it.
- **Current.** Field names are `lowerCamelCase`. Enum values are `UPPER_SNAKE` strings.

## 9. Dates, times and money

- **Current.** A calendar date is an ISO-8601 `LocalDate` (`2026-11-23`) and means a date in the
  society's local calendar. Examples: `payoutDate`, and `from`/`to` on the financial statements.
- **Current.** An instant is ISO-8601 in UTC (`2026-11-23T04:30:00Z`). Never a locale string or
  epoch milliseconds.
- **Current (SOC-23).** Each society stores an IANA `timezone` (default `Asia/Kolkata`). Dates are
  society-local `LocalDate`s and instants are UTC: code gets "today" and due dates from
  `platform.jobs.BusinessCalendar` (`today`, `dateOf`, `dueDate`), never from the server clock or
  `LocalDate.now()`. Due dates, reminders and interest use the society's local date (PLT-07).
- **Current (SOC-23).** A recurring job claims each (society, job kind, occurrence) in `job_run`
  through `platform.jobs.JobRuns` before it works, using the society-local date as the occurrence
  key for daily work. A job whose effect must happen once records success with
  `JobRuns.succeedWith(claim)` in the same transaction as the effect (its ledger posting, outbox event
  or message). That call locks the occurrence and checks the claim still holds it, so a run whose
  lease ran out and was taken over rolls its effect back, and a takeover waits and then skips. The scheduler wakes at 02:00 in `SOCIETIX_JOBS_ZONE` (default `Asia/Kolkata`).
- **Current.** Money is an integer number of paise in a field ending in `Minor`
  (`netAmountMinor: 116000` is ₹1,160.00). Never a float. All v1 amounts are INR, so no
  `currency` field is sent.

## 10. Success statuses and async work

- **Current.** `200` for reads and commands that finish now; `201 Created` for creates, with a
  `Location` header; `204 No Content` when there is no body.
- **Current.** `202 Accepted` when the work is not finished, for example a membership request
  (`PENDING`) or a payout execute (`SUBMITTED`).
- **Target (SOC-111, SOC-25).** A `202` response says where to check progress: a `Location` header or a
  status link to a resource that can be read. Report runs follow this (Planned, SOC-25). Today a
  payout execute has no status link, because no payout `GET` exists yet (Planned, SOC-111).
- **Target (SOC-54).** Every `Location` header resolves to a working `GET` (PLT-09). Two do not
  today: `POST /api/v1/societies` points to `/api/v1/societies/{id}`, and `POST /api/v1/payouts`
  points to `/api/v1/payouts/{id}`. SOC-54 adds a test that follows every `201` `Location`.

## 11. Files

- **Current (SOC-52).** A file is uploaded through `/api/v1/uploads` and then attached to the record
  that owns it. It is downloaded only through that record, for example
  `GET /api/v1/tickets/{id}/attachments/{fileId}`: that endpoint checks the caller's access and
  returns a grant that expires in 5 minutes. There are no public or permanent file URLs, and no
  list returns file contents (PLT-04). See [private files](files.md). The first owning endpoint is
  `GET /api/v1/documents/{id}/download` ([society documents](documents.md), SOC-165); ticket
  attachments (SOC-221) and bill documents (SOC-101) follow.
- Private file grants record the requesting member and file in the [access log](access-log.md).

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
| Role list includes `RESIDENT` | Roles are `PLATFORM_ADMIN`, `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT`, `GUARD`, `AUDITOR`, `FACILITY_MANAGER`, `ACCOUNTANT` (`Role.java`); see [capabilities.md](capabilities.md) |
| `ETag` + `If-Match`, `423` on conflict | §6: `expectedVersion` or `If-Match`, `409 SOC-409-STALE-VERSION` |
| OpenAPI published at `/v3/api-docs` or `/api/v1/openapi.json` | Built (SOC-7): `/api/v1/openapi.json`, signed-in callers only; see [openapi.md](openapi.md) |
