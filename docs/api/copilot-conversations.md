# Copilot conversations and ticket drafts (SOC-181 part 3)

A member keeps a conversation with the copilot: each question is a turn, accepted at once with `202` and
answered in the background by the same engine as [`POST /api/v1/copilot/answers`](copilot-answers.md)
(part 2), with the question masked for personal data (part 2b), the same checks and the same 2.5-second
deadline. From a question in their conversation the member can ask for a helpdesk ticket draft, which
becomes a ticket only when they confirm it (AI-02, AI-03 in the [M3 design](../delivery/tasks/M3-ai-copilot-design.md)).

Every route needs a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society; the society is always the
token's ([request society context](request-tenancy.md)). Errors use `application/problem+json`.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/copilot/conversations` | the `/answers` askers: `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT`, `GUARD`, `AUDITOR` | `201`; needs `Idempotency-Key` |
| `GET` | `/api/v1/copilot/conversations/{id}` | the askers | `200` |
| `POST` | `/api/v1/copilot/conversations/{id}/messages` | the askers | `202` with the turn |
| `GET` | `/api/v1/copilot/conversations/{id}/messages?after=&limit=` | the askers | `200`, a page of messages |
| `POST` | `/api/v1/copilot/conversations/{id}/ticket-drafts` | the ticket raisers: the askers but `AUDITOR` | `201` new draft, `200` the question's existing draft |
| `GET` | `/api/v1/copilot/ticket-drafts/{id}` | the ticket raisers | `200` |
| `POST` | `/api/v1/copilot/ticket-drafts/{id}/confirm` | the ticket raisers | `200`, the ticket is raised |
| `DELETE` | `/api/v1/copilot/ticket-drafts/{id}` | the ticket raisers | `204` |

**Only the member who started a conversation can read it or add to it.** Another member's conversation
or draft, in the same society or another, answers `404` (`SOC-404-NOT-FOUND-COPILOT-CONVERSATION`,
`SOC-404-NOT-FOUND-COPILOT-TICKET-DRAFT`), so ids reveal nothing. There is no committee or auditor view of
members' conversations.

## Turns

```http
POST /api/v1/copilot/conversations/{id}/messages
{"text": "How do I approve a new member?", "clientMessageId": "6f1c..."}
```

`text` is 2 to 500 characters after trimming, as for `/answers`, and `clientMessageId` is a UUID the
client chooses for the turn; either missing or wrong is `400 SOC-400-VALIDATION-COPILOT-MESSAGE`. The
answer is `202 Accepted` with the turn and `Location: .../messages?after=<seq>`:

```json
{"id": "...", "seq": 1, "author": "USER", "text": "How do I approve a new member?",
 "createdAt": "2026-12-26T10:00:00Z", "clientMessageId": "6f1c...", "turnStatus": "PENDING",
 "replyTo": null, "status": null, "reason": null, "message": null, "handoff": null,
 "citations": null, "figures": null}
```

- **Deduplication.** `clientMessageId` is unique per conversation. Sending it again with the same text
  returns the same turn as it is now (`turnStatus` `PENDING`, `PROCESSING` or `DONE`), with
  `Idempotent-Replayed: true`, and asks nothing again; the same id with other text is
  `409 SOC-409-IDEMPOTENCY-CONFLICT`. The same id in another conversation is a new turn. A retry is not
  counted against the rate limit.
- **Rate limit.** A new turn counts against the same 20 questions a minute per person as `/answers`
  (`429 SOC-429-RATE-LIMITED`, `503` if Redis is down).
- **Asynchronous answer.** Once the turn's transaction commits it is handed to a worker on this instance
  (at most 32 at once). The worker claims the turn for 30 s, answers it with the `/answers` engine and
  writes the reply as the next message. A turn whose hand-off was lost (a full worker pool, a restart, a
  worker that died) is picked up by a sweep every 5 s once its 10 s grace or its lease has passed. A
  turn is answered once: the reply is written only by the claim that still holds the turn.
- **The roles of the sending token.** A turn is answered with the roles of the token it was sent with,
  and only while the membership is still approved with that token's authorization version. If the
  member's roles change in between, the reply is a `FALLBACK` with reason `ACCESS_CHANGED` and nothing is
  read; the member asks again with their new token, and that answer is narrowed at once (AI-04 item 5).
- **Failures.** If the turn's access-log row cannot be written in time (`503` on `/answers`), or the
  worker fails, the turn is given back and tried again, 3 times in all; after that the reply is a
  `FALLBACK` with reason `AUDIT_UNAVAILABLE` or `UNAVAILABLE`, with nothing read.

Each turn writes one `access_log` row (`COPILOT_QUERY`, subject `copilot_message` and the turn's id)
before anything is read, as a question to `/answers` does. It stays one row however often the turn is
tried: the row is committed before the turn is answered, and a unique index keeps the first one when a
worker takes the turn over after a failure or a restart, or two workers write it at the same moment
(see [access-log.md](access-log.md#what-is-recorded)). A turn stopped with `ACCESS_CHANGED` before any
try began has none. `copilot_query_log` is different: it has a row for each time a safe query ran.

**Each turn is answered on its own.** The model receives the masked question of that turn only, never
the earlier turns or replies, so a follow-up such as "and for tenants?" is answered without what came
before (see Decisions in [SOC-181](../tasks/SOC-181.md)).

## Reading the conversation

`GET /api/v1/copilot/conversations/{id}/messages?after=0&limit=50` returns the messages with a `seq`
greater than `after`, oldest first, at most `limit` (1 to 100, default 50):

```json
{"items": [
   {"id": "...", "seq": 1, "author": "USER", "text": "How do I approve a new member? Rohit Sharma",
    "clientMessageId": "6f1c...", "turnStatus": "DONE", ...},
   {"id": "...", "seq": 2, "author": "ASSISTANT", "replyTo": "<the turn's id>", "status": "ANSWERED",
    "text": "Open Members and approve Rohit Sharma if the details match [1].", "reason": null,
    "message": null, "handoff": null, "citations": [{"index": 1, "sourceKind": "HELP", ...}], "figures": null}
 ],
 "nextAfter": null}
```

`nextAfter` is the `after` for the next page, or `null` when there is no more. A client polling for a
reply passes the `seq` of the last message it has. A reply's `status`, `reason`, `message`, `handoff`,
`citations` and `figures` are the [`/answers` response](copilot-answers.md#response) fields, `text` is its
`answer` (with the member's own words back where the model kept a placeholder), plus the conversation
reasons `ACCESS_CHANGED`, `AUDIT_UNAVAILABLE` and `UNAVAILABLE` above. An `ABSTAINED` reply carries the
`ASK_THE_COMMITTEE` handoff: the member can ask for a ticket draft.

## Ticket drafts

**The assistant never raises a ticket by itself (DNC-13).** A draft is made only when the member asks,
from one of their own questions, and a ticket is raised only when they confirm it.

```http
POST /api/v1/copilot/conversations/{id}/ticket-drafts
{"messageId": "<one of the member's turns in this conversation>"}
```

The turn must be answered (`turnStatus` `DONE`), otherwise
`409 SOC-409-INVALID-TRANSITION-COPILOT-TICKET-DRAFT`; a reply's id is `404`. The draft is suggested by
fixed rules from the member's question alone, with no model call and nothing from the assistant's
replies:

```json
{"id": "...", "conversationId": "...", "messageId": "...", "status": "DRAFT",
 "title": "The kitchen tap in B-1204 is leaking since Monday.",
 "description": "The kitchen tap in B-1204 is leaking since Monday. Who fixes it?",
 "category": "MAINTENANCE",
 "categories": ["MAINTENANCE", "SECURITY", "BILLING", "AMENITIES", "GOVERNANCE", "OTHER"],
 "ticketId": null, "createdAt": "...", "decidedAt": null}
```

The title is the question's first sentence (up to 120 characters), the description the question, and
the category the first of `SECURITY`, `BILLING`, `MAINTENANCE`, `AMENITIES`, `GOVERNANCE` whose words
appear in it, else `OTHER`. Asking again for the same question returns its open or confirmed draft
(`200`); after a discard a new draft can be made.

```http
POST /api/v1/copilot/ticket-drafts/{id}/confirm
{"title": "Kitchen tap leaking in B-1204", "description": "The kitchen tap is leaking since Monday.",
 "category": "MAINTENANCE"}
```

All three fields are required: the ticket is raised with exactly what the member confirms (title 1–200
and description 1–4000 characters, a category from `categories`, otherwise
`400 SOC-400-VALIDATION-COPILOT-TICKET-DRAFT`). It is the society helpdesk ticket of SOC-220/221, raised
as the member in the same transaction, with its `ticket_event` history row and
`helpdesk.ticket.raised` outbox event; the member then follows it at `GET /api/v1/tickets/{ticketId}`.
Confirming a confirmed draft again returns it with its `ticketId` and raises nothing. A discarded draft
cannot be confirmed, and a confirmed one cannot be discarded (`409`).

Only the society helpdesk destination is built: the "platform support ticket" for a society admin's
product problem (AI-03) needs a support desk that does not exist yet.

## What is stored, and for how long

**Retention class `COPILOT_CONVERSATION`: 30 days after the conversation's last message**
(`societix.copilot.conversations.retention`, at most 90 days). Each new message moves the date on, and the
conversation's `deleteAfter` shows it. The daily job `copilot.conversation-retention` then deletes the
conversation, all its messages and its drafts, each conversation in its own transaction with one
`DATA_DELETED` entry in the society's [audit log](audit-log.md) (`resourceType=copilot_conversation`). A
ticket raised from a draft is the helpdesk's and stays.

| Stored | How |
|---|---|
| What the member typed, and the reply text they were shown (with their own words) | AES-GCM ciphertext (`SOCIETIX_COPILOT_ENCRYPTION_KEY`, falling back to the phone key), until retention ends |
| Citations (with their excerpts) and figures of a reply | As returned to the member, until retention ends |
| The roles and authorization version a turn was sent with | Until retention ends |
| A draft's suggested title and description | Ciphertext, only while it is a draft; cleared on confirm or discard |
| The masked question sent to the model, the model's raw reply, the placeholder mapping | **Never stored** |

Nothing a member typed reaches a log line, metric or `toString`. Without an encryption key the routes
answer `503 SOC-503-SERVICE-UNAVAILABLE-COPILOT-CONVERSATION` rather than store text unprotected.

## Not yet covered

- Unit scope and redaction of other members' names in answers (AI-04 items 1 and 3), as for `/answers`:
  no unit-level source or template exists yet.
- A list of the member's conversations, and deleting one before its retention ends.
- Platform support tickets (AI-03's second destination).
- DPDP erasure (SOC-143) of a member's conversations ahead of retention.
- Not tried against live Bedrock.
