# Outbox dispatch and retry

Business code writes an event to `outbox` in the same transaction as its state change
(`OutboxWriter`, ADR-0008). A scheduled poller then hands each due event to its handlers. Details:
[events](../api/events.md) and [outbox and scheduled jobs](../jira/design/outbox-and-scheduled-jobs.md).

```mermaid
sequenceDiagram
    autonumber
    participant S as Scheduler (fixed delay, 3 s)
    participant P as OutboxPoller
    participant DB as PostgreSQL
    participant E as OutboxEventProcessor
    participant H as Handler(s) for the event type
    participant F as OutboxFailureRecorder

    S->>P: poll()
    P->>DB: ShedLock lock societixOutboxDrain in shedlock (one instance at a time)
    P->>DB: SELECT tenant_id FROM outbox_pending_tenants(batch) (SECURITY DEFINER, queue reader role)
    loop each society, at most 10 events per society and 100 per run
        P->>DB: due event ids (processed_at and failed_at null, next_attempt_at <= now)
        loop each event
            P->>E: process(societyId, eventId)
            Note over E,DB: New transaction with app.tenant_id = societyId
            E->>DB: SELECT ... FROM outbox WHERE id = ? FOR NO KEY UPDATE SKIP LOCKED
            alt no handler registered for event_type
                E-->>P: exception
            else
                loop each handler
                    E->>DB: INSERT outbox_handler_receipt (tenant_id, event_id, handler_key) ON CONFLICT DO NOTHING
                    opt receipt is new
                        E->>H: handle(message)
                    end
                end
                E->>DB: UPDATE outbox SET processed_at = now()
                E-->>P: done (commit)
            end
            opt handler or processor failed (rolled back)
                P->>F: recordFailure(societyId, eventId)
                F->>DB: attempts + 1, next_attempt_at = now + min(256, 2^attempts) s
                F->>DB: failed_at = now when attempts reach 10 (parked)
            end
        end
    end
```

- A receipt commits with the handler's work, so a handler runs at most once per event even when a
  later handler for the same event fails and the event is retried.
- A parked event (`failed_at` set) is not retried. An event type with no handler is parked after 10
  attempts; `treasury.payout.*` events are in that state until SOC-24 and SOC-111.
