# Private files API

SOC-52 stores files such as ticket photos, contracts, receipt proofs and society documents. A file
is private to its society. It is uploaded once, scanned, attached to the record that owns it, and
from then on downloaded only through that record. Review item: PLT-04.

## Rules

- **No public or permanent links.** Every link is signed and short-lived: 15 minutes to upload,
  5 minutes to download.
- **Download only through the owner.** No file endpoint returns content or a download link. The
  record that owns a file (a ticket, a document, a bill) checks the caller's access and then asks
  for a grant.
- **No file names.** Societix never stores or logs the name a file had on the uploader's device.
  Storage keys are random ids, and a downloaded file is named from its purpose and id, for example
  `ticket-photo-3f9a1c2e.png`.
- **Allow-list only.** A file must be one of six content types, and its bytes must really be the
  declared type.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's file id answers `404`.

## Purposes

The purpose fixes what a file may be, how large, and how long it is kept.

| Purpose | Allowed content | Size limit | Retention class | Uploaded by |
|---|---|---|---|---|
| `TICKET_PHOTO` | JPEG, PNG, WebP | 10 MiB | `OPERATIONAL` | a member |
| `DOCUMENT` | PDF, JPEG, PNG, CSV, XLSX | 25 MiB | `PERMANENT` | a member |
| `CONTRACT` | PDF, JPEG, PNG | 25 MiB | `FINANCIAL` | a member |
| `BILL_PDF` | PDF | 5 MiB | `FINANCIAL` | Societix only (SOC-101) |
| `RECEIPT_PROOF` | PDF, JPEG, PNG, WebP | 10 MiB | `FINANCIAL` | a member |
| `REPORT_EXPORT` | CSV, PDF, XLSX | 50 MiB | `TRANSIENT` | Societix only (SOC-25) |
| `MOVE_DOCUMENT` | PDF, JPEG, PNG | 10 MiB | `OPERATIONAL` | a member |

Original import files (SOC-200, SOC-201) use `DOCUMENT`.

## Retention

| Retention class | Kept for | Starts |
|---|---|---|
| `TRANSIENT` | 7 days | when the file is attached to its owner |
| `OPERATIONAL` | 1 year | when the file is attached to its owner |
| `FINANCIAL` | 8 years | when the file is attached to its owner |
| `PERMANENT` | until its owner removes it | never expires on its own |
| any, while no record owns the file | 24 hours | when the upload is created, or when it is rejected |

These periods were decided on 2026-12-23 as Societix defaults
([ADR-0010](../adr/0010-private-file-storage-scan-and-retention.md)). Counsel has not confirmed
them; that is SOC-58.

The daily job `platform.file-retention` deletes every file whose `deleteAfter` has passed. It removes
the bytes from storage, marks the row `DELETED` and writes one `DATA_DELETED` entry to the society's
[audit log](audit-log.md), with the file id as the operation id. The metadata row is kept as proof
of the deletion; the application role cannot delete it. A file past its `deleteAfter` already stops
being downloadable before the job runs.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING_UPLOAD: POST /uploads
    PENDING_UPLOAD --> SCANNING: POST /uploads/{fileId}/complete
    SCANNING --> AVAILABLE: content is the declared, allowed type
    SCANNING --> REJECTED: content is something else
    PENDING_UPLOAD --> DELETED: never completed (24 hours)
    AVAILABLE --> DELETED: retention ended
    REJECTED --> DELETED: 24 hours after rejection
    DELETED --> [*]
```

The database refuses any other move, and a `DELETED` file never changes again.

## Endpoints

Every endpoint needs a verified Firebase ID token and one of the roles `SECRETARY`, `TREASURER`,
`COMMITTEE_MEMBER`, `OWNER`, `TENANT` or `GUARD`. Errors use `application/problem+json`.

| Method | Path | Result |
|---|---|---|
| `POST` | `/api/v1/uploads` | `201` with the file and its upload link |
| `GET` | `/api/v1/uploads/{fileId}` | `200` with the file's status. Uploader only |
| `POST` | `/api/v1/uploads/{fileId}/complete` | `200` with the file, now `AVAILABLE` or `REJECTED`. Uploader only |

### Start an upload

`POST /api/v1/uploads`, with an optional `Idempotency-Key` header.

```json
{ "purpose": "TICKET_PHOTO", "contentType": "image/png", "size": 482113 }
```

```json
{
  "fileId": "3f9a1c2e-6d0b-4c1a-9a55-1f2f3b0f9d10",
  "status": "PENDING_UPLOAD",
  "purpose": "TICKET_PHOTO",
  "contentType": "image/png",
  "sizeBytes": 482113,
  "maxSizeBytes": 10485760,
  "retentionClass": "OPERATIONAL",
  "deleteAfter": "2026-12-24T10:15:00Z",
  "sha256": null,
  "rejectionReason": null,
  "upload": {
    "method": "PUT",
    "url": "https://api.example/files/local/8b1c…?expires=…&max=482113&type=image/png&sig=…",
    "headers": { "Content-Type": "image/png" },
    "expiresAt": "2026-12-23T10:30:00Z"
  }
}
```

- The request is refused with `400 SOC-400-VALIDATION` before any link is issued when the purpose
  is unknown or reserved for Societix, the content type is not allowed for the purpose, or `size`
  is below 1 or above the purpose's limit.
- With an `Idempotency-Key`, repeating the same request returns the same file. If that file is no
  longer waiting for bytes, `upload` is `null`. The same key with a different purpose, content type
  or size answers `409 SOC-409-IDEMPOTENCY-CONFLICT`. Keys are per member.

### Send the bytes

Send one `PUT` to `upload.url` with exactly the headers in `upload.headers` and the file as the
body. No `Authorization` header is needed: the signature on the link is the authorization.

| Answer | Meaning |
|---|---|
| `204` | Stored |
| `403` | The link is invalid, was altered, or has expired |
| `409` | The link was already used. An upload cannot be replaced |
| `413` | The body is larger than the size given when the upload was started |
| `415` | `Content-Type` is not the one the link was issued for |

### Complete the upload

`POST /api/v1/uploads/{fileId}/complete` scans the stored bytes and answers with the file.

- `AVAILABLE`: the bytes are the declared type. `sha256` holds their checksum and `sizeBytes` the
  real size.
- `REJECTED`: `rejectionReason` is `UNRECOGNISED_CONTENT` (not an allowed type), `TYPE_MISMATCH`
  (an allowed type, but not the declared one) or `TOO_LARGE`. The bytes are removed at once. Start
  a new upload to try again.
- `409 SOC-409-CONFLICT`: nothing has been uploaded yet.
- Calling it again is safe: a finished file is returned unchanged.

**What the scan is.** The first scanner reads the file's leading bytes and accepts it only when
they are the declared, allow-listed type. This stops a script or program renamed as a picture. It
is **not** an antivirus engine: it does not find malware inside a valid PDF or spreadsheet. An
engine plugs in behind the same `FileScanner` interface (SOC-57); until then, treat downloaded files as
untrusted.

## Using files from another module

Modules use the `files` named interface of the platform module
(`com.societix.platform.files.StoredFiles`).

1. **Attach.** When a record is created or changed with file ids, call
   `attach(tenantId, fileId, purpose, new OwnerRecord("ticket", ticketId), uploadedBy)` in the same
   transaction. It succeeds only for an `AVAILABLE`, unattached file of that purpose that the same
   member uploaded in this society; otherwise the request fails with `400 SOC-400-VALIDATION`.
   Attaching starts the retention period. A file keeps its first owner for good.
2. **Grant.** In the owning record's download endpoint, first check that the caller may read the
   record, then return `grant(tenantId, fileId, owner)`: a link and its `expiresAt`, five minutes
   ahead. A file the record does not own answers `404`.

A download is served as an attachment with `X-Content-Type-Options: nosniff` and
`Cache-Control: no-store`, so a browser neither renders nor caches it.

## Storage

File bytes sit behind an `ObjectStorage` interface with five operations: issue an upload link,
issue a download link, read an object's size, open it, delete it. The only adapter today keeps
objects on a local disk (`SOCIETIX_FILES_LOCAL_ROOT`) and serves them from this backend at
`/files/local/{key}` with links signed by `SOCIETIX_FILES_SIGNING_KEY`. A cloud adapter replaces it
without changing any caller. Settings are in the
[configuration reference](../standards/configuration.md#files).

## Not built yet

- No record owns files yet. Ticket attachments (SOC-221), society documents (SOC-165) and bill
  documents (SOC-101) add the first owning endpoints.
- Societix-generated files (`BILL_PDF`, `REPORT_EXPORT`) need a server-side writer, which arrives
  with SOC-101 and SOC-25.
- Downloads are not logged yet; the access log is SOC-144.
- No antivirus engine (SOC-57) and no cloud storage adapter (SOC-56).
- Backups of the storage folder are not covered: a file deleted by retention may survive in a backup
  until that backup expires.
