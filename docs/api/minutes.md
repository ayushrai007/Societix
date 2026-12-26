# Meeting minutes API

SOC-168 keeps the minutes of each general meeting as a record with revisions. The Secretary writes
the minutes, circulates them to the members, and names who may record their confirmation at a later
meeting: the Secretary, or committee members the Secretary names ([who confirms](#who-confirms)). The
confirmed text is frozen and kept as a PDF in the [society documents](documents.md). A copilot draft
(SOC-183) lands as a draft revision that a person edits and approves. Review item: GOV-07.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> DRAFT: first revision
    DRAFT --> DRAFT: new revision (HUMAN or AI_DRAFT)
    DRAFT --> CIRCULATED: circulate (current revision is HUMAN)
    CIRCULATED --> DRAFT: new HUMAN revision
    CIRCULATED --> CONFIRMED: confirm at a later meeting already held
    CONFIRMED --> [*]
```

- **One record per meeting.** The meeting's first revision creates its minutes. Minutes can be
  written once the meeting's scheduled time has passed.
- **Append-only revisions.** Every save is a new revision with the next number. A revision is never
  changed or removed, so every earlier text stays readable. `source` is `HUMAN`, or `AI_DRAFT` for a
  copilot draft.
- **Circulate.** The current revision is published as a general notice of kind `MINUTES` to every
  approved resident (`ALL_RESIDENTS`), through the [notice model](notices.md): the recipients are
  frozen at that moment and each gets one notification. The notice title is
  `Minutes of the <meeting type>: <meeting title>`, and its body is the revision's Markdown.
- **Revise after circulation.** A new revision returns circulated minutes to `DRAFT`. Circulating
  them again publishes a [correction](notices.md) of the earlier notice, which reaches the same
  frozen recipients, and raises `circulation.count`.
- **Confirm.** A member the minutes allow ([who confirms](#who-confirms)) records which later meeting
  confirmed the minutes. That meeting must be
  of the same society, scheduled after the minuted meeting, and already started. The circulated
  revision is frozen: its SHA-256 is kept, it is rendered as a PDF, and the PDF is stored as version 1
  of a `MINUTES` document in the society's `Minutes` folder, effective from the society's today. The
  folder is created with visibility `ALL_MEMBERS` if the society has none; an existing folder named
  `Minutes` (any case) keeps the visibility the Secretary gave it.
- **Frozen.** Confirmed minutes take no revision, circulation or second confirmation.
- **AI drafts.** `MinutesService.draftFromAi` adds an `AI_DRAFT` revision, creating the minutes if
  needed, but only while they are `DRAFT`. Minutes whose current revision is an AI draft cannot be
  circulated: a person first saves the text, changed or not, as a `HUMAN` revision. No HTTP endpoint
  takes `AI_DRAFT`; SOC-183 calls the service for the person who asked for the draft.

## Who may do what

| Role | Read minutes, revisions and confirmers | Save a revision, circulate, name confirmers | Confirm |
|---|---|---|---|
| `SECRETARY` | yes | yes | when allowed ([who confirms](#who-confirms)) |
| `TREASURER`, `COMMITTEE_MEMBER` | yes | no | when named |
| `AUDITOR` | yes | no | no |
| Everyone else | no (`403`) | no (`403`) | no (`403`) |

Members read circulated minutes as a notice (`GET /api/v1/me/notices`) and confirmed minutes as a
document (`GET /api/v1/documents`).

## Who confirms

[Decided 2026-12-26] Kanha: "it should be configurable. The secretary should be able to select a
person apart from himself as well for who can confirm the minutes of the meeting."

- **A society default.** The Secretary names the committee members who may confirm minutes
  (`PUT /api/v1/minutes-confirmers`), themselves among them or not. It applies to every minutes
  record without a list of its own, until that record is confirmed.
- **A list for one minutes record.** The Secretary names other members for one meeting's minutes
  (`PUT /api/v1/meetings/{meetingId}/minutes/confirmers`), in place of the default. The list is
  set while the minutes are a draft: circulated minutes are first reopened by a new revision, and
  confirmed minutes never change. An empty list returns the record to the default.
- **Nothing named.** With no list of its own and an empty or missing default, any member holding the
  `SECRETARY` role confirms, as before this change.
- **Named and on the committee.** Only a member the list names can confirm, and only while they hold
  a committee role (`SECRETARY`, `TREASURER` or `COMMITTEE_MEMBER`) in an approved membership; the
  roles are read from the society at the moment of confirming, not from the token. Anyone else is
  refused with `403 SOC-403-GOVERNANCE`, before the state of the minutes is checked.
- **One named person is enough. [Decided 2026-12-26]** Any one member on the list confirms alone; the
  other named members need not confirm too.
- **Only committee members can be named. [Decided 2026-12-26]** At most 20, each once, each an approved
  membership holding a committee role when named; not the auditor, a resident without a committee role,
  or anyone outside the committee. Naming anyone else is `400 SOC-400-GOVERNANCE`.
- **History.** Each change is a new numbered list in `governance_minutes_confirmers`; no list is
  changed or removed, and each one writes `MINUTES_CONFIRMERS_NAMED` to the audit log.
- **Concurrency.** A change of the default and a confirmation never interleave: the confirmation holds
  a shared lock on the society's confirmers until it commits, and a change of the default waits for it
  (or the confirmation waits for the change and then reads it). This holds for a confirmation written
  straight to the database too: V64's confirmer trigger takes the same lock, shared, before it reads the
  default. A record's own list and its confirmation both lock the minutes row. Every path takes the minutes
  row first and then the confirmers lock, as a direct `UPDATE` must (it holds the row when its trigger
  runs); a change of the default locks no minutes row.

`minutes.confirmers` says who may confirm now: `source` is `MINUTES` (the record's own list),
`SOCIETY` (the default) or `SECRETARY` (no one named; `membershipIds` is then empty), and `own` is
the record's own list, whose `version` a change of it names:

```json
"confirmers": {
  "source": "MINUTES",
  "membershipIds": ["membership id", "membership id"],
  "own": { "version": 2, "membershipIds": ["membership id", "membership id"],
           "namedBy": "membership id", "namedAt": "2026-12-26T09:00:00Z" }
}
```

## Endpoints

All endpoints need a verified Firebase ID token and work in the request's verified society; a meeting
of another society answers `404`. Errors use `application/problem+json`: governance rules answer
`SOC-400-GOVERNANCE`, `SOC-404-GOVERNANCE` or `SOC-409-GOVERNANCE`, and the
[shared codes](conventions.md#error-code-catalogue) apply otherwise.

| Method | Path | Who | Result |
|---|---|---|---|
| `GET` | `/api/v1/meetings/{meetingId}/minutes` | committee, auditor | `200` with the minutes and their current revision |
| `GET` | `/api/v1/meetings/{meetingId}/minutes/revisions` | committee, auditor | `200` `{items, nextCursor}`, newest first |
| `GET` | `/api/v1/meetings/{meetingId}/minutes/revisions/{revision}` | committee, auditor | `200` with that revision |
| `POST` | `/api/v1/meetings/{meetingId}/minutes/revisions` | `SECRETARY` | `201` with the minutes |
| `POST` | `/api/v1/meetings/{meetingId}/minutes/circulate` | `SECRETARY` | `200` with the minutes |
| `PUT` | `/api/v1/meetings/{meetingId}/minutes/confirmers` | `SECRETARY` | `200` with the minutes |
| `POST` | `/api/v1/meetings/{meetingId}/minutes/confirm` | a member the minutes allow | `200` with the minutes |
| `GET` | `/api/v1/minutes-confirmers` | committee, auditor | `200` with the society's default list |
| `PUT` | `/api/v1/minutes-confirmers` | `SECRETARY` | `200` with the society's default list |

Every `POST` needs an `Idempotency-Key` header and an `expectedVersion`: the minutes' `version`, or
`0` for the meeting's first revision. A different version answers `409 SOC-409-STALE-VERSION` and
changes nothing. The same key with the same request replays the first response with
`Idempotent-Replayed: true`.

### Name confirmers

```json
{ "expectedVersion": 1, "membershipIds": ["membership id", "membership id"] }
```

The same body for the society default and for one minutes record. `expectedVersion` is the version of
the list being replaced, `0` when there is none: the default's `version`, or `confirmers.own.version`
of the minutes. A different version answers `409 SOC-409-STALE-VERSION`. A `PUT` that names the same
members as the current list changes nothing and answers that list, so a retry is safe; these two
endpoints take no `Idempotency-Key`. `400 SOC-400-GOVERNANCE` when a member is named twice, more than 20
are named, or one is not an approved committee member of this society; `409 SOC-409-GOVERNANCE` for a
minutes record that is circulated or confirmed. The society default answers:

```json
{ "version": 3, "membershipIds": ["membership id"], "namedBy": "membership id", "namedAt": "2026-12-26T09:00:00Z" }
```

`version` `0` with an empty `membershipIds` and null `namedBy` and `namedAt` means no default was ever
named.

### Save a revision

```json
{ "expectedVersion": 2, "bodyMarkdown": "1. The accounts for 2025-26 were adopted.", "note": "After comments" }
```

`bodyMarkdown` is 1 to 20,000 characters, the same limit and Markdown allow-list as a notice body;
`note` is at most 500. `Location` is `/api/v1/meetings/{meetingId}/minutes/revisions/{n}`. A meeting
that has not started answers `409`, and so do confirmed minutes.

### Circulate

```json
{ "expectedVersion": 2 }
```

Refused with `409` when the minutes are already circulated or confirmed, when the current revision
is an AI draft, or when no approved resident is in the audience.

### Confirm

```json
{ "expectedVersion": 3, "confirmingMeetingId": "9b0e…" }
```

Refused with `403 SOC-403-GOVERNANCE` when the caller may not confirm these minutes
([who confirms](#who-confirms)), whatever their state. Refused with `409` unless the minutes are
circulated, and when the confirming meeting has not started yet; with `400` when the confirming meeting is not a meeting of this society or is not later
than the minuted meeting. Also refused with `400 SOC-400-GOVERNANCE` when [the PDF](#the-pdf) cannot
show the circulated revision's text, the meeting's title or venue, or the confirming meeting's title
exactly. The `detail` names each kind of text, where it first occurs (line and column, counted in
characters from 1, in the revision's Markdown) and up to three of its characters, for example:

```text
The minutes PDF cannot show this text exactly, so the minutes were not confirmed. In revision 2:
Devanagari script at line 3, column 1 (स U+0938, भ U+092D, U+0947). The PDF shows Latin, Greek and
Cyrillic text with common punctuation and symbols such as the rupee sign; other scripts, Indian scripts
among them, are not supported in the PDF yet. Save and circulate a revision without that text, or
correct the meeting, then confirm again.
```

Nothing is frozen, stored, published or audited, and the minutes stay `CIRCULATED`
at the same version. Circulation itself is not checked, because notices carry any text.

### The minutes

```json
{
  "id": "c2d4…",
  "meetingId": "77a1…",
  "status": "CONFIRMED",
  "version": 6,
  "current": {
    "id": "e5f0…",
    "revision": 3,
    "source": "HUMAN",
    "bodyMarkdown": "1. The accounts for 2025-26 were adopted.\n…",
    "note": null,
    "createdBy": "membership id",
    "createdAt": "2026-12-20T10:00:00Z"
  },
  "circulation": {
    "revision": 3,
    "noticeId": "4a8b…",
    "circulatedBy": "membership id",
    "circulatedAt": "2026-12-20T10:05:00Z",
    "count": 2
  },
  "confirmers": { "source": "SECRETARY", "membershipIds": [],
                  "own": { "version": 0, "membershipIds": [], "namedBy": null, "namedAt": null } },
  "confirmation": {
    "revision": 3,
    "confirmingMeetingId": "9b0e…",
    "confirmedBy": "membership id",
    "confirmedAt": "2026-12-26T12:00:00Z",
    "textSha256": "64 hex characters",
    "documentId": "a41e…",
    "documentVersionId": "f03c…",
    "pdfFileId": "3f9a…",
    "pdfSha256": "64 hex characters"
  },
  "createdBy": "membership id",
  "createdAt": "2026-12-19T09:00:00Z",
  "updatedAt": "2026-12-26T12:00:00Z"
}
```

`circulation` is null until the first circulation and keeps the latest one while a newer revision
waits. `confirmation` is null until the minutes are confirmed.

## The PDF

Societix renders the PDF itself, with Apache PDFBox (Apache License 2.0): A4, the heading
`Minutes of the <meeting type>: <meeting title>`, when and where the meeting was held, the meeting that
confirmed it, the revision number and confirmation date, then the revision's text as plain text. Every
page ends with the text's SHA-256 and a page number. The output depends only on these inputs (the
font is fixed; the PDF's dates and document id come from the confirmation), so the same minutes render
the same bytes.

The text is set in Noto Sans Regular 2.015, embedded as a subset, so the PDF shows and carries exactly
the approved characters: copying or extracting its text gives the printed text back, with only the
line wrapping changed. The printed text is the revision's Markdown as plain text: link targets are
written out after their text, and `#` heading marks, `**` and backticks are left out. Spaces and tabs are layout: a run of them between words becomes one space or a
line break.

No character is ever replaced. The PDF shows only text that needs no OpenType shaping, because PDFBox
lays text out glyph by glyph: Latin (accented letters and Indian transliteration such as `Ś`, `ā` and
`ṭ` included), Greek and Cyrillic letters, and the punctuation, digits and symbols that Noto Sans covers,
such as `₹`, `€`, curly quotes and dashes. Confirmation is refused (see above) for anything else:

| Refused | Why |
|---|---|
| Devanagari and every other script outside Latin, Greek and Cyrillic | They need shaping (conjuncts, reordered vowel signs, mark positioning) that PDFBox does not do fully; PDFBox 3.0.8 draws some Devanagari clusters wrongly and its text layer drops the letters of conjuncts |
| Combining marks, such as `e` followed by U+0301 | Their position needs shaping; type the accented letter as one character |
| Ligature characters U+FB00 to U+FB06, such as `ﬁ` | Text extraction spells them as their letters, so the PDF would not give them back |
| Control and invisible formatting characters, such as U+200B | They have no visible form |
| Characters Noto Sans lacks, such as emoji | Nothing to draw |

The font file is `backend/src/main/resources/fonts/NotoSans-Regular.ttf` (621,572 bytes, SHA-256
`478c558ea716033cd60c03438f628dfa75694dcf6b5f6d505a2f05fd2b4f3823`), the hinted build of Noto Sans
2.015 from the Noto project's distribution (`notofonts/notofonts.github.io`,
`fonts/NotoSans/hinted/ttf/`), released by `notofonts/latin-greek-cyrillic`. It is licensed under the
SIL Open Font License 1.1, whose text is next to it in `fonts/OFL.txt` (SHA-256
`cee9892f9f0cc8fe882c9e9537ee6a89621d86ee7ceaf70b02e2b2b1c25c061a`). The OFL allows embedding the font
in documents and shipping it with the application. A subset of about 8 KB goes into each PDF.

The PDF is stored through `StoredFiles.store` as a `DOCUMENT` file created by the confirming member's
membership, then published through the document repository like an upload, which writes
`governance.document.published`. `pdfSha256` is the SHA-256 of the stored bytes, the same value as the
file's `sha256`.

## Audit

Each circulation writes `MINUTES_CIRCULATED` (operation id: the notice's id) and the confirmation
writes `MINUTES_CONFIRMED` (operation id: the minutes' id) to the [audit log](audit-log.md), both with
resource `governance_minutes`. Each new confirmers list writes `MINUTES_CONFIRMERS_NAMED` (operation id:
the list's id), with resource `governance_minutes` for a record's own list and
`governance_minutes_confirmers` (the list's id) for the society default. Revisions write no audit entry; the append-only revisions table is the
record.

## Database

V57 adds `governance_minutes` and `governance_minutes_revision`, both under forced tenant RLS
([ERD](../diagrams/erd/governance.md)). The runtime role cannot delete either, cannot change a
revision, and updates only the columns the commands set. Triggers keep the rules even for a direct
SQL write:

- a revision's number is the next one, and confirmed minutes take none; saving a revision makes it
  current and returns circulated minutes to `DRAFT`;
- minutes start as an empty draft and are never left without a revision (checked at commit);
- the state moves only `DRAFT` to `CIRCULATED` (current revision `HUMAN`), `CIRCULATED` to `DRAFT`
  (with a new revision) and `CIRCULATED` to `CONFIRMED`;
- a confirmation names a later meeting that had started by then, the text hash matches the confirmed
  revision, and the PDF is a `MINUTES` document version whose file has that hash;
- confirmed minutes never change, and nothing is removed.

V64 adds `governance_minutes_confirmers`, one row per list (`minutes_id` null for the society default),
under forced tenant RLS and append-only for every role. Its triggers keep each scope's versions
contiguous, take a record's list only while the record is a draft, and name only distinct approved
committee members of the society. A trigger on `governance_minutes` refuses a confirmation by anyone the
minutes do not allow, even one written straight to the table.

## Not built yet

- Amending minutes at the confirming meeting itself ("confirmed with amendments"): today an amendment
  is a new revision, circulated again, before confirmation.
- A link from the confirmation to a recorded resolution or vote of the confirming meeting; there is no
  resolution record yet.
- Minutes of committee meetings: meetings are general meetings only (`AGM`, `EGM`,
  `COMMITTEE_ELECTION`), so minutes always go to every approved resident.
- PDFs in Indian scripts (a follow-up): today minutes with Devanagari or another Indian script cannot
  be confirmed. It needs a renderer with full OpenType shaping (for example HarfBuzz) before the PDF
  is drawn, and Noto Sans Devanagari or the script's Noto font embedded. Until then such minutes must
  be confirmed in a Latin-script revision, for example a transliteration or an English translation.
- A warning at circulation that the text cannot be confirmed as it stands.
- SOC-183's copilot call into `draftFromAi`.
