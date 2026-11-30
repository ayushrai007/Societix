# Outbox event contracts

The Postgres outbox is the platform's asynchronous event transport. Producers write event rows in
the same transaction as their business action; registered handlers are at-least-once and must be
idempotent. This catalogue records the payload shape and handler contract shared between modules.

## `notification.requested`

**Producer:** `platform.notification.NotificationService.notifyResident`  
**Handler key:** `platform-notification-requested-v1`  
**Purpose:** deliver one notification request through its explicitly selected channel.

Payload:

```json
{
  "residentId": "SOC-11 identity ID / userId claim UUID",
  "channelKey": "in-app | whatsapp",
  "title": "string",
  "body": "string"
}
```

The outbox row supplies the `societyId` and stable event ID. `channelKey` names exactly one
registered adapter; the handler does not fan out across channels. The event ID is passed to the
selected adapter as its stable delivery key. The in-app adapter stores at most one inbox row per
`(tenant_id, event_id)`; the database uniqueness constraint and RLS protect that effect. WhatsApp is
disabled by default: the stub throws without logging message content, so the dispatcher retries and
eventually parks the event instead of marking an undelivered notification as processed.

The title and body are persisted in the outbox and, for in-app delivery, in `resident_notification`.
Do not put secrets, phone numbers, or unnecessary personal data in event content, and do not log the
message body.

When WhatsApp is enabled, the adapter resolves the resident's E.164 number by joining the active
society's approved resident membership to its SOC-11 identity account while the outbox processor's
tenant-scoped transaction is active. It decrypts `phone_number_cipher` in memory using
`PhoneNumberProtector`, sends the configured approved template with two body parameters (title and
body), and includes the outbox event ID as `biz_opaque_callback_data` for delivery-status correlation.
The provider token, phone number, and message content are not logged. Missing, pending, suspended,
or non-resident memberships fail closed and remain retryable.
