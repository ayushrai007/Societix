# SOC-13 — Data isolation with Row-Level Security (RLS)

Prompt: [SOC-13](../codegen/prompts/backend/SOC-13-data-isolation-with-row-level-security-r.md).
Delivery record: [delivery/tasks/SOC-13.md](../delivery/tasks/SOC-13.md).
API contract: [request society context](../api/request-tenancy.md).

## What SOC-13 requires

Tenant-owned tables carry `tenant_id` and PostgreSQL RLS policies that filter by the current society,
and that society is set from the JWT on each request. If code forgets to filter, the database still
hides other societies' rows.

Acceptance criteria:

1. A request for society A returns zero rows from society B.
2. A query with no society set returns zero rows (fail-closed).
3. An automated test proves cross-society reads are blocked.

## What already existed

- SOC-10 ([PR #13](https://github.com/ayushrai007/Societix/pull/13)): `tenant_id` and enabled, forced
  RLS on `society`, with a regex-guarded policy so a missing or malformed `app.tenant_id` exposes no
  rows. The application connects as `societix_app`, which is not a superuser, has no `BYPASSRLS`,
  and owns no tables, so the policies apply to the application's own queries.
- Later migrations (outbox V4/V5, membership V9, notifications V10, ledger V11, vendor payouts V12)
  use the same
  fail-closed policy on every tenant table, each with its own cross-tenant tests.
- SOC-11/SOC-12: `MembershipAuthorizationFilter` checks each token's `tenantId` and authorization
  version against the current membership row.

What was missing: nothing bound the verified `tenantId` to the request's database work. Each service
method called `TenantSql.setTenant(societyId)` by hand, and controllers parsed the claim themselves.
Any code path that took a society ID from request input could have set a different society.

## What this task adds

- `RequestTenantContext` (`platform.tenancy`): the request's verified society. Only
  `MembershipAuthorizationFilter` binds it, after the membership check passes, and the filter
  removes it in a `finally` block when the request ends.
- `RequestTenantTransactionListener`: Spring Boot registers it on the transaction manager. Every
  transaction that starts during a society-scoped request runs
  `set_config('app.tenant_id', <society>, true)` first. If that fails, the transaction is rolled
  back and the request fails.
- `TenantSql.setTenant` now only confirms the transaction's society during a society-scoped request
  and throws `AccessDeniedException` (403) for any other society. Outside a request (jobs, outbox
  handlers, onboarding) it binds explicitly as before.
- `TenantSql.setOperatorTenant` is used by platform-administrator operations that name a society
  (society creation, first-secretary candidates and appointment). A platform administrator who is
  also a member of one society can still act on the named society. Any other caller asking for a
  different society is refused.
- `MembershipAdministrationController` reads the society from `RequestTenantContext.require()`
  instead of parsing the token claim.
- The SOC-105 financial-statement endpoints (trial balance, P&L, balance sheet), merged from
  `master` while this task was in review, follow the same path: `FinancialStatementController`
  reads the society from `RequestTenantContext.require()`, and `FinancialStatementService` confirms
  it with `TenantSql.setTenant` instead of running its own `set_config`. Report results and reader
  roles are unchanged. To allow this across Modulith boundaries, `platform.tenancy` and `TenantSql`
  are exposed as named interfaces.
- The SOC-106 vendor-payout endpoints (request, approve, execute), also merged from `master` during
  review, follow the same path: `PayoutController` reads the society from
  `RequestTenantContext.require()` instead of the token claim (the acting user still comes from the
  `userId` claim), and `PayoutService` confirms it with `TenantSql.setTenant` instead of running its
  own `set_config`. `confirmProviderExecution` is not a user request: it runs with no request society,
  so the same `TenantSql.setTenant` call binds the society of the verified provider confirmation
  explicitly. Payout states, roles, idempotency, and results are unchanged.
- No Flyway migration: every tenant table on `master` (V2–V12) already has `tenant_id` with forced,
  fail-closed RLS.

## Acceptance criteria to verification

| Criterion | Verification |
|---|---|
| 1. Request for society A returns zero rows from B | `RequestTenantIsolationIT.requestForSocietyAReturnsZeroRowsFromSocietyB` (unfiltered SQL through the real filter chain), `RequestTenantIsolationIT.societyAEndpointsCannotReadOrChangeSocietyBMembers` (production `/api/v1/memberships` and suspension endpoints) |
| 2. No society set returns zero rows | `RequestTenantIsolationIT.requestWithoutAVerifiedSocietyReturnsZeroTenantRows`, `RequestTenantTransactionListenerTest.transactionWithoutARequestSocietyIsLeftUnboundSoRlsFailsClosed`, existing `SocietyMembershipRlsIT` (empty and malformed context) |
| 3. Automated cross-society test | `RequestTenantIsolationIT`, run by `./mvnw verify` in CI |
| Body or path society cannot override the token | `RequestTenantIsolationIT.societyInRequestPathCannotOverrideVerifiedToken`, `RequestTenantIsolationIT.societyInRequestBodyCannotOverrideVerifiedToken`, `TenantSqlTest` |
| Financial statements are bound to the token society | `FinancialStatementIT.statementRequestsAreBoundToTheVerifiedTokenSocietyAndCannotBeRetargeted` (society B in query parameters and body still returns only A's figures), `FinancialStatementIT.memberOfTenantACannotReadTenantBStatements` |
| Payouts are bound to the token society | `PayoutIT.payoutRequestCannotBeRetargetedToAnotherSociety` (society B's payout ID in the approve/execute path returns `404` for society A; service calls naming society B inside society A's request are refused with `AccessDeniedException`; society B's payout is unchanged), `PayoutIT.payoutTablesFailClosedAndIsolateSocieties` |
| No leak across requests or pooled connections | `RequestTenantIsolationIT.societyContextDoesNotLeakAcrossRequestsOrPooledConnections` (single-connection pool, same backend PID), `MembershipAuthorizationFilterTest.verifiedSocietyIsUnboundEvenWhenTheRequestFails`, `RequestTenantContextTest` |
| Invalid, stale, or missing society fails closed | `MembershipAuthorizationFilterTest.staleSocietyTokenIsDeniedBeforeAnyTenantIsBound`, `MembershipAuthorizationFilterTest.malformedTenantClaimIsDenied`, `TenantSqlTest.inASocietyRequestAnUnboundTransactionIsDenied` |
| Platform-administrator operations keep working | `RequestTenantIsolationIT.platformAdminWithOwnSocietyCanStillOperateOnTheSocietyItNames`, existing `SocietyOnboardingIT`, `MembershipServiceIT` |

The prompt's privacy test (data that must auto-delete is gone) has no subject here: SOC-13 adds no
stored data. The change logs nothing; no society IDs or personal data are written to logs.

## Out of scope

SOC-40, SOC-31, SOC-140, SOC-105, and SOC-106 are separate tasks. The only SOC-105 and SOC-106
changes are that their financial-statement and payout endpoints use the request society, as
described above; no SOC-105 or SOC-106 feature is added or changed.
