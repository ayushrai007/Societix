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
Twilio simulates API acceptance with these credentials. The attempt appears
as `SENT` in the test database. No SMS reaches a phone, and Twilio sends no delivery callback.

## Trial delivery to a handset

1. Set `SOCIETIX_TWILIO_ENABLED=true` and `SOCIETIX_TWILIO_TEST_CREDENTIALS=false`.
   Supply the live Account SID and Auth Token from the trial account as environment secrets.
2. Set `SOCIETIX_TWILIO_SMS_FROM` to an SMS-capable Twilio number. Trial SMS
   recipients must meet the verification and destination rules in the Twilio Console.
3. Enable the WhatsApp Sandbox and join it from the test handset. Set
   `SOCIETIX_TWILIO_WHATSAPP_FROM` to the Sandbox number in E.164 format. For a
   free-form message, send the notification within the WhatsApp customer service
   window after messaging the Sandbox. For an approved template using title and
   body, set `SOCIETIX_TWILIO_WHATSAPP_CONTENT_SID` to a compatible Content SID
   with variables `1` and `2`.
4. Set `SOCIETIX_TWILIO_PUBLIC_BASE_URL` to the backend's externally reachable
   HTTPS origin without a trailing slash. Twilio posts to the per-message
   callback URL attached by Societix. Preserve that URL at the proxy.
5. Request an SMS and a WhatsApp notification for the approved test resident.
   Compare the outbox event ID with `notification_delivery_attempt` under the
   resident's tenant. `SENT` indicates provider acceptance. A signed delivery
   or read callback changes the attempt to `DELIVERED`. A confirmed WhatsApp
   failure can create an SMS attempt for the same event.

When enabled with live credentials, Twilio is the primary gateway for both
channels. Leave the Meta integration disabled for a Twilio trial. When Twilio
is disabled, the existing Meta configuration and SMS stub apply.
