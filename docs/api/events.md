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

## `treasury.period.*` and `treasury.financial-year.closed`

**Producers:** `treasury.internal.AccountingPeriodRequestService`, `AccountingPeriodCloseService`,
`AccountingPeriodJob`, and the database function `ensure_accounting_periods` (onboarding, the daily job and the V17 backfill)

**Handler key:** none registered yet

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

Like `treasury.payout.*`, these events have no consumer yet, so the outbox processor retries and then
parks them. Every onboarding now writes one `treasury.period.created`, and V17 writes one per
backfilled society, so expect parked rows until a consumer exists. SOC-30 is the planned consumer for
`coverage-low`, and SOC-40's audit chain may consume the rest.

`POST /api/v1/ledger/adjustments` writes no event: it changes no period, and the append-only journal itself
records who posted it, when and why.
