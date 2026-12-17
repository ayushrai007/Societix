# Outbox event contracts

The Postgres outbox is the platform's asynchronous event transport. Producers write event rows in
the same transaction as their business action; registered handlers are at-least-once and must be
idempotent. This catalogue records the payload shape and handler contract shared between modules.

## `notification.requested`

**Producer:** `platform.notification.NotificationService.notifyResident`

**Handler key:** `platform-notification-requested-v1`

**Purpose:** deliver one notification request through its preferred channel, escalating on a definite
channel failure.

Payload:

```json
{
  "residentId": "SOC-11 identity ID / userId claim UUID",
  "channelKey": "in-app | whatsapp | sms",
  "title": "string",
  "body": "string"
}
```

The outbox row supplies the `societyId` and stable event ID. `channelKey` is the preferred rung;
the handler attempts channels in `in-app → whatsapp → sms` order starting from that rung, and stops
after the first successful send. A definite send failure advances to the next channel. An ambiguous
external outcome stops escalation and suppresses retries that could duplicate a message. The event
ID is the stable delivery key within Societix. V14 records attempt history under forced RLS,
keyed by tenant, event, channel, and attempt number. Successful in-app writes are logged as
delivered in the same transaction, and the inbox remains unique per `(tenant_id, event_id)`.
WhatsApp and SMS fail closed when their providers are unavailable.

The title and body are persisted in the outbox and, for in-app delivery, in `resident_notification`.
External channels resolve the resident's E.164 number from an approved resident membership in
the active society's transaction and decrypt it in memory. Keep secrets, phone numbers, and
unnecessary personal data out of event content. Provider tokens, phone numbers, and message
content are excluded from application logs.

### Meta WhatsApp Cloud API

The Meta adapter sends the configured approved template with title and body as its parameters.
The signed webhook correlates status through `biz_opaque_callback_data` in the form
`<societyId>:<eventId>`. POST `/webhooks/whatsapp` validates `X-Hub-Signature-256` and its
GET setup challenge uses a separate verify token.

`whatsapp_delivery_attempt` records Meta submission state in a `REQUIRES_NEW` transaction
before the HTTP request. A timeout or provider 5xx leaves the state `SUBMITTING` and suppresses
another send until a provider response, signed webhook, or operator reconciliation resolves the
outcome. A definite provider 4xx can be retried. Meta retains the provider statuses `sent`,
`delivered`, `read`, and `failed` for reconciliation.

### Twilio SMS and WhatsApp

When enabled, Twilio sends SMS and can send WhatsApp through an approved Content template.
Societix flattens whitespace in approved Twilio template variables. Only an explicitly configured
WhatsApp Sandbox can submit free-form WhatsApp messages. Twilio SMS can run alongside Meta
WhatsApp when no Twilio WhatsApp sender is configured.
Twilio correlates delivery through POST `/webhooks/twilio/{channel}/{societyId}/{eventId}`.
The webhook validates `X-Twilio-Signature` against the configured HTTPS callback URL and form
fields and checks the Twilio account SID before touching any delivery attempt. Twilio's callback
URL requests up to two retries for connection failures or HTTP 5xx responses.

| Twilio callback status | Societix attempt |
|---|---|
| `sent` | `SENT` |
| `delivered`, `read` | `DELIVERED` |
| `failed`, `undelivered`, `canceled` | `FAILED` |
| `queued`, `sending`, other statuses | No change |

`DELIVERED` and `FAILED` are terminal. Late callbacks preserve the first terminal status and
the first delivery timestamp. Mapping `read` to `DELIVERED` is interim pending GOV-02.

An accepted submission is `SENT`. A definite client rejection becomes `FAILED` and can trigger
fallback. A 429 is retryable under the existing attempt limit. A 5xx, transport failure, or
unusable success response leaves the outcome `UNKNOWN` and suppresses resubmission.
The event ID is for correlation and local deduplication. Twilio Message creation has no
provider idempotency key. Test-credential submissions omit callbacks. See the
[Twilio trial guide](../tasks/SOC-31-twilio.md) for setup and India SMS limitations.

### `notification.sms-fallback.requested`

A confirmed Meta or Twilio WhatsApp failure records `FAILED` and queues this event in the
same transaction. Repeated callbacks leave the terminal attempt alone and do not queue another
event. The payload contains only `notificationEventId`, the UUID of the original
`notification.requested` event. The handler loads that request under the same society and starts
at SMS using the original event ID for attempts and callbacks. The outbox applies its normal
backoff after a retryable failure. SMS sends remain capped at three attempts.

## `treasury.payout.*`

**Producer:** `treasury.internal.PayoutService`

**Handler key:** none registered yet

**Purpose:** record each SOC-106 vendor payout state change. See [`payouts.md`](payouts.md).

| Event type | Written when |
|---|---|
| `treasury.payout.requested` | A treasurer requests a payout. |
| `treasury.payout.approved` | A different committee member approves it. |
| `treasury.payout.submitted` | A treasurer submits the approved payout for PA execution. No money has moved yet. |
| `treasury.payout.executed` | The PA confirmed the transfer and the ledger journal was posted. |

Payload:

```json
{
  "payoutId": "uuid",
  "status": "REQUESTED | APPROVED | SUBMITTED | EXECUTED",
  "vendorReference": "string",
  "payoutDate": "YYYY-MM-DD",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000,
  "netAmountMinor": 116000,
  "checkerId": "uuid, from approved onward",
  "providerReference": "string, executed only",
  "ledgerTransactionId": "uuid, executed only"
}
```

`treasury.payout.submitted` is the hand-off a future PA payout adapter consumes to call the PA
payout API; that handler must be idempotent by event ID. `treasury.payout.executed` is written only
by `PayoutService.confirmProviderExecution` after verified provider success, so consumers can treat
it as money having reached the vendor. No PA adapter is wired yet.
If mutable ledger prerequisites become unavailable after submission, confirmation remains visibly
failed and emits no `treasury.payout.executed` event; the payout remains `SUBMITTED` for operator
reconciliation.
