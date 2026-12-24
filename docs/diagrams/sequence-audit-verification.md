# Audit chain verification

Database triggers append an entry to `audit_log` for each ledger posting and payout state change.
Each entry's hash covers the previous entry's hash, so changing or removing an entry breaks every
later hash. An auditor keeps a checkpoint outside the database and checks the chain against it
later. Details: [audit log API](../api/audit-log.md).

```mermaid
sequenceDiagram
    autonumber
    participant APP as Backend (treasury, ledger)
    participant DB as PostgreSQL
    actor A as Auditor app
    participant API as Backend (platform.audit)

    APP->>DB: insert ledger_transaction / change vendor_payout.status
    DB->>DB: AFTER trigger inserts audit_log (tenant_id, action, operation_id)
    DB->>DB: BEFORE trigger on audit_log: advisory lock per society, chain_position = last + 1, previous_hash = last entry_hash, entry_hash = sha256(...)
    Note over DB: audit_log rejects UPDATE, DELETE and TRUNCATE, even for the table owner

    A->>API: GET /api/v1/audit-log/checkpoint (role AUDITOR)
    API->>DB: latest audit_log entry of the society (RLS)
    API-->>A: audit-checkpoint.json {tenantId, position, hash} (204 for an empty chain)
    Note over A: keeps the file outside Societix

    A->>API: GET /api/v1/audit-log?after=0
    API-->>A: up to 100 entries {position, action, operationId, recordedAt, previousHash, entryHash}

    A->>API: POST /api/v1/audit-log/verification with the saved checkpoint
    alt checkpoint tenantId is not the request society
        API-->>A: 403
    else
        API->>DB: every audit_log entry of the society in chain_position order
        API->>API: recompute each entry_hash, check previous_hash links and no gaps, compare the hash at the checkpoint position
        API-->>A: 200 {valid, checkpointMatches, firstInvalidPosition, entryCount, headHash}
    end
```
