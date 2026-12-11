# Meeting notices API

SOC-160 schedules general meetings (AGM or EGM) within the society's notice period, issues the
notice to every approved resident on that resident's preferred channel, and reports proof of
delivery to the committee.

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles`, and
`authorizationVersion` claims and an approved membership in that society. Errors use
`application/problem+json`. The society is always the token's verified society
([request society context](request-tenancy.md), SOC-13); a meeting ID from another society returns
`404`, as for a meeting that does not exist.

| Method | Path | Role | Result |
|---|---|---|---|
| `GET` | `/api/v1/governance/notice-policy` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the society's notice period |
| `PUT` | `/api/v1/governance/notice-policy` | `SECRETARY` | `200`, the updated notice period |
| `POST` | `/api/v1/meetings` | `SECRETARY` | `201` (or `200` on an idempotent retry), the meeting |
| `GET` | `/api/v1/meetings/{id}` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the meeting and its notice, if issued |
| `POST` | `/api/v1/meetings/{id}/notices` | `SECRETARY` | `201` (or `200` if already issued), the notice |
| `GET` | `/api/v1/meetings/{id}/notices/proof?page=0&size=50` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the proof-of-delivery report |
| `GET` | `/api/v1/me/notification-preference` | any approved member | `200`, the caller's preferred channel |
| `PUT` | `/api/v1/me/notification-preference` | an approved resident, for themselves | `200`, the stored preference |

## Notice period

FR-2.1 ([M2 module](../archive/modules/module-2-governance-agm.md)) names 14- and 21-day notice
periods, which come from each state's co-operative act and the society's bylaws. Societix does not
decide which applies: each society stores its own minimum, between 1 and 365 days, and the default is
**14 days**, the lower documented value. A society whose rules require more (for example 21 days)
must set it:

```json
PUT /api/v1/governance/notice-policy
{ "minimumNoticeDays": 21 }
```

Days are **clear days** on the Indian (IST) calendar: neither the day the notice is issued nor the
meeting day counts. A notice issued on 1 December with a 14-day period allows a meeting on
16 December or later. This is the stricter of the common readings, so a notice that passes it also
passes a plain "N days before" reading.

The period is enforced twice, and a violation returns `422` with code `SOC-422-NOTICE-PERIOD` and the
earliest allowed meeting date. Nothing is stored or sent.

1. **Scheduling:** the meeting must be at least the current period after now.
2. **Issuing:** the meeting must still be at least the period after the issue time. The period is
   the stricter of the one the meeting was scheduled under and the society's current one.

## Scheduling a meeting

`POST /api/v1/meetings` needs an `Idempotency-Key` header of 1 to 200 characters:

```json
{
  "type": "AGM",
  "title": "Annual General Meeting 2027",
  "agenda": "1. Adopt accounts\n2. Elect committee",
  "venue": "Clubhouse",
  "scheduledAt": "2027-01-10T04:30:00Z"
}
```

`type` is `AGM` or `EGM`. `scheduledAt` is an ISO-8601 instant. If you replay the same key with the
same body, you get the original meeting back with `200`. If you reuse the key with a different body,
you get `409`. The response includes `requiredNoticeDays` and `latestNoticeDate`, the last IST date
the notice can be issued on.

## Issuing the notice

`POST /api/v1/meetings/{id}/notices` takes no body. In one transaction it:

- stores the notice text as issued (`governance_meeting_notice`, append-only);
- lists the society's **approved residents** (identities with an `APPROVED` `RESIDENT` membership;
  pending, rejected and suspended members and security guards are excluded);
- writes one recipient row and one `notification.requested` outbox event per resident. The event's
  `channelKey` is the resident's preferred channel (see below).

A meeting has one notice. Issuing again returns the stored notice with `200` and sends nothing.
Concurrent issues wait on the notice's unique key, so only one sends. The recipient table's key
(`notice`, `resident`) makes a second notification to the same resident for the same notice
impossible.

The notice text holds only meeting facts: type, title, date and time in IST, venue, agenda, and the
notice period. It never holds resident data.

## Preferred channel

A resident sets their own first-choice channel:

```json
PUT /api/v1/me/notification-preference
{ "channel": "whatsapp" }
```

`channel` is `in-app`, `whatsapp`, or `sms`. Any other value returns `400`
(`SOC-400-NOTIFICATION-PREFERENCE`). Only an approved resident of the society can set one; anyone
else gets `403`. A resident who has not chosen gets **in-app**, the first rung of the SOC-31 ladder
(in-app → WhatsApp → SMS), so every channel stays available to them. The preference is stored per
society.

Delivery starts at the preferred rung and follows the SOC-31 escalation order from there. Preferring
WhatsApp tries WhatsApp, then SMS. Preferring SMS tries only SMS. The recipient row keeps the channel
used at issue time, so a later preference change does not rewrite the evidence.

**Gateways:** WhatsApp goes through the WhatsApp Cloud API gateway only when
`SOCIETIX_WHATSAPP_ENABLED=true` is configured; otherwise a stub fails every send. SMS is a fail-closed
stub until a provider and DLT template are configured (outside SOC-160). Until then, WhatsApp and SMS
attempts are recorded as `FAILED` in the proof report. Only in-app delivery actually reaches
residents.

## Proof of delivery

`GET /api/v1/meetings/{id}/notices/proof` reports, for each recipient:

- the preferred channel, the notification event ID, and when it was queued;
- `outcome`: `DELIVERED` (a channel confirmed delivery), `SENT` (a provider accepted it without
  confirming delivery yet), `OUTCOME_UNKNOWN` (a provider result was ambiguous), `FAILED` (every
  attempted channel's latest attempt failed definitively or was retryable but reached the
  3-attempt cap), or `PENDING` (queued, in progress, or awaiting retry);
- `outcomeChannel` and `outcomeAt`: the channel that delivered or sent it, and when;
- `attempts`: every channel attempt with its number, status, `attemptedAt`, `deliveredAt`, and
  `updatedAt`.

`summary` counts outcomes over all recipients. `recipients` is paged by `page` (from 0) and `size`
(1 to 200, default 50), ordered by resident ID. The report reads SOC-31's
`notification_delivery_attempt` log for each recipient's event. There is no second log. Each
recipient row has a foreign key to its outbox event, so the event cannot be deleted while the notice
exists. A failed delivery stays in the report as evidence. Mapping residents to flats comes with
SOC-14.
