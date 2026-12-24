# Context and containers

One Spring Boot program serves every client. It writes business state and its events to PostgreSQL
in one transaction (transactional outbox, ADR-0008); there is no message broker. Firebase signs
users in; the backend validates Firebase ID tokens and keeps roles and memberships in its own
database. Only the modules with code are shown. Governance, gate, copilot, privacy and migration
exist as empty module packages.

## Context

```mermaid
flowchart LR
    resident([Resident or guard])
    committee([Secretary, treasurer, committee member, auditor])
    padmin([Platform admin])
    app[Client apps<br/>not built yet]
    backend[Societix backend<br/>Spring Boot modular monolith]
    firebase[Firebase Authentication<br/>phone sign-in, ID tokens, custom claims]
    whatsapp[WhatsApp Cloud API<br/>off unless SOCIETIX_WHATSAPP_ENABLED]
    pa[Payment aggregator<br/>planned, no adapter yet]

    resident --> app
    committee --> app
    padmin --> app
    app -- "sign in" --> firebase
    app -- "HTTPS /api/v1 with Firebase ID token" --> backend
    backend -- "JWKS to validate tokens, Admin SDK sets custom claims" --> firebase
    backend -- "template messages" --> whatsapp
    whatsapp -- "POST /webhooks/whatsapp status callbacks" --> backend
    backend -. "payouts handed over at SUBMITTED (SOC-111)" .-> pa
```

## Containers and modules

```mermaid
flowchart TB
    subgraph backend[Societix backend, one JVM]
        direction TB
        security[platform.security<br/>Firebase JWT, MembershipAuthorizationFilter, onboarding rate limit]
        tenancy[platform.tenancy<br/>request society, SET LOCAL app.tenant_id]
        identity[platform.identity<br/>/api/v1/onboarding, /api/v1/memberships, /api/v1/units]
        society[platform.society<br/>/api/v1/societies]
        notification[platform.notification<br/>in-app inbox, WhatsApp channel, /webhooks/whatsapp]
        audit[platform.audit<br/>/api/v1/audit-log]
        jobs[platform.jobs<br/>daily due-work job]
        outbox[platform.outbox<br/>OutboxWriter, OutboxPoller, handlers]
        treasury[treasury<br/>/api/v1/payouts, /api/v1/ledger]
    end
    pg[(PostgreSQL 18 + pgvector<br/>forced RLS on app.tenant_id<br/>outbox, shedlock, audit_log)]
    redis[(Redis 8.2<br/>onboarding rate-limit counters)]

    security --> tenancy
    identity --> outbox
    treasury --> outbox
    outbox --> identity
    outbox --> notification
    backend --> pg
    security --> redis
```

- Every request runs in a transaction that has set `app.tenant_id` to the society in the verified
  token ([request tenancy](../api/request-tenancy.md)). A query without it sees no tenant rows.
- The application connects as `societix_app`, which cannot bypass row-level security. Flyway runs as
  the owner role ([database migrations](../database-migrations.md)).
- `OutboxPoller` and the daily job take ShedLock locks in the `shedlock` table, so only one instance
  runs each at a time.
