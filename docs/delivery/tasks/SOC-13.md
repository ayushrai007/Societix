# SOC-13 — Request society context for row-level security

Binds the society from the verified sign-in token to every database transaction of a request, so
PostgreSQL RLS applies per request. Requirements, prior state, and acceptance mapping are in
[tasks/SOC-13.md](../../tasks/SOC-13.md); the API contract is
[api/request-tenancy.md](../../api/request-tenancy.md).

## Touched files and modules

Changes are inside the `platform` Modulith module, except the SOC-105 financial-statement and
SOC-106 payout endpoints in `treasury`, which move onto the request society.

- `backend/src/main/java/com/societix/platform/tenancy/RequestTenantContext.java`: the request's
  verified society (thread-bound, closed when the request ends).
- `backend/src/main/java/com/societix/platform/tenancy/RequestTenantTransactionListener.java`: sets
  `app.tenant_id` transaction-locally at the start of every transaction in a society-scoped request.
- `backend/src/main/java/com/societix/platform/security/MembershipAuthorizationFilter.java`
  (SOC-11/SOC-12 area): binds the `tenantId` claim after the existing membership check passes.
- `backend/src/main/java/com/societix/platform/identity/domain/TenantSql.java`: confirms instead of
  replacing the request society; adds `setOperatorTenant` for platform-administrator operations.
- `backend/src/main/java/com/societix/platform/identity/api/MembershipAdministrationController.java`:
  reads the society from `RequestTenantContext`.
- `backend/src/main/java/com/societix/platform/identity/internal/MembershipService.java` and
  `backend/src/main/java/com/societix/platform/society/internal/SocietyOnboardingService.java`:
  platform-administrator operations use `setOperatorTenant`.
- `backend/src/main/java/com/societix/platform/tenancy/package-info.java` and the `@NamedInterface`
  on `TenantSql`: expose the request society and the confirm-only check to other modules.
- `backend/src/main/java/com/societix/treasury/api/FinancialStatementController.java` and
  `backend/src/main/java/com/societix/treasury/internal/FinancialStatementService.java` (SOC-105):
  read the society from `RequestTenantContext` and confirm it with `TenantSql.setTenant` instead of
  parsing the claim and running `set_config`.
- `backend/src/main/java/com/societix/treasury/api/PayoutController.java` and
  `backend/src/main/java/com/societix/treasury/internal/PayoutService.java` (SOC-106): the same
  change for payout request, approve, and execute. Provider confirmation, which has no request
  society, binds the confirmation's society explicitly through `TenantSql.setTenant`.
- Tests: `RequestTenantIsolationIT`, `RequestTenantContextTest`,
  `RequestTenantTransactionListenerTest`, `TenantSqlTest`, and new cases in
  `MembershipAuthorizationFilterTest`, `FinancialStatementIT`, and `PayoutIT`.
- Docs: `docs/api/request-tenancy.md`, `docs/api/membership-onboarding.md`,
  `docs/api/financial-statements.md`, `docs/api/payouts.md`,
  `docs/standards/coding-standards.md` (§10), `docs/standards/getting-started.md` (§9).

## Verification

From `backend/`, with Java 25 and a running Docker daemon: `./mvnw -B verify`. The focused command
is in [getting-started §9](../../standards/getting-started.md#9-run-the-tests).

`RequestTenantIsolationIT` starts the application against the PostgreSQL 18 Testcontainer as the
non-superuser runtime role, with a one-connection pool so a leaked setting would be seen by the next
request on the same backend. Its probe endpoints are test-only and run SQL with no tenant filter of
their own.

## Configuration, decisions, and limits

- No Flyway migration, dependency, or configuration change. All tenant tables on `master` (V2–V12)
  already have `tenant_id` and forced, fail-closed RLS.
- The binding is a Spring `TransactionExecutionListener` rather than a request-wide transaction, so
  existing `@Transactional` boundaries, read-only flags, and `REQUIRES_NEW` behavior are unchanged.
- Onboarding, the signed WhatsApp webhook, health endpoints, and platform-administrator operations
  have no token society and keep choosing the society explicitly. Background jobs and outbox
  handlers keep binding per transaction.
- Code that runs raw `set_config('app.tenant_id', ...)` itself can still change the setting; review
  should reject that on request paths.
- Intended reviewers: Ayush (`ayushrai007`) and Shree (`ssharan100`). Two reviews are required for
  RLS and security changes. Shree owns the SOC-11/SOC-12 filter this change extends.
