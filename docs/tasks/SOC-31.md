# SOC-31 — Channel fallback and delivery logging

## Delivery

Notification requests now treat `channelKey` as the preferred rung and attempt the remaining
channels in the documented order: in-app → WhatsApp → SMS. A definite send failure advances to the
next rung; an ambiguous external result is retained as `UNKNOWN` and suppresses retries that could
duplicate a message. A signed WhatsApp failure queues a durable request to resume the ladder at SMS.

V14 adds `notification_delivery_attempt`, keyed by tenant, outbox event, and channel. It records an
attempt timestamp and status without storing message content or resident contact details. In-app
delivery records `delivered_at` in the same transaction as its inbox write. WhatsApp submissions are
recorded as `SENT`, then signed provider callbacks set `DELIVERED` and its timestamp or `FAILED`.
Tenant isolation is enforced with forced RLS. The [Twilio provider follow-up](SOC-31-twilio.md)
adds opt-in SMS and WhatsApp delivery with signed status callbacks. SMS uses the fail-closed
stub when Twilio is disabled. India domestic SMS requires the DLT work tracked under SOC-31
in the [backlog](../jira/backlog.md#soc-31--channel-fallback-and-delivery-logging).

## Acceptance criteria and tests

1. **A failed channel escalates to the next:** `NotificationRequestedHandlerTest.failedChannelEscalatesToNextAndStopsAfterSuccess`, `failedWhatsAppEscalatesToSms`, and `WhatsAppCloudApiDeliveryIT.metaFailureAlsoQueuesOneFallbackForAnSmsProvider`.
2. **Delivery attempts are logged:** `NotificationServiceIT.deliveryAttemptIsLoggedWithTimestampAndIsolatedByTenant`, `WhatsAppCloudApiDeliveryIT.twilioFailureRetriesRateLimitedSmsAndIgnoresDuplicateAndForeignCallbacks`, and `FlywayMigrationTest.notificationDeliveryAttemptMigrationCreatesForcedRlsAndUniqueEventChannelKey`.
3. **A repeated event does not send duplicate messages:** `NotificationRequestedHandlerTest.duplicateEventSkipsPreviouslyAttemptedChannels` and `ambiguousExternalOutcomeStopsFallbackAndSuppressesDuplicateSends`.

## Verification

Run from `backend/` with Java 25 and Docker available:

```bash
./mvnw -Dtest=NotificationRequestedHandlerTest,SmsNotificationChannelTest,StubWhatsAppGatewayTest,WhatsAppCloudApiGatewayTest,WhatsAppStatusWebhookControllerTest test
./mvnw -Dit.test=NotificationServiceIT,FlywayMigrationTest verify
```

V14 is applied on `master`. SOC-40 uses V15, SOC-14 uses V16, and SOC-100 part 2 is reserved for V17; later migrations
must use a higher version. For Twilio configuration and verification, see the [trial guide](SOC-31-twilio.md).

A definite temporary rejection (such as WhatsApp HTTP 429) can be retried on subsequent
outbox dispatches when the remaining channels fail. Each channel is capped at three attempts,
with one history row per attempt. Accepted or unresolved external sends suppress replay across
the ladder. An in-app SQL failure rolls back to a savepoint before fallback. The first observed
delivery or read callback sets the delivery timestamp once.
