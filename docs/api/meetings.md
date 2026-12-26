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
| `GET` | `/api/v1/governance/notice-policy` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the society's notice period, or `configured: false` |
| `PUT` | `/api/v1/governance/notice-policy` | `SECRETARY` | `200`, the confirmed notice period |
| `POST` | `/api/v1/meetings` | `SECRETARY` | `201` (or `200` on an idempotent retry), the meeting |
| `GET` | `/api/v1/meetings/{id}` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the meeting and its notice, if issued |
| `POST` | `/api/v1/meetings/{id}/notices` | `SECRETARY` | `201` (or `200` if already issued), the notice and its delivery counts |
| `GET` | `/api/v1/meetings/{id}/notices/proof?page=0&size=50` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `AUDITOR` | `200`, the proof-of-delivery report |
| `GET` | `/api/v1/me/meeting-notices` | any member, for themselves | `200`, `{items, nextCursor: null}` with the notices sent to the caller, newest first |
| `GET` | `/api/v1/me/meeting-notices/{meetingId}` | a recipient of that notice | `200`, the notice with the meeting's date, venue and agenda; `404` otherwise |
| `GET` | `/api/v1/me/notification-preference` | any approved member | `200`, the caller's preferred channel |
| `PUT` | `/api/v1/me/notification-preference` | an approved resident, for themselves | `200`, the stored preference |

## Notice period

FR-2.1 ([M2 module](../archive/modules/module-2-governance-agm.md)) names 14- and 21-day notice
periods, which come from each state's co-operative act and the society's bylaws. Societix cannot know
which applies, so **there is no default**. Until the Secretary sets and confirms the society's
minimum (1 to 365 days), scheduling a meeting or issuing a notice returns `422` with code
`SOC-422-NOTICE-POLICY-REQUIRED`, and nothing is stored or sent:

```json
PUT /api/v1/governance/notice-policy
{ "minimumNoticeDays": 21, "confirmed": true }
```

`confirmed` must be `true`. It records that the Secretary checked the value against the society's
state act and bylaws. A missing or `false` value returns `400` and stores nothing. `GET` returns
`configured` (false until confirmed), `minimumNoticeDays`, `dayCounting` (`CLEAR_DAYS_IST`),
`documentedStatutoryDays` (`[14, 21]`, for reference only), `confirmedBy` and `confirmedAt`.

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

`type` is `AGM`, `EGM` or `COMMITTEE_ELECTION` (SOC-161). The meeting's voter pool and the live quorum are in [live quorum](live-quorum.md); secret ballots on its resolutions, and who they are secret from, are in [e-voting](e-voting.md). `scheduledAt` is an ISO-8601 instant. If you replay the same key with the
same body, you get the original meeting back with `200`. If you reuse the key with a different body,
you get `409`. The response includes `requiredNoticeDays` and `latestNoticeDate`, the last IST date
the notice can be issued on.

## Issuing the notice

`POST /api/v1/meetings/{id}/notices` takes no body. In one transaction it:

- stores the notice text as issued (`governance_meeting_notice`, append-only);
- lists the society's **approved residents** (identities with an `APPROVED` `RESIDENT` membership;
  pending, rejected and suspended members and security guards are excluded);
- writes one recipient row and one `notification.requested` outbox event per resident. The event's
  `channelKey` is the resident's preferred channel, or the next working channel if that provider has
  since become unavailable (see below).

A meeting has one notice. Issuing again returns the stored notice with `200` and sends nothing. The
response's `delivery` field counts recipients by current outcome (`DELIVERED`, `SENT`,
`OUTCOME_UNKNOWN`, `FAILED`, `PENDING`), so a repeated issue shows any recipient the notice never
reached instead of reporting the stored notice as if all were well. `GET /api/v1/meetings/{id}`
returns the same counts under `notice.delivery`.
Concurrent issues wait on the notice's unique key, so only one sends. The recipient table's key
(`notice`, `resident`) makes a second notification to the same resident for the same notice
impossible.

The notice text holds only meeting facts: type, title, date and time in IST, venue, agenda, and the
notice period. It never holds resident data.

WhatsApp cannot carry the full notice. Meta's template parameters fail with HTTP 400 `132018`
"Template validation error" on newlines and tabs, and the whole template body is limited to 1024
characters. So the event also carries a single-line `summary` for WhatsApp (and SMS):

> Annual General Meeting on Sunday, 10 January 2027 at 10:00 AM IST: AGM 2027. Read the full notice,
> venue and agenda in the Societix app under Notices.

The summary has no newlines or tabs and is at most 400 characters; a long meeting title is cut
first, so the date, time and pointer always fit. The full text stays in-app, in the stored notice,
and in the proof.

## Reading a notice as a resident

A notice delivered on WhatsApp or SMS leaves no in-app inbox item, so "Notices" in the app reads the
notice from its recipient list instead. `GET /api/v1/me/meeting-notices` returns the notices sent to
the caller, newest first (at most 100), and `GET /api/v1/me/meeting-notices/{meetingId}` returns one:

```json
{ "noticeId": "uuid", "meetingId": "uuid", "meetingType": "AGM",
  "meetingTitle": "Annual General Meeting 2027", "scheduledAt": "2027-01-10T04:30:00Z",
  "venue": "Clubhouse", "agenda": "1. Adopt accounts\n2. Elect committee",
  "title": "Notice of Annual General Meeting: ...", "body": "Notice is hereby given ...",
  "requiredNoticeDays": 14, "issuedAt": "2026-12-21T05:00:00Z" }
```

Access comes from the recipient row, not from a role: any resident the notice was addressed to can
read it, whichever channel delivered it. Someone it was not sent to (for example a resident who
joined after it was issued) gets `404`. The response has no delivery data and nothing about other
residents. The meeting and proof routes above stay committee and auditor only.

## Preferred channel

A resident sets their own first-choice channel:

```json
PUT /api/v1/me/notification-preference
{ "channel": "whatsapp" }
```

Only a channel that can send right now can be chosen. `channel` must be one of `in-app`,
`whatsapp`, or `sms`; anything else returns `400` (`SOC-400-VALIDATION-NOTIFICATION-PREFERENCE`). A known channel
whose provider cannot send returns `400` (`SOC-400-VALIDATION-NOTIFICATION-CHANNEL-UNAVAILABLE`) and stores
nothing:

- **WhatsApp** can send only when the WhatsApp Cloud API gateway is configured
  (`SOCIETIX_WHATSAPP_ENABLED=true`). Otherwise a stub fails every send, so it cannot be chosen.
- **SMS** is a fail-closed stub until a provider and DLT template are configured (outside SOC-160), so
  it cannot be chosen yet.

Only an approved resident of the society can set a preference; anyone else gets `403`. A resident
who has not chosen gets **in-app**, the first rung of the SOC-31 ladder (in-app → WhatsApp → SMS). The
preference is stored per society. `GET` returns `channel`, `isDefault`, `channelAvailable`,
`updatedAt`, and `availableChannels`, the channels that can be chosen now, in ladder order.

Delivery starts at the preferred rung and follows the SOC-31 escalation order from there. Preferring
WhatsApp tries WhatsApp, then SMS.

**A provider that becomes unavailable after it was chosen.** When the notice is issued, each
resident's first channel is their preference if it can still send. Otherwise it is the next channel
on their route that can send, and if none is left on the route, the first working channel of the
ladder (in-app today). For example, a resident who chose WhatsApp before its gateway was switched off
is queued on in-app, because SMS after it cannot send either. The notice is never queued on a channel
that cannot send. The recipient row keeps both `preferredChannel` and `firstChannel`, so the proof
shows when a resident was rerouted, and a later preference change does not rewrite the evidence.
Only in-app delivery actually reaches residents until the WhatsApp gateway or an SMS provider is
configured. SOC-160 does not claim real WhatsApp or SMS delivery.

## Proof of delivery

`GET /api/v1/meetings/{id}/notices/proof` reports, for each recipient:

- the preferred channel, the first channel delivery started on, the notification event ID, and when
  it was queued;
- `outcome`: `DELIVERED` (a channel confirmed delivery), `SENT` (a provider accepted it without
  confirming delivery yet), `OUTCOME_UNKNOWN` (a provider result was ambiguous, or a provider call
  may have been sent; see below), `FAILED`, or `PENDING`;
- `outcomeChannel` and `outcomeAt`: the channel that delivered or sent it, and when;
- `attempts`: every channel attempt with its number, status, `attemptedAt`, `deliveredAt`, and
  `updatedAt`.

The outcome comes from the event's outbox state and the channels left on its fallback route (the
SOC-31 ladder from `firstChannel` onward), not from the attempts alone:

- `FAILED` is terminal: nothing was or will be sent. Either the outbox has parked the event (including
  before any channel was attempted), or every channel on the route has definitively failed (its
  latest attempt is `FAILED`, or `RETRYABLE` at SOC-31's 3-attempt cap).
- `OUTCOME_UNKNOWN` replaces `FAILED` when a WhatsApp or SMS attempt was left `STARTED` (the process
  stopped after the provider call began but before its result was recorded). SOC-31 treats such an
  attempt as possibly sent and never resends it, so the proof does not claim nothing was sent. An
  in-app attempt left `STARTED` rolled back, so it still ends `FAILED`.
- `PENDING` means more can still happen: the event is queued, an attempt is in progress or awaiting
  retry, or a later fallback channel has not been tried yet. A first channel that fails while the
  next one is still to run stays `PENDING`.

`summary` counts outcomes over all recipients. `recipients` is paged by `page` (from 0) and `size`
(1 to 200, default 50), ordered by resident ID. A request reads only that page's recipients and
their attempts. The database counts the totals, and the same rules decide the totals and each row.
The totals and rows come from one database snapshot, so concurrent delivery updates cannot make a
page disagree with its summary. The report reads SOC-31's
`notification_delivery_attempt` log for each recipient's event. There is no second log. Each
recipient row has a foreign key to its outbox event, so the event cannot be deleted while the notice
exists. A failed delivery stays in the report as evidence. Mapping residents to flats comes with
SOC-14.

## Diagrams

These follow the tables in `V19__create_meeting_notices_and_channel_preferences.sql` and the outcome
rules in `DeliveryProof.outcomeOf`. They replace the archived governance diagrams for meeting notices
(review item GOV-09). The committee and handover diagrams belong with SOC-164.

### Tables

```mermaid
classDiagram
    class governance_notice_policy {
      +uuid tenant_id PK
      +smallint minimum_notice_days
      +uuid updated_by
    }
    class governance_meeting {
      +uuid id PK
      +text meeting_type AGM or EGM
      +timestamptz scheduled_at
      +smallint required_notice_days
      +text idempotency_key
    }
    class governance_meeting_notice {
      +uuid id PK
      +uuid meeting_id
      +text title
      +text body
      +int recipient_count
      +timestamptz issued_at
    }
    class governance_notice_recipient {
      +uuid notice_id
      +uuid resident_id
      +text preferred_channel
      +text first_channel
      +uuid notification_event_id
      +timestamptz queued_at
    }
    class resident_notification_preference {
      +uuid resident_id
      +text channel_key
    }
    class outbox {
      +uuid id
      +uuid tenant_id
    }
    class notification_delivery_attempt {
      +text channel_key
      +int attempt_number
      +text status
    }
    governance_notice_policy ..> governance_meeting : sets the minimum notice days
    governance_meeting "1" --> "0..1" governance_meeting_notice : (tenant_id, meeting_id)
    governance_meeting_notice "1" --> "*" governance_notice_recipient : (tenant_id, notice_id)
    resident_notification_preference ..> governance_notice_recipient : preferred_channel
    governance_notice_recipient "*" --> "1" outbox : (notification_event_id, tenant_id)
    outbox "1" --> "*" notification_delivery_attempt : SOC-31 attempt log
```

Every table is tenant-scoped with row-level security, and every foreign key between tenant tables
includes `tenant_id`.

### How a recipient's outcome is decided

```mermaid
flowchart TD
    A{Any attempt DELIVERED?} -->|yes| DELIVERED
    A -->|no| B{Any attempt SENT?}
    B -->|yes| SENT
    B -->|no| C{Any attempt UNKNOWN?}
    C -->|yes| OUTCOME_UNKNOWN
    C -->|no| D{Outbox parked the event, or every channel on the route definitively failed?}
    D -->|no| PENDING
    D -->|yes| E{A WhatsApp or SMS attempt left STARTED?}
    E -->|yes| OUTCOME_UNKNOWN
    E -->|no| FAILED
```

A channel has definitively failed when its latest attempt is `FAILED`, or `RETRYABLE` at SOC-31's
attempt cap. A provider "read" callback is stored as `DELIVERED` today; keeping read as its own state
is proposed in review item GOV-02 and not decided.
