# Outbox event contracts

The Postgres outbox is the platform's asynchronous event transport. Producers write event rows in
the same transaction as their business action; registered handlers are at-least-once and must be
idempotent. This catalogue records the payload shape and handler contract shared between modules.

## Event types and consumers

`OutboxEventProcessor` dispatches each event to the handlers registered for its type. An event type
with no handler fails dispatch, is retried with backoff, and is parked (`failed_at` set) after 10
attempts. Every event type a module writes must appear here with its consumer (PLT-08).

| Event type | Producer | Consumer (handler key) | Status |
|---|---|---|---|
| `notification.requested` | `platform.notification.NotificationService` | `NotificationRequestedHandler` (`platform-notification-requested-v1`) | Consumed |
| `platform.membership.claims.sync` | `platform.identity.internal.MembershipService` | `FirebaseClaimsSyncHandler` (`platform.firebase-membership-claims`) | Consumed |
| `treasury.payout.requested` | `treasury.internal.PayoutService` | No consumer yet | Will be parked after retries |
| `treasury.payout.approved` | `treasury.internal.PayoutService` | No consumer yet | Will be parked after retries |
| `treasury.payout.submitted` | `treasury.internal.PayoutService` | No consumer yet (the PA payout adapter, SOC-111) | Will be parked after retries |
| `treasury.payout.executed` | `treasury.internal.PayoutService` | No consumer yet | Will be parked after retries |

Planned (SOC-24): an event type registry. Each type declares its schema version, owner module and
consumers, or an explicit `AUDIT_ONLY` marker that the processor acknowledges without a handler. A
test fails when code writes a type that is not registered, or when the registry and this page
differ. Until SOC-111 adds consumers, `treasury.payout.requested`, `.approved` and `.executed` get
`AUDIT_ONLY`. `treasury.payout.submitted` never does: it is the hand-off to the payment aggregator, so acknowledging it without a handler would lose the payout. It keeps retrying, is then parked, and SOC-111 replays parked or `SUBMITTED` payouts when it adds the handler.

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
  "body": "string",
  "messageClass": "EMERGENCY | ACTION_REQUIRED | TRANSACTIONAL | COMMUNITY"
}
```

`messageClass` (SOC-33) is set from `NotificationRequest.messageClass`; a request that does not name
one is `TRANSACTIONAL`, and an older event without the field is treated the same way. See
[message classes and quiet hours](#message-classes-and-quiet-hours).

The outbox row supplies the `societyId` and stable event ID. `channelKey` is the preferred rung;
the handler attempts channels in `in-app → whatsapp → sms` order starting from that rung, and stops
after the first successful send. A definite send failure advances to the next channel. An ambiguous
external outcome stops escalation and suppresses retries that could duplicate a message. The event
ID is the stable delivery key. V14 records one row per `(tenant_id, event_id, channel_key)` under
forced RLS; successful in-app writes are logged as delivered in the same transaction, and signed
WhatsApp callbacks update attempt status and delivery time. The in-app inbox remains unique per
`(tenant_id, event_id)`. WhatsApp and SMS fail closed when their providers are unavailable. The SMS
adapter is a provider boundary only; a configured SMS provider and DLT template are not part of
SOC-31.

For live WhatsApp delivery, `whatsapp_delivery_attempt` stores provider submission state in a
`REQUIRES_NEW` transaction before the HTTP request, so it survives outbox-dispatch rollback. A
network timeout or provider 5xx leaves the row in `SUBMITTING`; retries do not send again while the
outcome is ambiguous. A successful provider response or signed status callback resolves the state.
A definite provider 4xx is recorded as `RETRYABLE`. Provider statuses (`sent`, `delivered`, `read`,
`failed`) are retained for reconciliation. The signed webhook correlates a status using
`biz_opaque_callback_data` in the form `<societyId>:<eventId>`. This is correlation, not
provider-side idempotency; if a callback never arrives, the event is parked for operator
reconciliation instead of automatically risking a duplicate send.

The title and body are persisted in the outbox and, for in-app delivery, in `resident_notification`.
Do not put secrets, phone numbers, or unnecessary personal data in event content, and do not log the
message body.

When WhatsApp is enabled, the adapter resolves the resident's E.164 number by joining the active
society's approved resident membership to its SOC-11 identity account while the outbox processor's
tenant-scoped transaction is active. It decrypts `phone_number_cipher` in memory using
`PhoneNumberProtector`, sends the configured approved template with two body parameters (title and
body), and includes the tenant and outbox event IDs as `biz_opaque_callback_data` for delivery-status
correlation. The `/webhooks/whatsapp` POST validates Meta's `X-Hub-Signature-256`; its GET setup
challenge uses a separate configured verify token.
The provider token, phone number, and message content are not logged. Missing, pending, suspended,
or non-resident memberships fail closed and remain retryable.

## Message classes and quiet hours

Built in SOC-33 (PLT-15). Each `notification.requested` event has a message class:

- `EMERGENCY`: safety alerts.
- `ACTION_REQUIRED`: the resident must act, for example approve a visitor.
- `TRANSACTIONAL`: receipts, bills and confirmations.
- `COMMUNITY`: notices and general updates.

Each society has quiet hours, by default 22:00 to 07:00 in the society's time zone
(`society.quiet_hours_start`, `quiet_hours_end`, V31; the time zone is V25). A window may cross
midnight; its start is quiet and its end is not.

| Class | In-app | WhatsApp | SMS |
|---|---|---|---|
| `EMERGENCY` | at once | at once | at once |
| `ACTION_REQUIRED` | at once | at once | at once |
| `TRANSACTIONAL` | at once | after quiet hours | after quiet hours |
| `COMMUNITY` | at once | after quiet hours | after quiet hours |

The in-app inbox makes no sound, so it never waits. How a held message waits:

- **At request.** `NotificationService` writes a held event with `next_attempt_at` at the end of the
  quiet window, so it sits in the outbox until then.
- **At dispatch.** The handler checks again before each WhatsApp or SMS attempt, so a retry or an
  escalation from in-app never messages a resident at night. It throws `OutboxDeferral`; the poller
  rolls the dispatch back and sets `next_attempt_at` to the end of the window without counting an
  attempt.
- **SMS fallback after a failed WhatsApp callback.** Inside quiet hours the fallback is not sent at
  once. It becomes a new `notification.requested` event for SMS, due when quiet hours end, with
  `fallbackOf` naming the original event; a repeated callback adds no second event. The fallback is
  queued only while no channel has a `SENT` or `DELIVERED` attempt and WhatsApp's attempt is `FAILED`.
  The new event still delivers the original notification: its attempts and the provider's dedupe key
  use the `fallbackOf` event, so it and a repeated callback after quiet hours claim the same SMS
  attempt, and only one SMS is sent.

**Late callbacks.** A WhatsApp `failed` callback after `SENT` (the provider accepted the message) is
stored as `FAILED` and starts the SMS fallback. A `failed`, `sent` or other lower callback never
replaces `DELIVERED`, and a delivered message sends no fallback.

**Not built.**

- **Community digest.** Batching `COMMUNITY` messages into one daily digest, with a member opt-in
  for instant delivery, is in SOC-33's description but not its acceptance criteria. It is a
  follow-up.
- **`READ` as its own state (GOV-02, proposed, not decided).** A WhatsApp `read` status is still
  stored as `DELIVERED` in `notification_delivery_attempt` (`whatsapp_delivery_attempt` keeps
  `READ`). If GOV-02 is accepted, a new migration extends V14's status check and the precedence
  becomes `READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN`.
- **Changing quiet hours.** No endpoint changes them yet; the per-society settings registry
  (SOC-53) will.

## `platform.membership.claims.sync`

**Producer:** `platform.identity.internal.MembershipService`

**Handler key:** `platform.firebase-membership-claims` (`FirebaseClaimsSyncHandler`)

**Purpose:** copy a membership's current status, roles and authorization version into the user's
Firebase custom claims, so the next refreshed ID token carries them.

Written in the same transaction as each change that increments the membership's
`authorizationVersion`: approval (including the first-secretary appointment), a role change, a
suspension change, and the suspension of an occupant when a unit is vacated (SOC-14).

Payload:

```json
{
  "membershipId": "uuid"
}
```

The outbox row supplies the `societyId`. The handler does not trust the payload for anything else.
It locks and re-reads the current membership row, so an older event can never restore older
claims. It then sets these claims on the member's Firebase account:

- `userId`: the Societix identity ID.
- `roles`: the membership roles if it is `APPROVED`, plus `PLATFORM_ADMIN` for an active platform
  administrator. Otherwise empty.
- `tenantId` and `membershipAuthorizationVersion`: only for an `APPROVED` membership.
- `authorizationVersion`: the platform-administrator version for an active platform
  administrator, otherwise the membership version.

Finally it records `claims_sync_version` on the membership row, only if the version has not moved
on. `GET /api/v1/onboarding/status` uses that column to tell a client when to refresh its token
(see [membership onboarding](membership-onboarding.md)). A missing membership fails the event so it
is retried and then parked. Membership changes return `503` when Firebase Admin is not configured,
so no claims-sync event is written that could never be delivered.

## `treasury.payout.*`

**Producer:** `treasury.internal.PayoutService`

**Handler key:** none registered yet. With polling on, these events retry and are then parked.
Planned (SOC-24): mark `requested`, `approved` and `executed` `AUDIT_ONLY` until SOC-111 adds consumers.
`treasury.payout.submitted` never does: it is the hand-off to the payment aggregator, so acknowledging it without a handler would lose the payout. It keeps retrying, is then parked, and SOC-111 replays parked or `SUBMITTED` payouts when it adds the handler.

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
  "vendorId": "uuid (SOC-112)",
  "vendorReference": "vendor display name at request time",
  "payoutDate": "YYYY-MM-DD",
  "baseAmountMinor": 100000,
  "gstInputTaxMinor": 18000,
  "tdsWithheldMinor": 2000,
  "netAmountMinor": 116000,
  "checkerId": "uuid, from approved onward",
  "vendorBankRevisionId": "uuid of the approved bank account, from approved onward (SOC-112)",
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
