# SOC-24 — Event type registry: no event without a consumer

Merge state: **Open**, not merged. Owner: Ayush. Built by Aditya on 2026-12-20 so it does not wait.

## What was built

- `platform.outbox.EventTypeDeclaration` describes one event type: its schema version, owner module,
  delivery (`CONSUMED`, `AUDIT_ONLY` or `AWAITING_CONSUMER`) and consumer handler keys.
- Each module that writes events declares them in an `EventTypeDeclarations` bean in its `internal`
  package: `NotificationEventTypes`, `IdentityEventTypes` and `TreasuryEventTypes`.
- `EventTypeRegistry` collects the declarations and rejects a type declared twice.
- `OutboxWriter.append` refuses an unregistered type.
- `OutboxEventProcessor` refuses at startup a handler for an unregistered type, or one whose key is
  not a declared consumer. It acknowledges an `AUDIT_ONLY` event with no handler. `CONSUMED` and
  `AWAITING_CONSUMER` events with no handler still retry and are parked.
- `docs/api/events.md` has the registry table, and `EventTypeRegistryTest` keeps the two equal.

## Acceptance criteria

| Criterion | Where it is met |
|---|---|
| Every emitted event type is registered with its owner and consumers or `AUDIT_ONLY` | The three declaration classes; `EventTypeRegistryTest.everyTypeTheCodeWritesIsRegistered` scans every `new OutboxEvent(...)` in `src/main/java` |
| A unit test fails when code emits an unregistered type or the registry and `docs/api/events.md` differ | `everyTypeTheCodeWritesIsRegistered` and `theRegistryMatchesTheEventsPage`; at runtime `OutboxEventTypeIT.anUnregisteredTypeIsNeverWritten` |
| `treasury.payout.requested`, `.approved` and `.executed` are `AUDIT_ONLY` and no longer parked; `treasury.payout.submitted` is never `AUDIT_ONLY` | `payoutEventsAreRecordsExceptTheHandOffToTheAggregator`, `OutboxEventTypeIT.anAuditOnlyEventIsAcknowledgedWithoutAHandler` and `theAggregatorHandOffIsNeverAcknowledgedWithoutItsHandler` |
| `platform.membership.claims.sync` is documented in `docs/api/events.md` | Its registry row and its existing section |

`OutboxEventTypeIT.everyDeclaredConsumerIsARunningHandler` also checks that each `CONSUMED` type's
declared handler keys are the handler beans that run.

## Notes for other PRs

- PR #39 (SOC-164) writes 13 new event types and adds acknowledging handlers for them. After this PR
  merges, those types must be declared in its module's `EventTypeDeclarations`, or the writer refuses
  them. Types that only need a record can become `AUDIT_ONLY` and drop their acknowledging handler.
- No migration: the registry lives in code.
