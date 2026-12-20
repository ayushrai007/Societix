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
| `governance.committee.term.recorded` | `governance.internal.CommitteeTermService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `governance.committee.handover.created` | `governance.internal.CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `governance.committee.handover.pack-generated` | `governance.internal.CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `governance.committee.handover.transferred` | `governance.internal.CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `governance.committee.handover.acknowledged` | `governance.internal.CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `governance.committee.handover.cancelled` | `governance.internal.CommitteeHandoverService` | `GovernanceEventHandlers` (`governance-committee-history-v1`), acknowledge only | Processed |
| `helpdesk.ticket.raised` | `helpdesk.internal.TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | Processed |
| `helpdesk.ticket.assigned` | `helpdesk.internal.TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | Processed |
| `helpdesk.ticket.status-changed` | `helpdesk.internal.TicketService` | `HelpdeskEventHandlers` (`helpdesk-ticket-history-v1`), acknowledge only | Processed |
| `treasury.contract.recorded` | `treasury.internal.VendorContractService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | Processed |
| `treasury.contract.terminated` | `treasury.internal.VendorContractService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | Processed |
| `treasury.bank-account.recorded` | `treasury.internal.BankAccountService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | Processed |
| `treasury.bank-signatories.changed` | `treasury.internal.BankAccountService` | `TreasuryRecordEventHandlers` (`treasury-record-history-v1`), acknowledge only | Processed |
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

## `treasury.contract.*` and `treasury.bank-*` (SOC-164)

**Producers:** `treasury.internal.VendorContractService`, `treasury.internal.BankAccountService`

| Event | When | Payload |
|---|---|---|
| `treasury.contract.recorded` | A vendor contract is recorded. | `contractId`, `vendorReference` |
| `treasury.contract.terminated` | A contract is ended early. | `contractId`, `terminatedOn` |
| `treasury.bank-account.recorded` | A bank account is recorded. | `bankAccountId` |
| `treasury.bank-signatories.changed` | An account's signatories change, at creation, directly, or through a committee handover. | `changeId`, `bankAccountId`, `effectiveFrom`, `changeReference`, `signatoryMembershipIds` |

`changeId` is the operation ID of the matching `BANK_SIGNATORIES_CHANGED` audit log entry.
`changeReference` is `bank-account-created`, `signatory-change:<membershipId>` or
`committee-handover:<handoverId>`. No event carries an account number, IFSC, name or phone number.
No feature consumes these events yet; `TreasuryRecordEventHandlers` acknowledges each type on its
first delivery so it is not parked (PLT-08).
An event may schedule a future effective date. Current signatories are resolved using
`effectiveFrom <= date < effectiveTo` (or no `effectiveTo`), while scheduled changes remain visible
through the bank-account API and handover pack.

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
