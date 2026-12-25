# ADR-0010: Private file storage, scanning and retention

- **Status** Accepted
- **Date** 2026-12-23
- **Deciders** Shree (SOC-52 owner); reviewers of the SOC-52 pull request

## Context

SOC-52 adds the private file service that bills, tickets, documents, receipts, reports, moves and
imports all depend on. Its ticket left three questions open and said not to guess them: the storage
provider, the malware scanner, and the retention period of each retention class. No hosting
provider has been chosen for Societix, so there is no object storage or managed scanner to build
against, and counsel has not been asked about record-keeping periods.

Waiting for those answers would block SOC-101 (bill documents), SOC-165 (society documents), SOC-221
(ticket attachments) and SOC-200 (import files).

## Decision

### 1. Storage: a vendor-neutral interface with a local-disk adapter

File bytes sit behind the `ObjectStorage` interface (issue an upload link, issue a download link,
read size, open, delete). The only adapter is `LocalDiskObjectStorage`: objects live in a folder
under a random key, and this backend serves them at `/files/local/{key}` with links it signs itself
(HMAC-SHA256, `SOCIETIX_FILES_SIGNING_KEY`).

A cloud adapter is added when hosting is chosen: **SOC-56**.

### 2. Scanning: a scanner interface that checks the real content type

Uploads pass through the `FileScanner` interface before they become available. The first
implementation, `ContentTypeScanner`, reads the leading bytes and accepts a file only when it really
is the declared type and that type is on the allow-list (PDF, JPEG, PNG, WebP, CSV, XLSX).

This is not an antivirus engine. It does not detect malware inside a valid file. The API page says
so, and downloads are served as attachments with `nosniff` so a browser does not render them.

An antivirus engine is added behind the same interface: **SOC-57**.

### 3. Retention: four classes with Societix default periods

| Retention class | Files | Kept for |
|---|---|---|
| `TRANSIENT` | Report exports | 7 days |
| `OPERATIONAL` | Ticket photos, move documents | 1 year |
| `FINANCIAL` | Bill PDFs, receipt proofs, contracts | 8 years |
| `PERMANENT` | Society documents such as bylaws, and import source files | Until the owner removes them |
| (no owner) | Abandoned, unattached and rejected uploads | 24 hours |

The period starts when a file is attached to the record that owns it. The eight-year figure follows
the usual books-of-account period in India; none of the periods has been confirmed by counsel.

Confirmation, and a per-society shorter period, are tracked in **SOC-58**.

## Consequences

**Pros**
- SOC-52 ships now and unblocks the tickets that need files.
- Callers use `StoredFiles` only, so changing the storage provider or the scanner changes no caller.
- The file lifecycle already has a `SCANNING` state and a repeatable `complete`, so a slower engine
  fits without an API change.

**Cons / costs**
- The local adapter suits one backend node and needs its folder backed up. It is not for
  production with several nodes.
- Until SOC-57, a valid file that carries malware is accepted. Staff who open downloaded files
  carry that risk.
- Until SOC-58, the retention periods are unconfirmed. If counsel shortens one, files already
  attached need a migration to shorten their `delete_after`.
- The signing key becomes a production secret; rotating it invalidates every link already issued
  (at most 15 minutes of links).

## Alternatives considered

- **Build against the S3 API now, with MinIO locally.** Viable, and closer to a likely production
  setup. Not chosen: it adds an SDK and a container before any hosting decision, and may be the
  wrong provider.
- **Run ClamAV from the start.** Real antivirus from day one. Not chosen: a container of about 1 GB
  slows every local run and CI run, and the engine choice also depends on hosting.
- **Keep ticket photos and move documents 90 days.** Less personal data held. Not chosen: complaint
  and move disputes often surface months later; SOC-58 lets a society choose a shorter period.
- **Wait for the answers.** Not chosen: it blocks billing, documents and helpdesk attachments.

## Follow-up tickets

| Ticket | What it settles |
|---|---|
| [SOC-56](../jira/backlog.md) | Cloud object storage adapter |
| [SOC-57](../jira/backlog.md) | Antivirus engine and asynchronous scan |
| [SOC-58](../jira/backlog.md) | Counsel's confirmation of retention periods, per-society shorter retention, holds |
