# Outbox event contracts

The Postgres outbox is the platform's asynchronous event transport. Producers write event rows in
the same transaction as their business action; registered handlers are at-least-once and must be
idempotent. This catalogue records the payload shape and handler contract shared between modules.

## Event types and consumers

Every event type is registered before code can write it (SOC-24, PLT-08). Each module that writes
events provides an `EventTypeDeclarations` bean in its `internal` package
(`NotificationEventTypes`, `IdentityEventTypes`, `TreasuryEventTypes`, `GovernanceEventTypes`,
`HelpdeskEventTypes`). `EventTypeRegistry`
collects them, and:

- `OutboxWriter.append` refuses a type that no module registers, so an unregistered event is never
  written.
- at startup, `OutboxEventProcessor` refuses a handler for an unregistered type, or a handler whose
  key is not a declared consumer of its type.
- the processor acknowledges an `AUDIT_ONLY` event without a handler: it sets `processed_at` and
  writes no receipt. A `CONSUMED` or `AWAITING_CONSUMER` event with no handler still fails dispatch,
  is retried with backoff and is parked (`failed_at` set) after 10 attempts, so it can be replayed
  once its handler exists. A `CONSUMED` event fails the same way while any of its declared consumers
  is not installed, before any handler runs, so a partly configured deployment never acknowledges
  it and skips the missing consumer.
- `EventTypeRegistryTest` fails when code writes a type that is not registered, or when the
  registry and the table below differ in any column but Producer.

| Event type | Schema version | Owner module | Producer | Consumers (handler key) | Delivery |
|---|---|---|---|---|---|
| `gate.visit.logged` | 1 | `gate` | `GateOperations` | `GateVisitNotification` (`gate.visit.notify-resident`) | `CONSUMED` |
| `governance.committee.handover.acknowledged` | 1 | `governance` | `CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.committee.handover.cancelled` | 1 | `governance` | `CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.committee.handover.created` | 1 | `governance` | `CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.committee.handover.pack-generated` | 1 | `governance` | `CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.committee.handover.transferred` | 1 | `governance` | `CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.committee.term.recorded` | 1 | `governance` | `CommitteeTermService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | `CONSUMED` |
| `governance.document.published` | 1 | `governance` | `DocumentService` | The SOC-180 knowledge index (not built yet) | `AWAITING_CONSUMER` |
| `governance.document.superseded` | 1 | `governance` | `DocumentService` | The SOC-180 knowledge index (not built yet) | `AWAITING_CONSUMER` |
| `governance.poll.closed` | 1 | `governance` | `PollService` | None; the poll row is the record | `AUDIT_ONLY` |
| `governance.poll.created` | 1 | `governance` | `PollService` | None; the poll row is the record | `AUDIT_ONLY` |
| `helpdesk.ticket.assigned` | 1 | `helpdesk` | `TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | `CONSUMED` |
| `helpdesk.ticket.raised` | 1 | `helpdesk` | `TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | `CONSUMED` |
| `helpdesk.ticket.status-changed` | 1 | `helpdesk` | `TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | `CONSUMED` |
| `notification.requested` | 1 | `platform.notification` | `NotificationService` | `NotificationRequestedHandler` (`platform-notification-requested-v1`) | `CONSUMED` |
| `notification.sms-fallback.requested` | 1 | `platform.notification` | `NotificationDeliveryAttemptStore` | `NotificationFallbackDispatcher` (`platform-notification-sms-fallback-v1`) | `CONSUMED` |
| `platform.membership.claims.sync` | 1 | `platform.identity` | `MembershipService` | `FirebaseClaimsSyncHandler` (`platform.firebase-membership-claims`) | `CONSUMED` |
| `treasury.bank-account.recorded` | 1 | `treasury` | `BankAccountService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.bank-signatories.changed` | 1 | `treasury` | `BankAccountService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.contract.recorded` | 1 | `treasury` | `VendorContractService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.contract.renewal-due` | 1 | `treasury` | `VendorContractRenewalReminderJob` | The notification consumer (not built yet) | `AWAITING_CONSUMER` |
| `treasury.contract.terminated` | 1 | `treasury` | `VendorContractService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.financial-year.closed` | 1 | `treasury` | `AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.goods-receipt.held` | 1 | `treasury` | `GoodsReceiptService` | None; the receipt and its lines are the record | `AUDIT_ONLY` |
| `treasury.goods-receipt.recorded` | 1 | `treasury` | `GoodsReceiptService` | None; the receipt and its lines are the record | `AUDIT_ONLY` |
| `treasury.goods-receipt.rejected` | 1 | `treasury` | `GoodsReceiptService` | None; the receipt and its lines are the record | `AUDIT_ONLY` |
| `treasury.goods-receipt.reversed` | 1 | `treasury` | `GoodsReceiptService` | None; the receipt and its lines are the record | `AUDIT_ONLY` |
| `treasury.period.close-rejected` | 1 | `treasury` | `AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.closed` | 1 | `treasury` | `AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.closing-started` | 1 | `treasury` | `AccountingPeriodCloseService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.coverage-low` | 1 | `treasury` | `AccountingPeriodJob` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only (SOC-30 will add a consumer) | `CONSUMED` |
| `treasury.period.created` | 1 | `treasury` | V17's `ensure_accounting_periods` (onboarding, the daily `AccountingPeriodJob` and the backfill) and `AccountingPeriodRequestService` for an approved manual period | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only; the lasting record is `accounting_period_event` | `CONSUMED` |
| `treasury.period.reopened` | 1 | `treasury` | `AccountingPeriodCloseService` for an approved reopen request | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.mode-changed` | 1 | `treasury` | `AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.request-decided` | 1 | `treasury` | `AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.period.request-raised` | 1 | `treasury` | `AccountingPeriodRequestService` | `AccountingPeriodEventHandlers` (`treasury-period-history-v1`), acknowledge only | `CONSUMED` |
| `treasury.payout.approved` | 1 | `treasury` | `PayoutService` | None; the payout and audit rows are the record | `AUDIT_ONLY` |
| `treasury.payout.cancelled` | 1 | `treasury` | `PayoutLifecycleService` | None | `AUDIT_ONLY` |
| `treasury.payout.executed` | 1 | `treasury` | `PayoutService` | None | `AUDIT_ONLY` |
| `treasury.payout.failed` | 1 | `treasury` | `PayoutLifecycleService` | None | `AUDIT_ONLY` |
| `treasury.payout.rejected` | 1 | `treasury` | `PayoutLifecycleService` | None | `AUDIT_ONLY` |
| `treasury.payout.requested` | 1 | `treasury` | `PayoutService` | None | `AUDIT_ONLY` |
| `treasury.payout.returned` | 1 | `treasury` | `PayoutLifecycleService` | None | `AUDIT_ONLY` |
| `treasury.payout.submitted` | 1 | `treasury` | `PayoutService` | The hand-off to the payment aggregator, SOC-111 (`treasury-payout-provider-v1`) | `CONSUMED` |
| `treasury.purchase-order.amendment-started` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-order.cancelled` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-order.closed` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-order.issued` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-order.returned` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-order.submitted` | 1 | `treasury` | `PurchaseOrderService` | None; the order and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-request.approved` | 1 | `treasury` | `PurchaseRequestService` | None; the request and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-request.cancelled` | 1 | `treasury` | `PurchaseRequestService` | None; the request and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-request.returned` | 1 | `treasury` | `PurchaseRequestService` | None; the request and its revisions are the record | `AUDIT_ONLY` |
| `treasury.purchase-request.submitted` | 1 | `treasury` | `PurchaseRequestService` | None; the request and its revisions are the record | `AUDIT_ONLY` |
| `treasury.vendor-bill.approved` | 1 | `treasury` | `VendorBillService` | None; the bill and its journal are the record | `AUDIT_ONLY` |
| `treasury.vendor-bill.cancelled` | 1 | `treasury` | `VendorBillService` | None | `AUDIT_ONLY` |
| `treasury.vendor-bill.recorded` | 1 | `treasury` | `VendorBillService` | None | `AUDIT_ONLY` |

What each delivery means:

| Delivery | Handler needed | With no handler |
|---|---|---|
| `CONSUMED` | Every listed handler key | Retried, then parked, also when only some are installed |
| `AUDIT_ONLY` | None; the row is the record | Acknowledged at once |
| `AWAITING_CONSUMER` | One, not built yet | Retried, then parked for replay |

`treasury.payout.submitted` is never `AUDIT_ONLY`: it is the hand-off to the payment aggregator, so
acknowledging it without a handler would lose the payout. SOC-111's hand-off consumes it; when no
provider is enabled it retries and is parked, and the daily `treasury.payout-hand-off-replay` job hands
off every `SUBMITTED` payout that has no hand-off yet.

**Adding an event type:** declare it in the owner module's `EventTypeDeclarations` with schema
version 1, add a row here in the same change, and give it a section below with its payload. Bump the
schema version when a payload field changes meaning.

## `notification.requested`

**Producer:** `platform.notification.NotificationService.notifyResident` (SOC-160 meeting notices
enqueue one event per approved resident with that resident's preferred channel as `channelKey`; see
[meeting notices](meetings.md). SOC-166 general notices enqueue one per frozen recipient the same way;
see [notices](notices.md))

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
  "summary": "string (optional)",
  "messageClass": "EMERGENCY | ACTION_REQUIRED | TRANSACTIONAL | COMMUNITY",
  "resourceType": "optional, for example invoice",
  "resourceId": "optional UUID, present exactly when resourceType is"
}
```

`summary` is optional. It is a short, single-line version of `body` that the producer supplies for
channels that cannot carry the full text. When it is present, in-app gets `body` and WhatsApp and
SMS get `summary`; otherwise every channel gets `body`. SOC-160 meeting notices send one. The
WhatsApp adapter also makes title and body template parameters single-line and length-capped
(`WhatsAppTemplateText`: title 120 and body 400 characters, within Meta's 1024-character template
body limit), whatever the producer sends.

`messageClass` (SOC-33) is set from `NotificationRequest.messageClass`; a request that does not name
one is `TRANSACTIONAL`, and an older event without the field is treated the same way. See
[message classes and quiet hours](#message-classes-and-quiet-hours).

`resourceType` and `resourceId` (SOC-32) name the record the notification is about. Modules pass
them as `NotificationRequest.link`, a `DeepLink`. Only the in-app inbox stores them; see the
[notification inbox](notifications.md).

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
Societix flattens whitespace in approved Twilio template variables. Only the Twilio WhatsApp Sandbox sender `+14155238886` can submit free-form WhatsApp messages
when Sandbox mode is enabled. Twilio SMS can run alongside Meta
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
- **SMS fallback after a failed WhatsApp callback.** The callback queues
  `notification.sms-fallback.requested`; when its handler runs inside quiet hours the fallback is not
  sent at once. It becomes a new `notification.requested` event for SMS, due when quiet hours end, with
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

**Handler key:** `treasury-payout-provider-v1` for `submitted`, which hands the payout to the payment
aggregator (SOC-111). The other payout events are `AUDIT_ONLY`; the payout, its history and the audit
chain are the record.

**Purpose:** record each SOC-106 vendor payout state change. See [`payouts.md`](payouts.md).

| Event type | Written when |
|---|---|
| `treasury.payout.requested` | A treasurer requests a payout. |
| `treasury.payout.approved` | A different committee member approves it. |
| `treasury.payout.submitted` | A treasurer submits the approved payout for PA execution. No money has moved yet. |
| `treasury.payout.executed` | The PA confirmed the transfer and the ledger journal was posted. |
| `treasury.payout.rejected` | A checker declined the request with a reason (SOC-111). |
| `treasury.payout.cancelled` | The maker withdrew the request before approval (SOC-111). |
| `treasury.payout.failed` | The PA reported a failure; a posted journal was reversed (SOC-111). |
| `treasury.payout.returned` | The money came back after execution; the journal was reversed (SOC-111). |

Vendor bills (SOC-113) write `treasury.vendor-bill.recorded`, `.approved` (the accrual journal was
posted) and `.cancelled` (with `reversalTransactionId` when an approved bill was reversed). See
[vendor bills](vendor-bills.md).

Purchase requests (SOC-115) write `treasury.purchase-request.submitted` (an approval round opened),
`.approved`, `.returned` (rejected back to draft as the next revision) and `.cancelled`. The payload
has `requestId`, `number`, `status`, `revision` and `estimatedMinor`, and, except on a cancellation,
`selectedQuotationId`, `amountMinor` and `approvalRoundId`. See [procurement](procurement.md).

Purchase orders (SOC-115 part 2) write `treasury.purchase-order.submitted` (an approval round opened),
`.issued` (the last approval), `.returned` (rejected back to draft as the next revision),
`.amendment-started` (an issued order back to draft as the next revision), `.cancelled` and `.closed`.
The payload has `orderId`, `number`, `status`, `revision`, `vendorId`, `requestId` (or `null`) and
`totalMinor`, and `approvalRoundId` on a submission, issue or return. Goods receipts write
`treasury.goods-receipt.recorded` (counted, at once or after an over-receipt approval), `.held` (beyond
what remains, waiting for approval), `.rejected` and `.reversed`, with `receiptId`, `number`, `orderId`,
`status`, `excessMinor` and, for an over-receipt, `approvalRoundId`.

A parked `treasury.payout.submitted` is not redelivered; the replay job works from payouts in status
`SUBMITTED` without a hand-off instead. The closing events also carry `reversalTransactionId` (or
`null`) and `netAmountMinor`.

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

## `treasury.contract.*` and `treasury.bank-*` (SOC-164)

**Producers:** `treasury.internal.VendorContractService`, `treasury.internal.VendorContractRenewalReminderJob`,
`treasury.internal.BankAccountService`

| Event | When | Payload |
|---|---|---|
| `treasury.contract.recorded` | A vendor contract is recorded. | `contractId`, `vendorId`, `vendorReference` |
| `treasury.contract.terminated` | A contract is ended early. | `contractId`, `terminatedOn` |
| `treasury.contract.renewal-due` | An active contract reaches its renewal reminder date (`endsOn` less the notice days), once per contract and date. | `contractId`, `vendorId`, `endsOn`, `renewalType`, `reminderOn` |
| `treasury.bank-account.recorded` | A bank account is recorded. | `bankAccountId` |
| `treasury.bank-signatories.changed` | An account's signatories change, at creation, directly, or through a committee handover. | `changeId`, `bankAccountId`, `effectiveFrom`, `changeReference`, `signatoryMembershipIds` |

`changeId` is the operation ID of the matching `BANK_SIGNATORIES_CHANGED` audit log entry.
`changeReference` is `bank-account-created`, `signatory-change:<membershipId>` or
`committee-handover:<handoverId>`. No event carries an account number, IFSC, name or phone number.
Except `treasury.contract.renewal-due`, which waits for the notification consumer so no reminder is
lost, no feature consumes these events yet; `TreasuryRecordEventHandlers` acknowledges each type on its
first delivery so it is not parked (PLT-08).
An event may schedule a future effective date. Current signatories are resolved using
`effectiveFrom <= date < effectiveTo` (or no `effectiveTo`), while scheduled changes remain visible
through the bank-account API and handover pack.

## `governance.poll.*` (SOC-167)

**Producer:** `governance.internal.PollService`. Both events are `AUDIT_ONLY`. A response writes no
event, so who chose what never leaves the poll tables. Both payloads carry `binding: false`.

| Event type | Written when | Payload |
|---|---|---|
| `governance.poll.created` | The committee creates a poll. | `pollId`, `binding`, `audience`, `opensAt`, `closesAt` |
| `governance.poll.closed` | The committee closes a poll early. | `pollId`, `binding` |

See [polls](polls.md).

## `governance.committee.*` and `helpdesk.ticket.*` (SOC-164)

**Producers:** `governance.internal.CommitteeTermService` and `CommitteeHandoverService`; the ticket events
come from `helpdesk.internal.TicketService`

| Event | When | Payload (besides `status`) |
|---|---|---|
| `governance.committee.term.recorded` | The sitting committee is recorded. | `termId` |
| `governance.committee.handover.created` | The outgoing secretary starts a handover. | `handoverId` |
| `governance.committee.handover.pack-generated` | A new pack version is generated. | `handoverId`, `packVersion`, `contentSha256` |
| `governance.committee.handover.transferred` | Committee access moves to the incoming committee. | `handoverId`, `packVersion`, `outgoingTermId`, `incomingTermId`, `changedMembershipIds`, `signatoryChangedBankAccountIds` |
| `governance.committee.handover.cancelled` | A draft handover is cancelled. | `handoverId` |
| `governance.committee.handover.acknowledged` | An incoming member acknowledges the pack (once per member). | `handoverId`, `membershipId`, `packVersion` |
| `helpdesk.ticket.raised` | A member raises a ticket. | `ticketId`, `category` |
| `helpdesk.ticket.assigned` | A committee member assigns it. | `ticketId`, `assigneeMembershipId` |
| `helpdesk.ticket.status-changed` | Its status changes. | `ticketId`, `fromStatus` |

The transfer also writes one `platform.membership.claims.sync` event per membership whose roles
changed, so Firebase claims follow the new committee. Ticket titles, descriptions and notes never
appear in events. No feature consumes these events yet. `GovernanceEventHandlers` and
`HelpdeskEventHandlers` acknowledge each type on its first delivery so it is not parked (PLT-08); a
feature that starts consuming one adds its own idempotent handler.

## `governance.document.*` (SOC-165)

**Producer:** `governance.internal.DocumentService`, in the same transaction as the version it
describes ([society documents](documents.md))

| Event | When | Payload |
|---|---|---|
| `governance.document.published` | A document is created (version 1) or a later version is published. | `documentId`, `folderId`, `visibility`, `kind`, `versionId`, `version`, `effectiveFrom`, `publishedAt`, `supersedesVersionId` and `supersedesVersion` (both `null` for version 1) |
| `governance.document.superseded` | Publishing a version supersedes the one before it. Written together with the `published` event. | `documentId`, `folderId`, `visibility`, `kind`, `versionId` and `version` of the superseded version, its own `effectiveFrom`, `effectiveUntil` (the successor's `effectiveFrom`), `supersededByVersionId`, `supersededByVersion`, `supersededAt` |

`effectiveFrom` and `effectiveUntil` are society-local dates. A superseded version stays in force
until `effectiveUntil`, which may be in the future, so a consumer flags it by that date rather than
on receipt. `visibility` is the folder's (`ALL_MEMBERS`, `OWNERS`, `COMMITTEE`, `AUDITOR`) so the
index can filter retrieval by role. Titles, notes and file contents never appear in events; the
consumer reads the version's file through `StoredFiles` with the version as owner
(`society_document_version`).

Both types are `AWAITING_CONSUMER`: the consumer belongs to SOC-180's knowledge index and is not
built yet. Until it is, each event is retried and then parked, so SOC-180 can replay parked events
when it adds its handler instead of losing documents published before it. When it does, the delivery
changes to `CONSUMED` in `GovernanceEventTypes` and here.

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

## `gate.visit.logged`

Emitted through the transactional outbox for each newly accepted gate check-in. Exact
replays do not emit another event. The tenant is supplied by the outbox envelope.

| Field | Type | Meaning |
| --- | --- | --- |
| `visitId` | UUID string | Visit identifier |
| `unitId` | UUID string | SOC-14 flat targeted by the check-in |
| `operationId` | String | Original device operation ID for replay tracking |
| `firstCheckIn` | Boolean | True for the first accepted check-in for the visit |

The first check-in queues a notification for each still-approved occupant in the visit’s recipient snapshot. The payload omits the visitor name and
device credential.
