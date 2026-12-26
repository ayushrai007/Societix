# Restore drill: applying deletion records again

When a former member's data is erased, Societix writes a deletion record (SOC-143). A backup taken
before the erasure still contains the erased data. If the database is ever restored from such a
backup, the erasures made since must be applied again before anyone uses the system.

This page is the procedure. It has been exercised by an automated test
(`PrivacyRequestIT.deletionRecordsAreExportedAndAppliedAgainAfterARestore`), not yet on a real
restored environment.

## What must be in place before any restore

A copy of the deletion records kept **outside the database**, so that a restore cannot lose it.

- Export them with `GET /api/v1/platform/privacy/deletion-records`, as a platform administrator.
  Page with `after` until `nextAfter` is `null`.
- Run the export at least as often as backups are taken, and after any day on which an erasure ran.
- Store the copy where backups of the database are not the only copy. The records hold ids and
  times, no names or phone numbers.

Societix does not yet run this export on a schedule. Until it does, it is an operator task.

## After a restore, before going live

1. Keep the application closed to members: do not route traffic to it.
2. Start the application so the platform endpoints answer.
3. Send every exported record to `POST /api/v1/platform/privacy/deletion-records/replay`, as a
   platform administrator, up to 500 records a call.
4. Add up the answers. `applied` plus `alreadyRecorded` plus `membershipNotFound` must equal the
   number of records sent.
   - `applied`: the erasure was missing and has been done again.
   - `alreadyRecorded`: the restored database already had it.
   - `membershipNotFound`: the backup is older than that membership, so there is nothing to erase.
5. Run the file retention job once, so the erased members' files are deleted again.
6. Only then open the application to members.

Replaying is safe to repeat. If a call fails halfway, send the same records again.

## What the replay does not restore

- **Files in object storage.** A file deleted after the backup stays deleted; the restored database
  may still list it as available until the retention job runs (step 5).
- **Requests.** The privacy request that led to an erasure may be missing from the restored
  database. The deletion record does not need it.
- **Gate data.** Visitor data deleted by the 30-day rule is deleted again by its own job on the
  next run, not by this replay.
