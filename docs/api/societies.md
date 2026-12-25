# Society onboarding API

`POST /api/v1/societies` creates one Society tenant. This endpoint requires a verified Firebase ID
token whose Societix `roles` custom claim contains `PLATFORM_ADMIN`. The caller-controlled
`X-Admin-Role` header is ignored and must never be used as authentication or authorization.

Society creation is off unless `SOCIETIX_SOCIETY_CREATION_ENABLED=true`. When it is off,
`POST /api/v1/societies` is denied for every caller. Metrics have their own flag,
`SOCIETIX_METRICS_ENABLED`, since SOC-43 (see
[`../standards/configuration.md`](../standards/configuration.md)).

The per-request check that the flag used to wait for is now built (SOC-11):
`MembershipAuthorizationFilter` checks a platform administrator's current account status and
authorization version against Societix data on every request. Enable the flag only in an
environment where platform administrators are expected to create societies.

Request:

```http
POST /api/v1/societies
Authorization: Bearer <Firebase ID token>
Content-Type: application/json

{"name":"Maple Residency","address":"12 MG Road, Pune","state":"MH","accountingPeriodMode":"MONTHLY","timezone":"Asia/Kolkata"}
```

`accountingPeriodMode` is optional: `MONTHLY` (the default), `ANNUAL` or `MANUAL`. The same transaction
creates the current financial year's accounting periods in that mode; `MANUAL` creates none. The choice
can be changed later for future financial years only. See [accounting periods](accounting-periods.md).

Societix validates the Firebase token signature, issuer, audience, and expiry. The Firebase `sub`
remains the Firebase UID; Societix custom claims use `userId`, `tenantId`, `roles`, and
`authorizationVersion`. Claims are set by Societix's trusted backend only. The response is
`201 Created`, includes a `Location: /api/v1/societies/{id}` header, and returns the society `id`,
`name`, `address`, two-letter uppercase `state` and `timezone`. Missing or invalid fields return
`400 application/problem+json` with code `SOC-400-VALIDATION`. Missing/invalid credentials return
`401`; an authenticated caller without `PLATFORM_ADMIN` returns `403`.

`timezone` is optional and defaults to `Asia/Kolkata`. It must be a region-based IANA zone such as
`Asia/Kolkata` or `Europe/London`; a fixed offset (`+05:30`), an abbreviation (`IST`) or `UTC` is
refused with `400 SOC-400-VALIDATION`, because a society's dates follow its region's calendar (SOC-23).
Every date the society sees, such as a due date, is a calendar date in this zone; instants stay UTC.
A database trigger also refuses a zone PostgreSQL does not know.

The first platform administrator must be provisioned through a restricted operator process. There
is no public endpoint or request header that can grant the platform administrator role.

## Reading a society

`GET /api/v1/societies/{id}` returns the same `id`, `name`, `address` and `state` (SOC-54). A
platform administrator may read any society. Any other caller may read only the society of their
verified token; every other id, existing or not, returns `404 application/problem+json`, so an id
reveals nothing. Missing or invalid credentials return `401`.

The `Location` header of a successful create points here. Every MockMvc integration test follows the
`Location` of each `201` it receives, as the same caller, and fails if it does not return `200`
(`LocationFollower`). `POST /api/v1/payouts` is excepted until SOC-111 adds its read endpoint.
