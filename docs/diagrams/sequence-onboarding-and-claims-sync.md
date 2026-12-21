# Membership onboarding, approval and claims sync

A resident applies to a society, the society's secretary approves, and the outbox pushes the new
roles to Firebase as custom claims. Until the app refreshes its ID token, the old token is rejected,
because `MembershipAuthorizationFilter` compares the token's `authorizationVersion` with the
membership row. Details: [membership onboarding API](../api/membership-onboarding.md).

```mermaid
sequenceDiagram
    autonumber
    actor R as Resident app
    actor S as Secretary app
    participant FB as Firebase Authentication
    participant API as Backend (platform.identity)
    participant DB as PostgreSQL
    participant P as OutboxPoller
    participant H as FirebaseClaimsSyncHandler

    R->>FB: Phone sign-in
    FB-->>R: ID token (verified phone_number, no society yet)
    R->>API: POST /api/v1/onboarding/membership-requests {societyId, membershipType, unitApplication}
    API->>DB: upsert identity_account (phone encrypted), insert society_membership PENDING, insert unit_application
    API-->>R: 202 Accepted, PENDING

    S->>API: GET /api/v1/membership-requests/pending
    API->>DB: society_membership PENDING with unit_application (RLS: secretary's society)
    API-->>S: pending requests
    S->>API: POST /api/v1/membership-requests/{membershipId}/approve {roles, unitId?}
    Note over API,DB: One transaction with app.tenant_id set
    API->>DB: society_membership APPROVED, roles, authorization_version + 1
    API->>DB: society_unit (new or reactivated), unit_occupancy
    API->>DB: insert outbox platform.membership.claims.sync {membershipId}
    API-->>S: 200 approved membership

    loop every societix.outbox.poll-delay-ms (3 s)
        P->>DB: due events of each society
        P->>H: platform.membership.claims.sync
        H->>DB: read society_membership, identity_account, platform_admin_account (FOR UPDATE)
        H->>FB: Admin SDK setCustomUserClaims {tenantId, userId, roles, authorizationVersion}
        H->>DB: society_membership.claims_sync_version = authorization_version
    end

    R->>API: GET /api/v1/onboarding/status?societyId=...
    API->>DB: authorization_version, claims_sync_version
    API-->>R: APPROVED, claimsSyncPending false, tokenRefreshRequired true
    R->>FB: force-refresh ID token
    FB-->>R: ID token with tenantId, roles, authorizationVersion
    R->>API: protected call, for example GET /api/v1/units
    API->>DB: MembershipAuthorizationFilter: token version = society_membership.authorization_version
    API-->>R: 200
```

Role changes (`PUT /api/v1/memberships/{membershipId}/roles`) and suspensions
(`PUT /api/v1/memberships/{membershipId}/suspension`) take the same path from step 9: they raise
`authorization_version` and append the same event. A membership change returns `503` when Firebase
Admin is not configured, so no event is written that could never be delivered.
