# SOC-40 — Audit log

V15 starts an independent SHA-256 chain for each society. A committed ledger posting or
vendor payout transition appends a row in the same transaction. Coverage starts when V15 is
applied. Audit rows contain an action code, opaque operation ID, timestamp and chain metadata.

## Module contract

Other modules can depend on `platform :: audit` and call
`AuditLog.append(tenantId, action, operationId)` from their existing tenant transaction.
The business change and audit entry commit or roll back together. Retrying with the same
society, action and operation ID produces a single entry. Use a stable opaque operation ID.

Voting and scheduled visitor deletion are separate tasks. A future caller can use
`VOTE_RECORDED` or `DATA_DELETED`. The chain authenticates metadata. Voting and resolutions
need a privacy-safe commitment before relying on it as evidence for their contents.
Keep voter identities, choices, tokens and deleted personal data out of the audit log.

## Auditor API

These endpoints require the auditor role and a society-scoped Firebase token.

- `GET /api/v1/audit-log?after=0` returns up to 100 entries. Pass the last returned position as
  `after` to continue.
- `GET /api/v1/audit-log/checkpoint` downloads a JSON checkpoint with the society ID, position and
  hash. An empty chain returns HTTP 204. Export during a trusted session and save the file in a
  separate, access-controlled location outside the application database.
- `POST /api/v1/audit-log/verification` accepts that previously saved JSON as its request body.
  The result reports whether the checkpoint matches, the first invalid position if found, the
  entry count and the current head hash. Verification fails if the checkpoint is missing from the
  chain or its hash changed. A checkpoint for another society is rejected.

Use your latest trusted checkpoint. A checkpoint protects the chain through its saved position.
Export new checkpoints as the chain grows to detect deletion of newer entries.

Run `cd backend && ./mvnw -Dtest=ModularityTest -Dit.test=AuditLogIT verify` with Java 25 and Docker.
