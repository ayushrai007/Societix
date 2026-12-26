# Helpdesk API

Residents raise complaints and requests as tickets, for their unit or for a common area. The
committee assigns them and moves them to a close. SOC-164 built the first ticket, SOC-220 moved it
into the `helpdesk` module, and SOC-221 added categories, references, places, comments, attachments
and reopening. Review items: HD-01, HD-02, HD-06.

## Rules

- **A ticket is for a unit or a common area.** Give `unitId`, or `locationLabel` such as
  "Block B lift". A resident names only a unit they may raise tickets for; the committee names any.
- **Every ticket has a reference** such as `T-2026-000123`: the society's own count for the year
  the ticket was raised in.
- **Categories are rows the society owns**, with one level of subcategories. A society starts with
  Maintenance, Security, Billing, Amenities, Governance and Other.
- **Private by default.** A ticket is read by its reporter, the committee and the auditor. A
  `COMMUNITY` ticket is read by every approved member; only a common-area ticket can be one.
- **Nothing is deleted.** Every change is added to the ticket's history, comments are never edited,
  and a category is turned off, not removed.
- **Ticket text stays in the ticket.** Titles, descriptions, comments and notes are never logged or
  put in events.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's ticket answers `404`.
- **No due times yet.** `firstResponseDueAt` and `resolutionDueAt` are empty until the SLA policy
  of SOC-222 fills them.

## Ticket states

```mermaid
stateDiagram-v2
    [*] --> OPEN: raised
    OPEN --> ASSIGNED: assignee set
    ASSIGNED --> IN_PROGRESS
    IN_PROGRESS --> PAUSED
    PAUSED --> IN_PROGRESS
    IN_PROGRESS --> RESOLVED
    RESOLVED --> CLOSED
    CLOSED --> REOPENED: reporter reopens
    REOPENED --> ASSIGNED: assignee set
    REOPENED --> IN_PROGRESS
    RESOLVED --> IN_PROGRESS: not fixed after all
    CLOSED --> [*]
```

The main path is `OPEN` → `ASSIGNED` → `IN_PROGRESS` ↔ `PAUSED` → `RESOLVED` → `CLOSED` →
`REOPENED`. The committee may also skip ahead:

| From | The committee may move it to |
|---|---|
| `OPEN`, `ASSIGNED`, `REOPENED` | `IN_PROGRESS`, `RESOLVED`, `CLOSED` |
| `IN_PROGRESS` | `PAUSED`, `RESOLVED`, `CLOSED` |
| `PAUSED` | `IN_PROGRESS`, `CLOSED` |
| `RESOLVED` | `IN_PROGRESS`, `CLOSED` |
| `CLOSED` | Nothing. Only its reporter reopens it |

`ASSIGNED` is reached by setting an assignee on an `OPEN` or `REOPENED` ticket, and `REOPENED` by
the reopen command; neither is a transition target. Open items, for the default list and the
[handover pack](committee-handover.md), are every status but `RESOLVED` and `CLOSED`.

## Endpoints

Errors use `application/problem+json` with codes `SOC-4xx-HELPDESK`, or the shared codes for
validation, a stale version and an idempotency conflict. "Committee" is `SECRETARY`, `TREASURER`
or `COMMITTEE_MEMBER`; "member" is `OWNER`, `TENANT`, `GUARD` or committee.

| Method | Path | Who | Result |
|---|---|---|---|
| `POST` | `/api/v1/tickets` | Member | `201` and the ticket, `OPEN` |
| `GET` | `/api/v1/tickets?status&page&size` | Committee, Auditor | A page; without `status`, the open items |
| `GET` | `/api/v1/tickets/mine` | Member | The caller's own tickets, newest first |
| `GET` | `/api/v1/tickets/community` | Member, Auditor | `COMMUNITY` tickets, newest first |
| `GET` | `/api/v1/tickets/{id}` | Reporter, committee, auditor; any member for a `COMMUNITY` ticket | The ticket with history, comments and attachments; others `404` |
| `PUT` | `/api/v1/tickets/{id}/assignee` | Committee | The ticket; the assignee must hold a committee role |
| `POST` | `/api/v1/tickets/{id}/transitions` | Committee | The ticket in its new status |
| `PUT` | `/api/v1/tickets/{id}/status` | Committee | As `/transitions`, without a version check. Kept for existing clients |
| `POST` | `/api/v1/tickets/{id}/comments` | Reporter, committee | The ticket with the new comment. Needs `Idempotency-Key` |
| `POST` | `/api/v1/tickets/{id}/reopen` | Reporter | The ticket, `REOPENED` |
| `POST` | `/api/v1/tickets/{id}/attachments/{fileId}/download` | Anyone who may read the ticket | `{url, expiresAt}`, valid five minutes |
| `GET` | `/api/v1/ticket-categories` | Member, Auditor | `{items}`: every category and subcategory |
| `GET` | `/api/v1/ticket-categories/{id}` | Member, Auditor | One category |
| `POST` | `/api/v1/ticket-categories` | Committee | `201` and the category. Needs `Idempotency-Key` |
| `PATCH` | `/api/v1/ticket-categories/{id}` | Committee | The category, renamed or turned on or off |

Lists return `{items, page, size, hasMore}` and leave out the description, history, comments and
attachments.

### Raise a ticket

```json
{
  "title": "Kitchen tap leaking",
  "description": "Dripping since Monday",
  "categoryId": "…",
  "subcategoryId": null,
  "unitId": "…",
  "locationLabel": null,
  "priority": "HIGH",
  "visibility": "PRIVATE",
  "attachmentFileIds": ["…"]
}
```

- `categoryId` must be an active top-level category; `subcategoryId`, if given, an active
  subcategory of it. When a client sends `category` without `categoryId`, the API looks for a
  top-level name first, then a legacy code such as `"MAINTENANCE"`. That code still works after the
  default category is renamed, as long as the category is active.
- Give `unitId`, `locationLabel`, or both. Neither answers `400`. **This is new:** a request with
  only a title, description and category was accepted before SOC-221.
- `priority` is `LOW`, `MEDIUM` (the default), `HIGH` or `URGENT`.
- `visibility` is `PRIVATE` (the default) or `COMMUNITY`. `COMMUNITY` with a `unitId` answers `400`.
- `attachmentFileIds` are [private files](files.md) of purpose `TICKET_PHOTO` that the caller
  uploaded and nothing owns yet. A ticket holds at most 10, counting those added with comments.
- With an `Idempotency-Key` header, repeating the same request returns the first ticket with
  `Idempotent-Replayed: true` and raises nothing. The header is optional here, for existing
  clients; without it a repeat raises a second ticket.

The answer carries `reference`, `version`, the category and subcategory names and ids, and the due
and response times.

### Assign

`PUT .../assignee` with `{ "assigneeMembershipId": "…" }`. An `OPEN` or `REOPENED` ticket becomes
`ASSIGNED`; a ticket further along keeps its status. Assigning the same member again changes
nothing. A closed ticket answers `409`.

### Transitions

`POST .../transitions` with `{ "target": "IN_PROGRESS", "reason": "…", "expectedVersion": 3 }`.
The version may instead be sent as `If-Match: "3"`; one of the two is required.

- If the ticket has changed since that version, the answer is `409 SOC-409-STALE-VERSION`.
- A move the table above does not allow answers `409`. A target of `ASSIGNED` or `REOPENED`
  answers `400`.
- Asking for the status the ticket already has changes nothing and answers `200`, whatever version
  was sent, so a retry is safe.
- `reason` is stored in the history as the entry's note.

### Comments

`POST .../comments` with `{ "body": "…", "attachmentFileIds": ["…"] }` and an `Idempotency-Key`.
Only the reporter and the committee comment; anyone else gets `404`. The first committee comment,
assignment or transition sets `firstRespondedAt`. A closed ticket takes no comments (`409`); its
reporter reopens it instead.

### Reopen

`POST .../reopen` with `{ "reason": "The light is out again" }`. Only the reporter may reopen, and
only a `CLOSED` ticket, within the society's reopen window. The ticket becomes `REOPENED`, its
closing time is cleared, and the history keeps every earlier entry and gains a `REOPENED` one with
the reason. Reopening a ticket that is already `REOPENED` changes nothing. Outside the window the
answer is `409`.

The window is the [society setting](society-settings.md) `helpdesk.reopen_window_days`: 7 by
default, 0 to 90, set by the Secretary. 0 turns reopening off.

### Attachments

A file is uploaded through `/api/v1/uploads` ([private files](files.md)) and then named in
`attachmentFileIds` when raising a ticket or commenting. From then on it is downloaded only through
the ticket: `POST .../attachments/{fileId}/download` checks that the caller may read the ticket and
answers a link valid for five minutes. Each link issued is recorded in the
[access log](access-log.md). Ticket photos are kept for one year after they are attached.

### Categories

`POST /api/v1/ticket-categories` with `{ "name": "Plumbing", "parentId": "…" }`. Leave `parentId`
out for a top-level category. A subcategory cannot have subcategories. A name is unique within its
level; a duplicate answers `409`. `PATCH` takes `{ "name": "…", "active": false }`, either field
alone. A category that is off takes no new ticket; tickets already in it keep it.

## Events

Each change writes one outbox event in the same transaction ([events](events.md)):
`helpdesk.ticket.raised`, `.assigned`, `.status-changed`, `.commented` and `.reopened`. They carry
ids and statuses, never ticket text.

## Not built yet

- **Due times, assignment rules and escalation** (SOC-222).
- **Changing a ticket's priority, category or visibility after it is raised.**
- **Internal committee notes** that the reporter cannot see: every comment is visible to both.
- **A notification to the reporter** when the committee comments or closes the ticket.
- **Visit slots, canned replies and work permits** (HD-04, HD-05, parked).
