# Request society context (tenancy)

Every society-scoped API request runs against the database as exactly one society: the one named by
the verified sign-in token. PostgreSQL row-level security (RLS) then hides every other society's
rows, even if application code forgets a `WHERE tenant_id = ?` filter. See
[SOC-13](../tasks/SOC-13.md).

## Where the society comes from

1. Spring Security validates the Firebase ID token.
2. `MembershipAuthorizationFilter` checks the token's `userId`, `tenantId`, and
   `membershipAuthorizationVersion` (or `authorizationVersion`) claims against the current
   `society_membership` row. The membership must be `APPROVED` and the version must match.
3. Only after that check passes, the filter binds the `tenantId` claim as the request's society.
4. Every database transaction the request starts sets `app.tenant_id` to that society as its first
   statement (`set_config('app.tenant_id', <society>, true)`, the same as `SET LOCAL`). The same
   statement sets `app.actor_identity_id` to the token's verified `userId`, which the audit log uses
   to record the acting membership (SOC-42); it grants nothing.
5. When the request ends, successfully or not, the binding is removed. PostgreSQL discards the
   transaction-local setting at commit or rollback, so a pooled connection carries no society into
   its next use.

The society is never read from a request body, path, query parameter, or header on a
society-scoped request.

## Covered endpoints

Every authenticated endpoint that reads or changes one society's data uses the request society:

- Membership administration (`/api/v1/memberships/**`).
- Membership requests (`GET /api/v1/membership-requests/pending`,
  `POST /api/v1/membership-requests/{membershipId}/approve`,
  `POST /api/v1/membership-requests/{membershipId}/reject`). See
  [membership onboarding](membership-onboarding.md).
- Units (`GET /api/v1/units`, `PUT /api/v1/units/{unitId}`,
  `GET /api/v1/units/{unitId}/occupancy-history`, `PUT /api/v1/units/{unitId}/lifecycle`). See
  [units](units.md).
- Audit log (`GET /api/v1/audit-log`, `GET /api/v1/audit-log/checkpoint`,
  `POST /api/v1/audit-log/verification`). See [audit log](audit-log.md).
- Financial statements (`GET /api/v1/ledger/trial-balance`, `GET /api/v1/ledger/reports/pnl`,
  `GET /api/v1/ledger/reports/balance-sheet`). See [financial statements](financial-statements.md).
- Vendor payouts (`POST /api/v1/payouts`, `POST /api/v1/payouts/{id}/approve`,
  `POST /api/v1/payouts/{id}/execute`). See [vendor payouts](payouts.md).
- Accounting periods (`/api/v1/accounting-periods/**`, `/api/v1/accounting-period-requests/**`) and ledger
  adjustments (`POST /api/v1/ledger/adjustments`). See [accounting periods](accounting-periods.md).

## Responses

| Situation | Result |
|---|---|
| Valid, current society token | The request sees only that society's rows. |
| Request includes a society field in a body, query parameter, or header that the endpoint does not accept as input | A body field that the endpoint does not define is rejected with `400 SOC-400-VALIDATION` ([API conventions](conventions.md) §8). A query parameter or header is ignored. Either way the request uses the token society and cannot read or change another society's rows. |
| An endpoint accepts an explicit society selector and it differs from the token society | `403 Forbidden` (`application/problem+json`) before tenant data is read or changed. |
| Request addresses another society's record by ID (for example a membership ID) | Not found (`404`), as for a record that does not exist; the record is not changed. |
| Token with a missing, malformed, stale, or unapproved society | `403 Forbidden` before any handler runs. |
| Authenticated request with no society (for example a platform administrator without a society membership) | Tenant tables return zero rows (fail-closed). |

## Requests without a token society

These requests have no society bound by the filter, so they choose the society explicitly:

- Onboarding (`/api/v1/onboarding/**`): the applicant has no approved society yet and names the
  society they are applying to. See [membership onboarding](membership-onboarding.md).
- Platform-administrator operations that name a society, such as creating a society or appointing a
  first secretary. A platform administrator who is also a member of one society can still act on the
  society these endpoints name; any other caller asking for a different society is refused.
- The WhatsApp delivery-status webhook, which is authenticated by its signature, not a user token.
- Health endpoints, which read no tenant data.

Background work (scheduled jobs and outbox handlers) never runs inside a request. It sets
`app.tenant_id` explicitly in each transaction, one society at a time.

## Choosing a society (planned, SOC-15)

Today a person can hold only one pending, approved or suspended membership, so the token names exactly one
society. SOC-15 (RES-01) will let one person belong to more than one society. When it does, the
selected society is a choice the server validates for the session: the server checks it against
the caller's current approved membership every time. It is never a trusted request parameter, and
a client-supplied society ID never decides the scope on its own (DNC-06).

## Rules for backend code

- Read the request's society with `RequestTenantContext.require()`, never from the token claim or
  request input directly.
- Do database work inside a transaction (`@Transactional` on the service method). Work outside a
  transaction has no `app.tenant_id` and sees no tenant rows.
- `TenantSql.setTenant(societyId)` only confirms the society during a society-scoped request and
  refuses a different one. It binds explicitly only where no request society exists (jobs, outbox
  handlers, onboarding).
- `TenantSql.setOperatorTenant(societyId)` is reserved for platform-administrator operations that
  target a named society.
