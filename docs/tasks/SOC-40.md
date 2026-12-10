# SOC-40 — Audit log

V15 starts an independent SHA-256 chain for each society. A committed ledger posting or
vendor payout transition appends a row in the same transaction. Coverage starts when V15 is
applied. Audit rows contain an action code, opaque operation ID, timestamp and chain metadata.

Voting and scheduled visitor deletion are separate tasks. When those workflows land, they can
insert `VOTE_RECORDED` or `DATA_DELETED` into `audit_log (tenant_id, action, operation_id)`
in the same transaction as the operation. Supply a fresh opaque ID that cannot identify the
voter, ballot choice or deleted person. The same action and operation ID cannot appear twice.

Auditors can use these endpoints with a society-scoped Firebase token:

- `GET /api/v1/audit-log?after=0` serves up to 100 entries in ascending order. Pass the last
  returned position as `after` to continue.
- `GET /api/v1/audit-log/verification` returns the validity, first invalid position (if any),
  entry count and current head hash. An empty chain has a null head hash.

Verification detects broken links, missing positions within the chain and changed contents.
To detect removal of the last entries or a chain rewritten by a privileged database operator,
keep a trusted record of a previous position and hash outside the database.

Run `cd backend && ./mvnw -Dit.test=AuditLogIT verify` with Java 25 and Docker.
