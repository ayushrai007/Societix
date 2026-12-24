# Payout maker-checker and execution

A treasurer requests a payout, a different committee member approves it, and a treasurer hands it
to the payment aggregator. The payout becomes `EXECUTED` and the journal is posted only when a
verified provider confirmation arrives. No adapter calls the payment aggregator yet (SOC-111), so
payouts stop at `SUBMITTED` today. Details: [payout API](../api/payouts.md).

```mermaid
sequenceDiagram
    autonumber
    actor T as Treasurer (maker)
    actor C as Committee member (checker)
    participant API as Backend (treasury.PayoutService)
    participant DB as PostgreSQL
    participant PA as Payment aggregator adapter (planned)

    T->>API: POST /api/v1/payouts, Idempotency-Key {vendorReference, payoutDate, base, GST, TDS}
    API->>DB: insert vendor_payout REQUESTED (unique per Idempotency-Key)
    API->>DB: insert payout_action REQUESTED, outbox treasury.payout.requested
    Note over DB: audit trigger appends PAYOUT_REQUESTED to audit_log
    API-->>T: 201 REQUESTED

    C->>API: POST /api/v1/payouts/{id}/approve, Idempotency-Key
    alt checker is the maker
        API-->>C: 409 (the database trigger also refuses it)
    else different user
        API->>DB: vendor_payout APPROVED, checker_id, payout_action APPROVED
        API->>DB: outbox treasury.payout.approved, audit PAYOUT_APPROVED
        API-->>C: 200 APPROVED
    end

    T->>API: POST /api/v1/payouts/{id}/execute, Idempotency-Key
    API->>DB: an OPEN accounting_period covers payout_date, payout ledger accounts active
    alt not approved or no open period
        API-->>T: 409
    else
        API->>DB: vendor_payout SUBMITTED, payout_action SUBMITTED
        API->>DB: outbox treasury.payout.submitted, audit PAYOUT_SUBMITTED
        API-->>T: 202 SUBMITTED (no money confirmed)
    end

    Note over PA: SOC-111: consumes treasury.payout.submitted and calls the PA payout API
    PA->>API: PayoutService.confirmProviderExecution(tenantId, confirmation) after a verified webhook
    API->>DB: net amount matches, payout is SUBMITTED
    API->>DB: insert ledger_transaction + balanced ledger_entry rows (Dr expense, Dr GST input, Cr TDS payable, Cr bank)
    API->>DB: vendor_payout EXECUTED with provider_reference, payout_action EXECUTED
    API->>DB: outbox treasury.payout.executed, audit LEDGER_POSTED and PAYOUT_EXECUTED
```

A retried request with the same `Idempotency-Key` returns the payout's current state and changes
nothing. `treasury.payout.*` events have no consumer yet: with polling on they retry and are then
parked (SOC-24, SOC-111).
