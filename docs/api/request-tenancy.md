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
- Choosing a society and listing one's societies (`/api/v1/session/**`, `/api/v1/me/memberships`).
  See [choosing a society](#choosing-a-society).
- Health endpoints, which read no tenant data.

Background work (scheduled jobs and outbox handlers) never runs inside a request. It sets
`app.tenant_id` explicitly in each transaction, one society at a time.

## Choosing a society

A person may belong to several societies (SOC-15, RES-01). Their token speaks for one of them, the
selected society, which the server stores in `identity_account.selected_society_id`.

- **Design.** The Firebase token stays society-scoped: its `tenantId` claim names the selected society
  and carries that membership's roles and authorization version. Switching society is a server-side
  selection, `POST /api/v1/session/society`, followed by a claims rewrite and a token refresh. A
  claims map for every society was ruled out because a long-lived token would then carry roles in
  societies the person is not using.
- **Validation.** `MembershipAuthorizationFilter` accepts a token only when its `tenantId` is the
  person's selected society and the membership there is approved at the token's authorization
  version. A token naming any other society, even one where the person is approved, is refused with
  `403`. The selection endpoint accepts only a society where the verified caller holds an approved
  membership, and the society ID in its body is checked against that, never trusted on its own
  (DNC-06).
- **Who selects.** The first approval selects that society. After that only the person changes it.
  Approval, suspension or rejection elsewhere leaves it alone; outbox claims syncs for a membership
  outside the selected society mark it synchronized without touching the token.
- **Listing societies.** `GET /api/v1/me/memberships` reads the caller's memberships across
  societies through `identity_memberships(identity)`, a narrow `SECURITY DEFINER` function owned by
  the outbox queue-reader role. It returns only the rows of the identity the server passes, which is
  always the verified caller's.
  Each membership's `unitLabels` lists the units the member lives in or looks after now (an open
  stay) and the units they own today (SOC-17), so an owner who lives elsewhere still sees their flat.

`/api/v1/session/**` and `/api/v1/me/memberships` are outside the filter, like onboarding, because
they act before a token speaks for a society. They take the person from the verified token subject.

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

For checks on one unit (dues, visitors, tickets), see [unit-scoped authorization](authorization.md) (SOC-19).
