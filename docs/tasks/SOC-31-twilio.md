# Trialing Societix notifications with Twilio

Twilio uses the existing `NotificationService.notifyResident` entry point. Request
`whatsapp` to exercise WhatsApp followed by SMS if Twilio rejects the submission
or reports a delivery failure. Request `sms` to exercise SMS directly. Use an
approved resident in the relevant society with a verified phone number.
An `in-app` request stops at the inbox when that write succeeds.

A backend caller can queue a trial notification with the approved resident's
identity UUID and society UUID.

```java
UUID eventId = notificationService.notifyResident(new NotificationRequest(
        societyId, residentId, NotificationChannel.WHATSAPP, "Trial notice", "Hello from Societix"));
```

Use `NotificationChannel.SMS` for a direct SMS trial. The returned UUID is
available immediately. The outbox worker submits the message asynchronously.

## SMS API simulation

Set `SOCIETIX_TWILIO_ENABLED=true` and `SOCIETIX_TWILIO_TEST_CREDENTIALS=true`
on a test deployment. Supply the Twilio **test** Account SID and Auth Token via
`SOCIETIX_TWILIO_ACCOUNT_SID` and `SOCIETIX_TWILIO_AUTH_TOKEN`. Set
`SOCIETIX_TWILIO_SMS_FROM=+15005550006`. Leave the Twilio WhatsApp sender empty.
Simulation mode requires this exact sender at startup. Twilio simulates API acceptance with these credentials. The attempt appears
as `SENT` in the test database. No SMS reaches a phone, and Twilio sends no delivery callback.

## Trial delivery to a handset

Configure the backend with `SOCIETIX_TWILIO_ENABLED=true` and
`SOCIETIX_TWILIO_TEST_CREDENTIALS=false`. Inject the trial account's live Account SID and Auth
Token as environment secrets. Set `SOCIETIX_TWILIO_PUBLIC_BASE_URL` to the backend's publicly
reachable HTTPS origin without a trailing slash. The proxy must preserve the callback URL.

- **SMS trial:** Set `SOCIETIX_TWILIO_SMS_FROM` to an SMS-capable Twilio number. Trial recipients
  must meet the verification and destination rules in the Twilio Console.
- **WhatsApp Sandbox:** Enable the Sandbox and join it from the handset. Set
  `SOCIETIX_TWILIO_WHATSAPP_SANDBOX=true` and `SOCIETIX_TWILIO_WHATSAPP_FROM=+14155238886`. The backend requires
  that Sandbox sender when the flag is enabled. Leave `SOCIETIX_TWILIO_WHATSAPP_CONTENT_SID` blank. Send free-form notices
  during the 24-hour customer-service window after messaging the Sandbox. The Sandbox does
  not accept custom templates.
- **Registered WhatsApp sender:** Keep `SOCIETIX_TWILIO_WHATSAPP_SANDBOX=false`. Set
  `SOCIETIX_TWILIO_WHATSAPP_FROM` to the registered sender and set
  `SOCIETIX_TWILIO_WHATSAPP_CONTENT_SID` to an approved template with title and body in variables
  `1` and `2`. Confirm the sender and any Messaging Service requirements on the Twilio account
  before rollout.

For an SMS-only trial, leave `SOCIETIX_TWILIO_WHATSAPP_FROM` blank to keep the existing Meta
WhatsApp configuration. If a Twilio WhatsApp sender is set, disable Meta WhatsApp before starting
the backend. SMS uses the existing stub when Twilio is disabled or its SMS sender is blank.
India domestic SMS needs a DLT-registered alphanumeric sender and matching approved content.
That work is tracked under [SOC-31](../jira/backlog.md#soc-31--channel-fallback-and-delivery-logging).

Compare the outbox event ID with `notification_delivery_attempt` under the resident's tenant.
`SENT` means provider acceptance. A signed delivery callback records `DELIVERED`. A `read`
callback also records `DELIVERED` until GOV-02 tracks it separately. A confirmed WhatsApp failure
queues an outbox event to send SMS using the original event ID. A retryable SMS rejection
backs off through the normal outbox schedule, with at most three SMS attempts.

## Acceptance criteria and tests

| SOC-31 criterion | Twilio coverage |
|---|---|
| A failed channel escalates | `TwilioStatusWebhookControllerTest.signedUndeliveredCallbackRecordsFailure` and `WhatsAppCloudApiDeliveryIT.twilioFailureRetriesRateLimitedSmsAndIgnoresDuplicateAndForeignCallbacks` |
| Delivery attempts are logged | `WhatsAppCloudApiDeliveryIT.twilioFailureRetriesRateLimitedSmsAndIgnoresDuplicateAndForeignCallbacks` and `twilioPendingResidentFailsAndOutboxTransactionCommits` |
| Repeated events do not send duplicates | The same fallback integration test replays the callback, retries one rate-limited SMS, confirms exactly one accepted SMS, and checks that late callbacks preserve both terminal states |
| Callback authentication and privacy | `TwilioStatusWebhookControllerTest` covers signatures and status mappings, `TwilioStatusWebhookIT` exercises a signed form through Spring Security, and `TwilioMessagingGatewayTest.ambiguousProviderFailureDoesNotExposePrivateData` checks sanitized errors and logs |
