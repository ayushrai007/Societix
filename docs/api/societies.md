# Society onboarding API

`POST /api/v1/societies` creates one Society tenant. This endpoint requires a verified Firebase ID
token whose Societix `roles` custom claim contains `PLATFORM_ADMIN`. The caller-controlled
`X-Admin-Role` header is ignored and must never be used as authentication or authorization.

Society creation is off unless `SOCIETIX_SOCIETY_CREATION_ENABLED=true`. When it is off,
`POST /api/v1/societies` is denied for every caller. The same flag also opens
`/actuator/metrics/**` to platform administrators; when it is off, metrics are denied too
(PLT-17 plans to separate the two).

The per-request check that the flag used to wait for is now built (SOC-11):
`MembershipAuthorizationFilter` checks a platform administrator's current account status and
authorization version against Societix data on every request. Enable the flag only in an
environment where platform administrators are expected to create societies.

Request:

```http
POST /api/v1/societies
Authorization: Bearer <Firebase ID token>
Content-Type: application/json

{"name":"Maple Residency","address":"12 MG Road, Pune","state":"MH","timezone":"Asia/Kolkata"}
```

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

## Known gaps (planned)

- There is no `GET /api/v1/societies/{id}` yet, although the `Location` header of a successful
  create points to it. Planned (SOC-54, PLT-09): add the read endpoint and a test that follows
  every `201` `Location` header.
