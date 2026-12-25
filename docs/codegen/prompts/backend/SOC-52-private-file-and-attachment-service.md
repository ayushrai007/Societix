# SOC-52 — Private file and attachment service

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-52** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PLT-04). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
There is no file storage, yet bill PDFs, ticket photos, documents and bylaws, receipt proofs, report exports, move documents and original import files (SOC-200, SOC-201) all need it, and PR #39 stores a contract document as free text. Add stored_file metadata (purpose, owner record, declared and sniffed type, sha256, status, retention class), object storage keyed by opaque id, signed upload intents, downloads only through the owning resource as 5-minute grants, an allow-list of content types with a malware scan, and a retention purge recorded in the audit log.

## Preconditions (must already exist)
SOC-13, SOC-23.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Data model and contract (from the comparison review)
Restored from review item PLT-04. Field and state names are the starting design; a change needs a reason in the review register.
- `stored_file(tenant_id, id, purpose ∈ {TICKET_PHOTO, DOCUMENT, CONTRACT, BILL_PDF, RECEIPT_PROOF, REPORT_EXPORT, MOVE_DOCUMENT}, owner_record_type, owner_record_id, declared_type, sniffed_type, size_bytes, sha256, status ∈ {PENDING_UPLOAD, SCANNING, AVAILABLE, REJECTED, DELETED}, retention_class, delete_after, created_by)`. Retained original import source files from `SOC-200` and `SOC-201` use `DOCUMENT` (or an `IMPORT_SOURCE` value if `SOC-200` adds it).
- `POST /api/v1/uploads {purpose, contentType, size}` refuses a size over the per-purpose limit before issuing the upload URL.

## Decided (2026-12-23, [ADR-0010](../../../adr/0010-private-file-storage-scan-and-retention.md))
- Storage provider: a vendor-neutral interface with a local-disk adapter; cloud adapter in SOC-56.
- Malware scanner: a scanner interface whose first implementation checks the real content type; antivirus engine in SOC-57.
- Retention: report exports 7 days; ticket photos and move documents 1 year; bills, receipt proofs and contracts 8 years; society documents until removed; unowned files 24 hours. Counsel's confirmation in SOC-58.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/uploads returns a signed upload URL and fileId; POST /api/v1/uploads/{fileId}/complete moves it to SCANNING then AVAILABLE or REJECTED
- files are downloadable only through their owning resource after an authorization check, as a grant that expires in 5 minutes
- object keys are opaque ids, never file names; content types are allow-listed
- a retention job deletes expired files and writes an audit entry; cross-tenant access is denied in an integration test
- each file has a purpose (TICKET_PHOTO, DOCUMENT, CONTRACT, BILL_PDF, RECEIPT_PROOF, REPORT_EXPORT, MOVE_DOCUMENT), starts PENDING_UPLOAD, carries a retention class and delete_after, and an upload over the purpose's size limit is refused

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read or write society B.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
