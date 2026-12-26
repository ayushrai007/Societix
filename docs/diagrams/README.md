# Current diagrams

These diagrams show what is built on `master`. Each names the shipped endpoints and tables, so a
reader can find the code. Where a diagram and the code disagree, the code wins; fix the diagram in
the PR that changes the behaviour. Diagrams in [`../archive/`](../archive/README.md) are historical
and are labelled so.

| Diagram | What it shows |
|---|---|
| [Context and containers](context-and-containers.md) | The clients, the one Spring Boot backend and its modules, PostgreSQL, Redis, Firebase and WhatsApp. There is no message broker. |
| [Membership onboarding, approval and claims sync](sequence-onboarding-and-claims-sync.md) | A resident applies, a secretary approves, the outbox pushes Firebase custom claims, and the app refreshes its token. |
| [Payout maker-checker and execution](sequence-payout-maker-checker.md) | A treasurer requests a payout, a different committee member approves it, it is submitted to the payment aggregator, and the confirmation posts the journal. |
| [Outbox dispatch and retry](sequence-outbox-dispatch-and-retry.md) | The ShedLock poller drains due events per society, records handler receipts, and retries with backoff until an event is parked. |
| [Audit chain verification](sequence-audit-verification.md) | Triggers append hash-chained entries; an auditor downloads a checkpoint and later verifies the chain against it. |

## Entity-relationship diagrams

The ERD is generated from the Flyway migrations, one file per module, in [`erd/`](erd/):
[identity and units](erd/platform-identity.md), [society](erd/platform-society.md),
[outbox and jobs](erd/platform-outbox-and-jobs.md), [notifications](erd/platform-notification.md),
[audit](erd/platform-audit.md), [amenities](erd/amenities.md), [copilot](erd/copilot.md), [gate](erd/gate.md), [governance](erd/governance.md), [helpdesk](erd/helpdesk.md), [idempotency](erd/platform-idempotency.md) and
[treasury](erd/treasury.md).

`backend/src/test/java/com/societix/ErdDiagramIT.java` runs every migration on an empty PostgreSQL,
reads tables, columns and keys from the catalog, and compares the result with these files. CI fails
when they differ. After a schema change, regenerate them from `backend/`:

```bash
SOCIETIX_ERD_WRITE=true ./mvnw verify -Dtest=none -Dit.test=ErdDiagramIT -Dsurefire.failIfNoSpecifiedTests=false
```

A new table must be given a module in `ErdDiagramIT.MODULES`; the test fails until it is.

## Module state diagrams

State diagrams for modules that are not on `master` yet live with their module's API page and are
added in the PR that builds the module. The review register names them: GATE-14 (gate operations),
HD-06 (helpdesk tickets), AMN-06 (amenity bookings), PRK-05 (parking), VEN-04 (vendor work orders)
and GOV-09 (meetings and resolutions). Link each one here when it lands.

## Rendered PDFs

The PDFs that were in `docs/artifacts/pdf/` were removed in SOC-8: their HTML sources were never
committed, so they could not be regenerated, and they pre-dated the current design. They remain in
the git history (commit `73e4715`).
