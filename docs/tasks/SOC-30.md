# SOC-30 — Notification service with channel adapters

## Delivery

Added a public Platform API for modules to enqueue resident notifications as the
`notification.requested` outbox event with one explicit `channelKey`. SOC-21 dispatches only to the
selected registered adapter. The in-app adapter persists a resident inbox item in a tenant-scoped,
RLS-protected table. WhatsApp supports an opt-in Meta Cloud API transport and approved two-variable
template configuration. It resolves recipients through SOC-11's tenant-scoped identity and
membership tables, keeps provider failures sanitized for the outbox retry path, and durably tracks
provider attempts outside the outbox transaction. Signed Meta status callbacks reconcile ambiguous
submissions; retries suppress duplicate POSTs while a result is unknown. The request carries the SOC-11 identity ID (`userId`),
never the membership ID or a phone number.

## Touched files

- `backend/src/main/java/com/societix/platform/notification/package-info.java`
- `backend/src/main/java/com/societix/platform/notification/NotificationRequest.java`
- `backend/src/main/java/com/societix/platform/notification/NotificationService.java`
- `backend/src/main/java/com/societix/platform/notification/NotificationChannel.java`
- `backend/src/main/java/com/societix/platform/notification/ResidentContactResolver.java`
- `backend/src/main/java/com/societix/platform/notification/internal/InAppNotificationChannel.java`
- `backend/src/main/java/com/societix/platform/notification/internal/NotificationRequestedHandler.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppNotificationChannel.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppGateway.java`
- `backend/src/main/java/com/societix/platform/notification/internal/StubWhatsAppGateway.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppCloudApiGateway.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppDeliveryStateStore.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppStatusWebhookController.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppWebhookSignatureVerifier.java`
- `backend/src/main/java/com/societix/platform/notification/internal/WhatsAppCloudApiConfiguration.java`
- `backend/src/main/java/com/societix/platform/notification/internal/UnconfiguredResidentContactResolver.java`
- `backend/src/main/java/com/societix/platform/notification/internal/MembershipResidentContactResolver.java`
- `backend/src/main/java/com/societix/platform/notification/internal/ResidentContactConfiguration.java`
- `backend/src/main/resources/application.yml`
- `backend/src/main/resources/db/migration/V10__create_resident_notifications.sql`
- `backend/src/test/java/com/societix/NotificationServiceIT.java`
- `backend/src/test/java/com/societix/NotificationRequestedHandlerTest.java`
- `backend/src/test/java/com/societix/NotificationServiceTest.java`
- `backend/src/test/java/com/societix/platform/notification/internal/StubWhatsAppGatewayTest.java`
- `backend/src/test/java/com/societix/WhatsAppNotificationChannelTest.java`
- `backend/src/test/java/com/societix/platform/notification/internal/WhatsAppCloudApiGatewayTest.java`
- `backend/src/test/java/com/societix/platform/notification/internal/WhatsAppCloudApiDeliveryIT.java`
- `backend/src/test/java/com/societix/platform/notification/internal/WhatsAppStatusWebhookControllerTest.java`
- `backend/src/test/java/com/societix/platform/notification/internal/WhatsAppWebhookSignatureVerifierTest.java`
- `backend/src/test/java/com/societix/FlywayMigrationTest.java`
- `docs/api/events.md`

## Acceptance criteria and tests

1. A module can request `notify resident X`: `NotificationServiceIT.moduleRequestIsDispatchedFromOutboxIntoResidentInbox` verifies the public request creates an outbox row.
2. In-app delivery works and configured WhatsApp sends an approved template: existing in-app integration tests verify inbox persistence; `WhatsAppCloudApiGatewayTest.sendsApprovedTemplateWithTenantResolvedRecipientAndEventCorrelation` verifies Cloud API request format and event correlation. An unconfigured tenant contact resolver or disabled provider fails visibly through the outbox retry path.
3. Outbox-driven sending: `NotificationServiceIT.moduleRequestIsDispatchedFromOutboxIntoResidentInbox` verifies the notification is absent before dispatch and appears after `OutboxEventProcessor` processes the event.
4. Replay safety: `NotificationServiceIT.inAppAdapterDoesNotCreateDuplicateInboxItemWhenInvokedTwice` calls the in-app adapter twice and verifies its unique constraint / `ON CONFLICT` path creates only one row.
5. Tenant isolation: `NotificationServiceIT.residentNotificationsAreIsolatedByTenant`, `tenantCannotInsertNotificationForAnotherTenant`, and `notificationTableFailsClosedWithoutTenantAndWithMalformedTenant` verify cross-tenant reads and writes plus missing and malformed tenant contexts under the app runtime role.
6. Tenant binding: `NotificationServiceIT.notificationRequestCannotRebindAnExistingTenantTransaction` verifies a request for another society is rejected without changing the current transaction's tenant setting.
7. Migration safety: `FlywayMigrationTest.residentNotificationMigrationCreatesForcedRlsAndInboxIndex` checks migration history, columns, policy, forced RLS, and the inbox index.
8. Unknown event channel: `NotificationRequestedHandlerTest.unknownChannelKeyFailsInsteadOfSilentlyDroppingTheEvent` verifies malformed or stale outbox messages fail for retry rather than being acknowledged.
9. WhatsApp provider failure and privacy: `WhatsAppCloudApiGatewayTest.providerFailureIsSanitizedAndDoesNotLogCredentialsRecipientOrMessage` verifies provider errors are sanitized and sensitive values do not appear in captured output; `invalidResolvedPhoneFailsWithoutCallingProvider` verifies invalid contacts fail closed.
10. SOC-11 contact lookup: `NotificationServiceIT.whatsappContactLookupDecryptsOnlyAnApprovedResidentInTheActiveSociety` and `whatsappContactLookupRejectsPendingMemberships` verify decryption only for an approved resident in the active tenant and rejection of pending or cross-tenant membership.
11. Ambiguous provider outcomes: `WhatsAppCloudApiDeliveryIT.acceptedPostWithLostResponseIsNotSentAgainAndCallbackResolvesIt` proves durable `SUBMITTING` state suppresses a duplicate POST after timeout, and status callback correlation resolves the attempt. `WhatsAppStatusWebhookControllerTest` verifies signature enforcement and callback correlation.

## Verification

The pre-review-fix head passed `./mvnw verify` on Java 25.0.2 with Docker available (87 tests).
For the review fix, the focused WhatsApp unit suite passed on Java 25.0.2 (6 tests). The new
Testcontainers delivery-state integration tests compile but could not run in this environment
because no Docker socket is available. The Cloud API request uses a mock HTTP server; live provider
delivery requires credentials and an approved Meta template.

## Decisions and limits

- The request API takes an explicit `societyId` so the caller can propagate the current society into
  the outbox event. If a tenant context is already present, the service rejects a mismatch before it
  writes; only an unbound transaction may be initialized from the request.
- Each request names exactly one `channelKey`; the handler does not broadcast to all adapters.
- The inbox uniqueness constraint is `(tenant_id, event_id)`. The WhatsApp delivery-state row is
  keyed the same way and commits independently before provider I/O. Ambiguous submissions remain
  `SUBMITTING` until a signed callback resolves them; retries never blindly resend. Callback
  correlation is not provider idempotency, so absent callbacks leave events parked for operator
  reconciliation.
- Live Cloud API transport, signed status callbacks, durable submission state, and approved-template
  request formatting are implemented as part of
  SOC-30. `MembershipResidentContactResolver` joins SOC-11's `society_membership` and
  `identity_account`, requires an approved resident membership under the active tenant, and decrypts
  `phone_number_cipher` in memory. No phone number is copied into an event or new table.
- The notification migration is V10, following SOC-11 migration V9 on master. PR #17 now owns
  `V11__create_ledger.sql`; merge this PR before #17 so Flyway applies V10 before V11. Applying V10
  after a database advances to V11 fails with out-of-order migrations disabled. See
  [database migrations](../database-migrations.md).

## Local run and verification

With Docker available, run the full suite from `backend/`:

```bash
./mvnw verify
```

The Testcontainers integration tests use PostgreSQL 18 and the application's non-superuser runtime
role. `NotificationServiceIT` covers dispatch, idempotency, RLS, and tenant binding.

## Configuration and environment

WhatsApp is disabled by default. To enable it, configure `SOCIETIX_WHATSAPP_ENABLED`,
`SOCIETIX_WHATSAPP_GRAPH_API_VERSION`, `SOCIETIX_WHATSAPP_PHONE_NUMBER_ID`,
`SOCIETIX_WHATSAPP_ACCESS_TOKEN`, `SOCIETIX_WHATSAPP_TEMPLATE_NAME`, and
`SOCIETIX_WHATSAPP_TEMPLATE_LANGUAGE`, `SOCIETIX_WHATSAPP_WEBHOOK_VERIFY_TOKEN`, and
`SOCIETIX_WHATSAPP_WEBHOOK_APP_SECRET`. The approved template must contain two body placeholders
for title and message body. The SOC-11 phone-encryption key (`SOCIETIX_PHONE_ENCRYPTION_KEY`) and an approved resident
membership are also required for delivery to succeed.

Keep the access token in the secret manager in deployed environments. Meta's `/messages` endpoint
and template payload format are documented in the [WhatsApp Business Platform overview](https://developers.facebook.com/documentation/business-messaging/whatsapp/overview/).

## Migration rollout and rollback

V10 is additive: it creates the inbox table, forced RLS policy, grants, and lookup index. Deploy the
application with Flyway enabled so V10 applies before notification requests are accepted. Roll back
by reverting the application release while leaving V10 in place; do not drop the table or roll back
the migration, because a later version may already have written inbox rows.

## Evidence

- No endpoint was added; other modules use the public `NotificationService` API.
