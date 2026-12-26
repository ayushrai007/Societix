# Society documents API

SOC-165 keeps a society's records in one place: bylaws, its registration certificate, audit reports,
minutes, contracts and policies. Folders decide who may read them. Every document keeps all its
versions, each with the date from which it is in force, so a member, an auditor or the copilot
(SOC-180) can tell which version applied on a given day. Review item: GOV-04.

Members have a right to inspect society records (inferred, not yet confirmed by counsel), so the
default folder for member-facing records is `ALL_MEMBERS`.

## Rules

- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). A folder or document of another society answers
  `404`, as if it did not exist.
- **Folder visibility.** A caller sees only folders, documents and versions their roles may read. A
  document in any other folder answers `404`, also on download.
- **Append-only versions.** A version is never changed or removed. Publishing a new version records,
  once, that it supersedes the one before. Folders never change, and nothing here is ever deleted.
- **Files.** A version owns one private file of purpose `DOCUMENT` (PDF, JPEG, PNG, CSV or XLSX, up
  to 25 MiB, kept until removed). Upload it first through [private files](files.md); only the member
  who uploaded it can publish it, and a file belongs to one version for good.
- **No file content or permanent link** is in any response. A download is a five-minute grant, and
  every grant is recorded in the [access log](access-log.md).

## Who may do what

| Role | Reads folders with visibility | Creates folders | Publishes documents and versions |
|---|---|---|---|
| `SECRETARY` | all four | yes | yes |
| `TREASURER`, `COMMITTEE_MEMBER` | all four | no | yes |
| `AUDITOR` | `ALL_MEMBERS`, `OWNERS`, `AUDITOR` | no | no |
| `OWNER` | `ALL_MEMBERS`, `OWNERS` | no | no |
| `TENANT` | `ALL_MEMBERS` | no | no |
| `GUARD`, `FACILITY_MANAGER`, `ACCOUNTANT` | none: every document endpoint answers `403` | no | no |

So the visibilities mean:

| Visibility | Readers |
|---|---|
| `ALL_MEMBERS` | Every approved resident member, owners and tenants alike, plus the committee and the auditor |
| `OWNERS` | Members holding `OWNER`, plus the committee and the auditor |
| `COMMITTEE` | The managing committee only |
| `AUDITOR` | The auditor and the committee |

A member with several roles reads everything any of them may. Readers are decided from the roles in
the verified token, which carry the membership's current authorization version. Guards and staff
read no folder: no visibility includes them yet. Letting a folder name them is a follow-up decision.

## Versions and effective dates

`effectiveFrom` is a society-local calendar date. A `BYLAW` version must give one; for other kinds it
defaults to the society's today. A new version cannot take effect before the version it supersedes.

On a given day, the version **in force** is the newest version whose `effectiveFrom` has been
reached. Each version has a `status` worked out for the society's today:

| Status | Meaning |
|---|---|
| `UPCOMING` | Its `effectiveFrom` is after today |
| `IN_FORCE` | The newest version whose `effectiveFrom` has been reached |
| `SUPERSEDED` | A later version has taken effect |

`supersededBy` (with `supersededByVersion` and `supersededAt`) is set on a version when the next
version is published, even if that next version takes effect later. `effectiveUntil` is then the
next version's `effectiveFrom`: the old version stays in force until that day.

The document's own `version` is the number of its newest version. It is the `expectedVersion` for
the next `POST /api/v1/documents/{id}/versions`.

## Endpoints

All endpoints need a verified Firebase ID token. Errors use `application/problem+json` with the
[shared codes](conventions.md#error-code-catalogue).

| Method | Path | Who | Result |
|---|---|---|---|
| `POST` | `/api/v1/document-folders` | `SECRETARY` | `201` with the folder |
| `GET` | `/api/v1/document-folders` | readers | `200` `{items, nextCursor}`, folders the caller may read, by name |
| `GET` | `/api/v1/document-folders/{folderId}` | readers | `200` with the folder |
| `POST` | `/api/v1/documents` | committee | `201` with the document and its first version |
| `GET` | `/api/v1/documents` | readers | `200` `{items, nextCursor}`, newest first |
| `GET` | `/api/v1/documents/{documentId}` | readers | `200` with the document and every version, oldest first |
| `POST` | `/api/v1/documents/{documentId}/versions` | committee | `201` with the new version |
| `GET` | `/api/v1/documents/{documentId}/versions/{version}` | readers | `200` with that version |
| `GET` | `/api/v1/documents/{documentId}/download` | readers | `200` with a five-minute download grant |

"Readers" are `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT` and `AUDITOR`, each
limited to the folders above. "Committee" is `SECRETARY`, `TREASURER` and `COMMITTEE_MEMBER`.

### Create a folder

`POST /api/v1/document-folders` with a required `Idempotency-Key` header.

```json
{ "name": "Bylaws", "visibility": "ALL_MEMBERS" }
```

```json
{
  "id": "6f1c…",
  "name": "Bylaws",
  "visibility": "ALL_MEMBERS",
  "createdBy": "membership id",
  "createdAt": "2026-12-25T05:30:00Z"
}
```

`name` is 1 to 100 characters. A second folder with the same name, ignoring case, answers
`409 SOC-409-CONFLICT`. A folder's visibility cannot be changed: file documents for another audience
in another folder.

### Publish a document

Upload the file first (`POST /api/v1/uploads` with purpose `DOCUMENT`, send the bytes, then
`POST /api/v1/uploads/{fileId}/complete`). Then `POST /api/v1/documents` with a required
`Idempotency-Key` header:

```json
{
  "folderId": "6f1c…",
  "kind": "BYLAW",
  "title": "Model bye-laws as adopted",
  "fileId": "3f9a…",
  "effectiveFrom": "2021-04-01",
  "note": "Adopted at the AGM of 14 March 2021"
}
```

`kind` is one of `BYLAW`, `REGISTRATION`, `AUDIT_REPORT`, `MINUTES`, `CONTRACT`, `POLICY` and cannot
change. `title` is 1 to 200 characters and `note` at most 500. The response is the document:

```json
{
  "id": "a41e…",
  "folderId": "6f1c…",
  "visibility": "ALL_MEMBERS",
  "kind": "BYLAW",
  "title": "Model bye-laws as adopted",
  "version": 1,
  "inForce": { "…": "the version in force today, or null" },
  "latest": { "…": "the newest version" },
  "versions": [
    {
      "id": "c0d2…",
      "version": 1,
      "status": "IN_FORCE",
      "effectiveFrom": "2021-04-01",
      "effectiveUntil": null,
      "supersededBy": null,
      "supersededByVersion": null,
      "supersededAt": null,
      "note": "Adopted at the AGM of 14 March 2021",
      "fileId": "3f9a…",
      "publishedBy": "membership id",
      "publishedAt": "2026-12-25T05:31:00Z"
    }
  ],
  "createdBy": "membership id",
  "createdAt": "2026-12-25T05:31:00Z",
  "updatedAt": "2026-12-25T05:31:00Z"
}
```

| Problem | Answer |
|---|---|
| A `BYLAW` without `effectiveFrom`, a blank title, or a file that is not an available `DOCUMENT` upload of the caller's in this society (or already belongs to a version) | `400 SOC-400-VALIDATION` |
| The folder does not exist in this society | `404 SOC-404-NOT-FOUND` |
| The same `Idempotency-Key` with a different body | `409 SOC-409-IDEMPOTENCY-CONFLICT` |

Repeating the same request with the same key returns the original `201`, body and `Location` with
`Idempotent-Replayed: true`, and publishes nothing again.

### Publish a new version

`POST /api/v1/documents/{documentId}/versions` with a required `Idempotency-Key` header:

```json
{ "expectedVersion": 1, "fileId": "9b7d…", "effectiveFrom": "2027-04-01", "note": "Amended by SGM" }
```

The answer is `201` with the new version and `Location: /api/v1/documents/{id}/versions/2`. The
previous version gets `supersededBy` at once and stays in force until the new `effectiveFrom`.

| Problem | Answer |
|---|---|
| `expectedVersion` is not the document's current `version` | `409 SOC-409-STALE-VERSION`; nothing changes |
| `effectiveFrom` is before the superseded version's, or missing for a `BYLAW`; the file is not usable | `400 SOC-400-VALIDATION` |
| The document does not exist in this society | `404 SOC-404-NOT-FOUND` |

### List documents

`GET /api/v1/documents?folderId=&kind=&limit=50&cursor=` lists the documents the caller may read,
newest first. `folderId` and `kind` are optional filters; `limit` is 1 to 100 (default 50). Each item
has `inForce` and `latest` but no `versions` (`null`); read the document for its full history.

### Download

`GET /api/v1/documents/{documentId}/download` returns a grant for the version in force today, or,
when no version has taken effect yet, the newest. `?version=2` asks for a given version.

```json
{
  "documentId": "a41e…",
  "version": 1,
  "url": "https://api.example/files/local/…?expires=…&sig=…",
  "expiresAt": "2026-12-25T05:36:00Z"
}
```

The response has `Cache-Control: no-store`. The link works for five minutes and serves the file as
an attachment named from its purpose and id. Each grant writes one `DOWNLOAD` row in the
[access log](access-log.md) with the caller's identity and membership, subject `stored_file` and the
version's file id. If that row cannot be written, no link is issued. An unknown version is `404`; a
version below 1 is `400`.

## Events for the knowledge index

Creating a document writes `governance.document.published` for version 1. Each later version writes
`governance.document.published` for itself and `governance.document.superseded` for the version it
supersedes, in the same transaction. The payloads carry ids, kind, version numbers, effective dates
and the folder's visibility, never titles, notes or file contents. See
[events](events.md#governancedocument-soc-165).

SOC-180's knowledge index consumes them. Its handler is not built yet, so both types are
`AWAITING_CONSUMER`: they are retried and then parked, and SOC-180 replays them when it adds the
handler.

## Database

V53 adds `society_document_folder`, `society_document` and `society_document_version`, all under
forced tenant RLS ([ERD](../diagrams/erd/governance.md)). The runtime role can insert, read, and
update only the columns the publishing triggers change. Triggers keep the rules even for a direct SQL
write:

- a version number is the next one for its document, and its `effective_from` is not before the
  previous version's;
- inserting a version sets the previous version's `superseded_by` and `superseded_at` and raises the
  document's `version`; nothing else changes a version, and a document changes only that way;
- a document is never left without a version (checked at commit);
- no folder, document or version can be deleted, and a folder never changes.

## Confirmed minutes

Confirming [meeting minutes](minutes.md) (SOC-168) stores their PDF as version 1 of a new `MINUTES`
document in the society's `Minutes` folder, published by the Secretary who confirmed them. The folder
is created with visibility `ALL_MEMBERS` when the society has none.

## Not built yet

- No `PUT` for a folder's visibility or name, and no move of a document between folders.
- No withdrawal of an upcoming version before it takes effect.
- No folder visibility for guards or staff.
- Document changes write no [audit log](audit-log.md) entry; the versions table is the record.
- The SOC-180 consumer of the two events.
