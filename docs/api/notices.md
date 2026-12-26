# General notices and circulars (SOC-166)

One notice model for circulars, emergency notices and minutes. A committee member drafts a notice; the
Secretary publishes it once. Publishing freezes the audience: the recipients and their notifications
are written in the same transaction. A published notice never changes. A correction is a new notice
that points at the original and goes to the original's recipients. SOC-160's AGM and EGM notices keep
their own model ([meetings](meetings.md)); they are the `MEETING_NOTICE` kind.

## Endpoints

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/notices` | committee | `201`, a `DRAFT` at version 0; needs `Idempotency-Key` |
| `PATCH` | `/api/v1/notices/{id}` | committee | changes a draft at `expectedVersion`; `409` once published |
| `POST` | `/api/v1/notices/{id}/publish` | `SECRETARY` | `{"expectedVersion": 1}`; `200 PUBLISHED`; needs `Idempotency-Key` |
| `POST` | `/api/v1/notices/{id}/corrections` | `SECRETARY` | `201`, a published correction; needs `Idempotency-Key` |
| `GET` | `/api/v1/notices?status=DRAFT\|PUBLISHED&page&size` | committee or `AUDITOR` | newest first |
| `GET` | `/api/v1/notices/{id}` | committee or `AUDITOR` | one notice, with `correctionIds` |
| `GET` | `/api/v1/notices/{id}/recipients?read=false&page&size` | committee or `AUDITOR` | frozen recipients; `read=false` lists who has not read it |
| `GET` | `/api/v1/me/notices` | any member | `{items, nextCursor: null}`: published notices sent to the caller, newest first (100 at most) |
| `GET` | `/api/v1/me/notices/{id}` | any member | one of them; `404` for a notice the caller was not sent |
| `POST` | `/api/v1/me/notices/{id}/read` | any member | records the first read; again keeps the first time |

```json
{ "kind": "CIRCULAR", "audience": "ALL_RESIDENTS", "title": "Water cut on Saturday",
  "bodyMarkdown": "The tank is cleaned on **Saturday** from 10 am.", "expiresOn": "2026-12-31" }
```

- `kind` is `CIRCULAR`, `EMERGENCY` or `MINUTES`. An emergency notice's notification title starts
  with "Emergency:". Circulating [meeting minutes](minutes.md) (SOC-168) publishes a `MINUTES`
  notice to `ALL_RESIDENTS`, and circulating them again publishes its correction.
- `audience` is `ALL_RESIDENTS` (every approved resident membership), `OWNERS` (those with the
  `OWNER` role) or `COMMITTEE` (those with a committee role). Guards are never in an audience. An
  audience with nobody in it is refused with `409`.
- `expiresOn` is optional and cannot be in the past. Recipients still see an expired notice, marked
  `"expired": true`.
- A correction takes `bodyMarkdown` and an optional `title` (default "Correction: " and the original
  title). It keeps the original's kind, audience and expiry, and goes to the original's recipients,
  not to whoever is in the audience now.
- A stale `expectedVersion` returns `409 SOC-409-STALE-VERSION`.

## Recipients and delivery

Each recipient gets one `governance_notice_delivery` row and one `notification.requested` outbox event
on their preferred channel, or the next available one along the SOC-31 route, in the publishing
transaction. The row keeps both channels, the event id and the first time the recipient read the
notice. SMS and WhatsApp get the body as plain text.

## Markdown allow-list

`bodyHtml` is rendered from `bodyMarkdown` with a fixed allow-list: paragraphs and line breaks, `#`
to `###` headings (rendered as `h2` to `h4`), `-` or `*` bullets, `1.` numbered items, `**bold**`,
`*italic*`, `` `code` `` and links to `https:`, `http:` or `mailto:` addresses (with
`rel="nofollow noopener noreferrer"`). Everything is HTML-escaped before any Markdown is read, so raw
HTML in a body is shown as text and never rendered (`NoticeMarkdownTest`).

## Not built yet

- **Attachments** wait for SOC-52's private file service (#69).
- **Meeting notices as a kind.** SOC-160's notice keeps its own append-only tables and proof of
  delivery; moving it onto `governance_notice` is a follow-up.
- Recipient names come with SOC-16's member display name.
