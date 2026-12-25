# Membership onboarding API

All endpoints require a valid Firebase ID token. The membership application endpoints also accept
users who have not yet been approved by a society. They accept no phone number, user ID, tenant ID,
or roles from request bodies; identity and verified contact data come from the signed token.

## Request membership

```http
POST /api/v1/onboarding/membership-requests
Authorization: Bearer <Firebase ID token>
Content-Type: application/json

{
  "societyId":"<society UUID>",
  "membershipType":"RESIDENT",
  "unitApplication": {
    "proposedUnit": {
      "unitLabel":"B-204", "wing":"East", "floorLabel":"2", "carpetAreaSqft":812.50
    },
    "relationship":"OWNER"
  }
}
```

`membershipType` is `RESIDENT`, `SECURITY_GUARD` or `STAFF`. A resident must provide `unitApplication` with
exactly one of `unitId` (an existing unit) or `proposedUnit` (new unit details), and a `relationship`
of `OWNER` or `TENANT`. A `SECURITY_GUARD` or `STAFF` request must omit `unitApplication`. `STAFF` is
for people the society employs or engages who do not live there, such as an outsourced accountant or
a facility manager (SOC-51). The Firebase token
must contain the verified `phone_number` claim, which is encrypted before being stored as Societix
contact data. A successful request returns `202 Accepted` and a `PENDING` membership. Only one
pending, approved or suspended society membership may exist for a Firebase identity. Rejected applications
remain as history and may reapply to another society.

An unknown society or unit returns `404`; an inactive unit, duplicate active membership, or other
state conflict returns `409`. Invalid membership/unit combinations return `400`. Errors use the
standard `application/problem+json` response.

## Check onboarding and token refresh status

```http
GET /api/v1/onboarding/status?societyId=<society UUID>
Authorization: Bearer <Firebase ID token>
```

The response reports the membership status, whether the Firebase custom-claims update is still
pending, and whether this token's `authorizationVersion` differs from the current membership
version. When claims sync is complete and `tokenRefreshRequired` is true, the client must force
refresh its Firebase ID token before calling protected society APIs.

## First secretary bootstrap

Only an active `PLATFORM_ADMIN` can list resident applicants for a society's first secretary and
appoint that first secretary:

- `GET /api/v1/societies/{societyId}/first-secretary-candidates`
- `POST /api/v1/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary`

This one-time action approves the selected resident and assigns only `SECRETARY`. The database
records that the initial appointment has happened; later platform-admin attempts are rejected.

## Secretary operations

The current society `SECRETARY` can use the endpoints below. They act on the society in the
secretary's verified token only; none of them accepts a society ID. See
[request society context](request-tenancy.md).

- `GET /api/v1/membership-requests/pending?limit=50&cursor=` (a page of `{items, nextCursor}` in
  request order; [API conventions](conventions.md) section 4)
- Pending resident responses include `unitApplication` details (or `null` for unitless guard requests).
- `GET /api/v1/memberships?limit=50&cursor=` to list approved and suspended users with their membership IDs and
  contact numbers
- `POST /api/v1/membership-requests/{membershipId}/approve` with
  `{"roles":["OWNER"],"expectedVersion":0}` for a resident, `{"roles":["GUARD"],"expectedVersion":0}`
  for a security guard, or `{"roles":["ACCOUNTANT"],"expectedVersion":0}` for staff. For a proposed unit, the Secretary may
  add `unitId` to link the application to an existing active or vacant unit, for example
  `{"roles":["OWNER"],"unitId":"<unit UUID>","expectedVersion":0}`. This supports co-owners or an owner and tenant
  applying for the same flat before the first application is approved.
- `POST /api/v1/membership-requests/{membershipId}/reject`
- `PUT /api/v1/memberships/{membershipId}/roles` with the complete replacement role list and
  `expectedVersion`, for example `{"roles":["OWNER","TREASURER"],"expectedVersion":1}`
- `PUT /api/v1/memberships/{membershipId}/suspension` with `{"suspended":true,"expectedVersion":2}`
  or `false`

Every command takes the membership's current `authorizationVersion` (shown in the lists and in each
response): `expectedVersion` in the body, or an `If-Match` header for reject and the first-secretary
appointment, which have no body. An older version returns `409 SOC-409-STALE-VERSION` and changes
nothing; a membership of another society returns `404` (SOC-50).

Every approval, role change, and suspension change increments `authorizationVersion` and appends a
claims-sync event in the same Postgres transaction. Protected requests compare the signed token to
the current RLS-scoped membership row, so an old token is rejected immediately. Role names come
from the SOC-12 `Role` enum (`PLATFORM_ADMIN`, `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`,
`OWNER`, `TENANT`, `GUARD`, `AUDITOR`, and since SOC-51 `FACILITY_MANAGER` and `ACCOUNTANT`); only
`PLATFORM_ADMIN` cannot be assigned to a society membership. What each role may call is in the
generated [capability matrix](capabilities.md).

Role rules, checked at approval and at every role change (`400` otherwise):

- A `SECURITY_GUARD` membership holds only `GUARD`, and a resident never holds `GUARD`.
- A `STAFF` membership holds only `FACILITY_MANAGER` and `ACCOUNTANT`, and gets no unit. A resident
  may also be given either role, for example a resident who manages the facilities.
- `ACCOUNTANT` is never combined with `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER` or `AUDITOR`, so an
  accountant drafts money commands and never approves or executes one. The same rule holds for a
  committee handover: an accountant can't be proposed for a seat (`400`), and a transfer that would
  give one a committee role is refused whole (`409`). The payout and bank-detail approvals also refuse
  the member who made the request.

Resident requests that were already `PENDING` before the unit-application migration have no unit
application and cannot be approved. Before production rollout, reject and resubmit those requests
with unit details, or otherwise resolve them before enabling resident approvals.

## Known limits (planned)

The behaviour above is what is built. These limits are known and planned to change:

- **One society per person.** Only one pending, approved or suspended membership may exist for a Firebase
  identity, so a person who owns flats in two societies cannot join the second one (it returns
  `409`). Planned (SOC-15, RES-01): membership in more than one society, with the selected society
  validated by the server.
- **Phones in clear.** `GET /api/v1/memberships` returns each member's full verified phone number.
  Planned (SOC-142, RES-07): masked by default, with logged, purpose-limited reveals.
- **No display name.** Neither the identity nor the membership stores a name, so the Secretary sees
  only a phone number. Planned (SOC-16, RES-02): a display name and an optional email.

## Contact number update

After a user verifies a replacement phone number with Firebase, the client calls
`PUT /api/v1/me/contact-phone` with the refreshed Firebase ID token and no body. Societix reads the
new verified `phone_number` claim and updates the encrypted contact field. A client cannot set an
arbitrary contact number.

## Rate limits

Onboarding requests use Redis fixed-window limits: 60 requests per source IP per minute and 5
membership submissions per Firebase UID per hour. A limit returns `429 Too Many Requests`; an
unavailable Redis returns `503` so onboarding fails closed. These limits protect Societix APIs; SMS
sending limits must be configured in Firebase because the client sends OTP requests directly there.
