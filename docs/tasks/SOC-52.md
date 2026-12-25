# SOC-52 — Private file and attachment service

Merge state: **Open**, not merged. API: [private files](../api/files.md).

## What was built

- `stored_file` (V37) with forced tenant RLS. It holds metadata only; bytes live in object storage
  under a random `object_key`. No file name is stored.
- `POST /api/v1/uploads`, `GET /api/v1/uploads/{fileId}` and
  `POST /api/v1/uploads/{fileId}/complete` in `platform.files.internal.UploadController`.
- `StoredFiles` (`platform.files`, named interface `files`): `attach` binds an uploaded file to the
  record that owns it, and `grant` issues a five-minute download link for that record.
- `ObjectStorage` with one adapter, `LocalDiskObjectStorage`, and its signed transfer endpoint
  `/files/local/{key}`.
- `FileScanner` with one implementation, `ContentTypeScanner`, which checks that the bytes are the
  declared, allow-listed type.
- `FileRetentionJob` (`platform.file-retention`), run by the daily scheduler.

## Decisions (2026-12-23)

Recorded in [ADR-0010](../adr/0010-private-file-storage-scan-and-retention.md).

| Open question in the ticket | Decision |
|---|---|
| Storage provider | A vendor-neutral interface with a local-disk adapter. A cloud adapter follows the hosting decision (SOC-56) |
| Malware scanner | A scanner interface whose first implementation checks the real content type. No antivirus engine yet (SOC-57) |
| Retention periods | Report exports 7 days; ticket photos and move documents 1 year; bills, receipt proofs and contracts 8 years; society documents until removed. Unowned files 24 hours. Counsel has not confirmed these (SOC-58) |

## Acceptance criteria

| Criterion | Test |
|---|---|
| `POST /uploads` returns a signed upload URL and fileId; `complete` moves it to SCANNING then AVAILABLE or REJECTED | `StoredFileIT.anUploadStartsPendingIsScannedAndBecomesAvailable`, `contentThatIsNotTheDeclaredTypeIsRejectedAndItsBytesRemoved`, `ContentTypeScannerTest` |
| Files are downloadable only through their owning resource after an authorization check, as a grant that expires in 5 minutes | `StoredFileIT.aFileIsDownloadedOnlyThroughItsOwnerAsAFiveMinuteGrant`, `LocalObjectStorageTest.anExpiredDownloadLinkIsRefused` |
| Object keys are opaque ids, never file names; content types are allow-listed | `StoredFileIT.anUploadStartsPendingIsScannedAndBecomesAvailable`, `uploadsOutsideThePurposeRulesAreRefusedBeforeALinkIsIssued`, `LocalObjectStorageTest.objectsAreStoredUnderTheirOpaqueKeyInsideTheRoot` |
| A retention job deletes expired files and writes an audit entry | `StoredFileIT.theRetentionJobDeletesExpiredFilesOnceAndAuditsEachDeletion`, `aPersistentStorageFailureDoesNotStarveOtherFilesAndIsRetriedNextRun` |
| Staff uploads are purpose-scoped and rejected upload links stay closed | `StoredFileIT.staffMayOnlyUploadForTheirAssignedPurpose`, `rejectionClosesEverySignedPutForTheObjectEvenAfterItsBytesAreRemoved` |
| Cross-tenant access is denied in an integration test | `StoredFileIT.anotherSocietyAndAnotherMemberCannotReachAFile`, `FlywayMigrationTest.storedFileMigrationForcesTenantIsolationAndKeepsRowsUndeletable` |
| Each file has a purpose, starts PENDING_UPLOAD, carries a retention class and delete_after, and an upload over the purpose's size limit is refused | `StoredFileIT.anUploadStartsPendingIsScannedAndBecomesAvailable`, `uploadsOutsideThePurposeRulesAreRefusedBeforeALinkIsIssued`, `attachingStartsRetentionAndAFileKeepsItsFirstOwner`, `LocalObjectStorageTest.everyPurposeHasALimitARetentionClassAndOnlyAllowListedTypes` |
| Idempotency (mandatory) | `StoredFileIT.repeatingACreateOrACompleteCausesNoSecondEffect` |

## Known limits

- The owning endpoint checks permission to read the record before calling `grant`. This method
  checks the requester's approved membership and file ownership, then records grant issuance.
- Retention uses elapsed time. Each due file is retried independently on the daily schedule.
- **No antivirus engine.** See "What the scan is" in the API page.
- **The local adapter suits one node.** Several backend nodes need shared storage or a cloud adapter.
- **A scan is synchronous** inside `complete`. A slow engine later needs the scan moved to a job; the
  `SCANNING` state and a repeatable `complete` already allow that.
- **No upload quota.** A member can start any number of uploads within the size limits; unowned
  files are removed after 24 hours. A per-member or per-society quota is not built.
- **V37 follows V36 (#65)** in the [reserved migration order](../database-migrations.md#order-of-the-reserved-versions).
