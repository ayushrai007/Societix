# Access log

The audit log (SOC-40) records changes. The access log (SOC-144) records reads of personal or bulk
data: who read what, why, and under which request. It is a separate, append-only table, sealed day
by day into the audit chain.

## What is recorded

Each row has a kind, the acting identity and their approved membership in the society, what was
read (`subjectType` and `subjectId`, or neither), a purpose of 1 to 200 characters, the request's
trace ID (the `X-Trace-Id` response header, so the row can be matched with the logs) and the time.

| Kind | Written by |
|---|---|
| `PHONE_REVEAL` | `POST /api/v1/memberships/{id}/phone-reveal` (SOC-142, subject `society_membership`) and `POST /api/v1/workers/{id}/phone-reveal` (SOC-125, subject `worker`) |
| `EXPORT` | an export of member or financial data (planned with the file service, SOC-52) |
| `DOWNLOAD` | issuance of a [private file grant](files.md) or retrieval of `GET /api/v1/audit-log/checkpoint` |
| `COPILOT_QUERY` | `POST /api/v1/copilot/answers` (SOC-181): one row per question, subject `copilot_answer` and the answer's `id`, purpose `Copilot answer`; the question is never stored. A row that cannot be written within the answer deadline fails the question with `503` before anything is read |
| `COPILOT_QUERY` | a [conversation](copilot-conversations.md) turn (SOC-181 part 3): one row per turn, subject `copilot_message` and the turn's `id`, purpose `Copilot answer`, however many times the turn is tried (see below) |
| `DIRECTORY_SEARCH` | `GET /api/v1/directory` (SOC-142) |
| `RETAINED_IMPORT_READ` | a read of original import data kept for reconciliation (SOC-200) |

Code records an access with `AccessLog.record(...)` in the same transaction as the read, so a read
whose row cannot be written fails. `UPDATE`, `DELETE` and `TRUNCATE` are rejected for every role,
the table owner included, and the runtime role may insert only its own columns (not the ID or time).

**One row per conversation turn.** A turn is answered by a background worker that commits the row before
it reads anything. If that worker fails or restarts, or loses its claim to another worker, the turn is
tried again. The unique index `access_log_one_row_per_copilot_turn` (V71), on the society and the
subject of `COPILOT_QUERY` rows with subject `copilot_message`, allows one row for it, and
`AccessLog.recordCopilotTurn(...)` inserts with `ON CONFLICT DO NOTHING`. So the row of the first try
that committed stays as it was, with that try's time and trace ID, and belongs to that day's checkpoint
even if a later try runs on another day. Two workers writing it at once wait for each other: if the
first rolls back, the second's row is kept. An insert that adds nothing may leave a gap in the IDs,
as a rolled-back one does; the digest covers the rows, not the gaps. No other kind of access is limited.

## Read the log

`GET /api/v1/access-log?limit=50&cursor=<opaque>` returns the request society's rows, oldest first,
as `{items, nextCursor}`. Only `AUDITOR` may call it; any other role gets `403`.

```json
{
  "items": [
    {
      "id": 41,
      "kind": "PHONE_REVEAL",
      "actorIdentityId": "uuid",
      "actorMembershipId": "uuid",
      "subjectType": "society_membership",
      "subjectId": "uuid",
      "purpose": "Delivery at the gate",
      "traceId": "32 hex characters",
      "recordedAt": "2026-12-20T09:15:00.123456Z"
    }
  ],
  "nextCursor": null
}
```

## Daily checkpoint

The daily job (`platform.access-log-checkpoint`, run by the platform scheduler) seals each finished
day, in the jobs time zone (`societix.jobs.zone`), once it ended at least 10 minutes ago:

1. `access_log_day_digest(tenant, from, to)` hashes the day's rows in ID order with SHA-256. Each row
   becomes `id|kind|actor identity|actor membership|subject type|subject id|hex(purpose)|trace id|
   microseconds since 1970`, one per line.
2. The digest, row count and last row ID are stored in `access_log_checkpoint`, also append-only.
3. An `ACCESS_LOG_CHECKPOINT` entry goes into the audit chain with the digest's first 16 bytes as its
   operation ID, so the chain's own verification covers it.

Writes and sealing share one lock per society: each write takes it in shared mode before inserting
and the job takes it exclusively. So the job waits for every write already under way, however long
its transaction stays open, and a write that starts afterwards is stamped after the sealed day. A
committed row is never left out of its day's checkpoint.

To check a day, recompute `access_log_day_digest` for it and compare with the stored digest, then
check that the audit entry's operation ID matches. A day with no rows has no checkpoint.
