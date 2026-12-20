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
| `treasury.period.created` | V17's `ensure_accounting_periods` (onboarding, the daily `AccountingPeriodJob` and the backfill) and `treasury.internal.AccountingPeriodRequestService` for an approved manual period | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed; the lasting record is `accounting_period_event` |
| `treasury.period.request-raised` | `treasury.internal.AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.request-decided` | `treasury.internal.AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.mode-changed` | `treasury.internal.AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.coverage-low` | `treasury.internal.AccountingPeriodJob` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only (SOC-30 will add a consumer) | Processed |
| `treasury.period.closing-started` | `treasury.internal.AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.closed` | `treasury.internal.AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.close-rejected` | `treasury.internal.AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.period.reopened` | `treasury.internal.AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
| `treasury.financial-year.closed` | `treasury.internal.AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | Processed |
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
  "body": "string"
}
```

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

## Message classes and quiet hours (planned, SOC-33)

**Planned (SOC-33), not built.** Today every `notification.requested` event is sent as soon as it is
processed, and a WhatsApp `read` status is only partly kept: `whatsapp_delivery_attempt` keeps `READ`, but
`notification_delivery_attempt` records it as `DELIVERED` (PLT-15, GOV-02).

- `notification.requested` gains a `messageClass`:
  - `EMERGENCY`: safety alerts. Always sent at once.
  - `ACTION_REQUIRED`: the resident must act, for example approve a visitor. Sent at once.
  - `TRANSACTIONAL`: receipts, bills and confirmations.
  - `COMMUNITY`: notices and general updates.
- **Quiet hours.** Each society has quiet hours, by default 22:00 to 07:00 in the society's
  timezone (a per-society setting, SOC-53). `TRANSACTIONAL` and `COMMUNITY` messages that fall in
  quiet hours are held until they end. `EMERGENCY` and `ACTION_REQUIRED` are never held.
- **Community digest.** `COMMUNITY` messages are batched into one daily digest, unless the member
  chooses instant delivery.
- **Delivery states (proposed; GOV-02 is not decided yet).** `READ` would become its own state,
  separate from `DELIVERED`. A late
  provider callback never moves a message back to an earlier state. `FAILED` after `SENT` still
  applies and starts the channel fallback. State precedence is
  `READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN`.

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

Until a handler exists, the outbox retries each of these events ten times and then parks it
(`failed_at` is set). Parked events are not delivered when a handler is added, and there is no replay
yet. The PA adapter task must add one for `treasury.payout.submitted`, or start from payouts in status
`SUBMITTED`.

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

## `treasury.period.*` and `treasury.financial-year.closed`

**Producers:** `treasury.internal.AccountingPeriodRequestService`, `AccountingPeriodCloseService`,
`AccountingPeriodJob`, and the database function `ensure_accounting_periods` (onboarding, the daily job and the V17 backfill)

**Handler key:** `treasury-period-history-v1`, which acknowledges each event and does nothing else

**Purpose:** record each SOC-100 accounting-period change. See
[`accounting-periods.md`](accounting-periods.md). Each event is written in the same transaction as the
change and its append-only `accounting_period_event` row.

| Event type | Written when | Payload |
|---|---|---|
| `treasury.period.created` | Periods are created: once per generated financial year, or once per approved manual period | `financialYearStart`, `origin` (`GENERATED` or `MANUAL`), `periods` (array of `periodId`, `startsOn`, `endsOn`), and `requestId` for manual periods |
| `treasury.period.request-raised` | A treasurer raises a request | `requestId`, `kind`, `status`, `makerId`, then `mode` and `effectiveFrom`, or `periodId`, `startsOn`, `endsOn`, `financialYearStart`, as the kind uses them |
| `treasury.period.request-decided` | A different secretary, or for a reopen or year close an auditor, approves or rejects it | As above, plus `checkerId`. An edit is announced by this event; it has no separate one. |
| `treasury.period.mode-changed` | A mode change is approved | `requestId`, `fromMode`, `toMode`, `effectiveFrom` |
| `treasury.period.coverage-low` | A manually managed society's last period ends within 15 days; once per end date | `periodId`, `coveredUntil` |
| `treasury.period.closing-started` | A treasurer starts closing a period | `periodId`, `startsOn`, `endsOn`, `financialYearStart`, `fromStatus`, `toStatus`, `actorId` |
| `treasury.period.closed` | A different secretary or auditor confirms the close | As `closing-started` |
| `treasury.period.close-rejected` | The close is rejected and the period is `OPEN` again | As `closing-started` |
| `treasury.period.reopened` | A reopen request is approved and the period is `CLOSING` again | As `closing-started`, plus `requestId`. `actorId` is the approver. |
| `treasury.financial-year.closed` | A financial-year close is approved; the year is locked for good | `financialYearStart`, `requestId`, `actorId` (the approver) |

Dates are `YYYY-MM-DD`. Payloads hold IDs and dates only; free-text reasons stay in the database.

No feature acts on these events yet. `AccountingPeriodEventHandlers` registers one acknowledging
handler for each type above, so the outbox marks the event processed on its first delivery instead of
retrying and parking it. This covers the events of onboarding and of the V17 backfill too.

**Where the history lives.** `accounting_period_event` is the lasting record. Its row is written in the
same transaction as the event and is append-only. The processed outbox row also stays, because nothing
deletes outbox rows today, but do not rely on that.

**Adding a consumer later** (SOC-30 for `coverage-low`, SOC-40 for its audit chain):

1. Add an `OutboxEventHandler` for the type with its own handler key. It runs beside the acknowledging
   one, which can stay.
2. It receives only events that are dispatched after it is deployed. The outbox does not deliver
   processed events again. Read earlier changes from `accounting_period_event`. For example, a low-coverage
   warning is written once for each end date, so SOC-30 must also look for existing `COVERAGE_LOW` rows
   whose `covered_until` is not past.

**Adding an event type:** add a bean to `AccountingPeriodEventHandlers`, or a real handler, in the same
change. Without one the event is parked. Part 2B's five types (`treasury.period.closing-started`,
`.closed`, `.close-rejected`, `.reopened` and `treasury.financial-year.closed`) are registered there, and
`AccountingPeriodOutboxIT.everyPeriodEventTypeIsProcessedAndNotParked` proves that none of the types is
parked.

`treasury.payout.*` events are not covered and still park after ten attempts. They must not be
acknowledged this way: `treasury.payout.submitted` is the hand-off to the payment aggregator, and
acknowledging it would lose the payout.

`POST /api/v1/ledger/adjustments` writes no event: it changes no period, and the append-only journal itself
records who posted it, when and why.
