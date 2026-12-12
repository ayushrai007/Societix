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
An event may schedule a future effective date. Current signatories are resolved using
`effectiveFrom <= date < effectiveTo` (or no `effectiveTo`), while scheduled changes remain visible
through the bank-account API and handover pack.

## `governance.committee.*` and `governance.ticket.*` (SOC-164)

**Producers:** `governance.internal.CommitteeTermService`, `CommitteeHandoverService`, `TicketService`

| Event | When | Payload (besides `status`) |
|---|---|---|
| `governance.committee.term.recorded` | The sitting committee is recorded. | `termId` |
| `governance.committee.handover.created` | The outgoing secretary starts a handover. | `handoverId` |
| `governance.committee.handover.pack-generated` | A new pack version is generated. | `handoverId`, `packVersion`, `contentSha256` |
| `governance.committee.handover.transferred` | Committee access moves to the incoming committee. | `handoverId`, `packVersion`, `outgoingTermId`, `incomingTermId`, `changedMembershipIds`, `signatoryChangedBankAccountIds` |
| `governance.committee.handover.cancelled` | A draft handover is cancelled. | `handoverId` |
| `governance.committee.handover.acknowledged` | An incoming member acknowledges the pack (once per member). | `handoverId`, `membershipId`, `packVersion` |
| `governance.ticket.raised` | A member raises a ticket. | `ticketId`, `category` |
| `governance.ticket.assigned` | A committee member assigns it. | `ticketId`, `assigneeMembershipId` |
| `governance.ticket.status-changed` | Its status changes. | `ticketId`, `fromStatus` |

The transfer also writes one `platform.membership.claims.sync` event per membership whose roles
changed, so Firebase claims follow the new committee. Ticket titles, descriptions and notes never
appear in events. No handler consumes the governance events yet; future handlers must be idempotent
by event ID.
