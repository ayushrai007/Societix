# Audit log API

SOC-40 keeps a tamper-evident audit log for each society: a SHA-256 hash chain of sensitive
changes such as ledger postings and payout state changes. Each entry holds an action code, an
opaque operation ID, a timestamp and the chain hashes. It holds no personal data. The design and
the independent verification method are in [SOC-40](../tasks/SOC-40.md).

## Access

- Every endpoint requires a verified Firebase ID token and the `AUDITOR` role. Any other role
  gets `403`.
- The society is the request's verified society ([request society context](request-tenancy.md)).
  No endpoint takes a society ID as a scope.
- Errors use `application/problem+json`.

| Method | Path | Result |
|---|---|---|
| `GET` | `/api/v1/audit-log?limit=50&cursor=<opaque>&resourceType&resourceId&actorMembershipId&from&to` | `200`, `{items, nextCursor}` in chain order |
| `GET` | `/api/v1/audit-log/checkpoint` | `200` checkpoint file, or `204` for an empty chain |
| `POST` | `/api/v1/audit-log/verification` | `200` verification result |

## Read entries

`GET /api/v1/audit-log?limit=50`

The response is a page of entries in chain order ([API conventions](conventions.md) section 4).
`limit` defaults to 50 and is at most 100. To read the next page, pass `nextCursor` as `cursor`. A
`nextCursor` of `null` means there are no more entries.

```json
{
  "items": [
  {
    "position": 1,
    "action": "PAYOUT_REQUESTED",
    "operationId": "uuid",
    "recordedAt": "2026-11-23T04:30:00.123456Z",
    "previousHash": "64 hex characters",
    "entryHash": "64 hex characters",
    "resourceType": "vendor_payout",
    "resourceId": "uuid",
    "actorMembershipId": "uuid or null"
  }
  ],
  "nextCursor": "opaque or null"
}
```

Action codes are `LEDGER_POSTED`, `PAYOUT_REQUESTED`, `PAYOUT_APPROVED`, `PAYOUT_SUBMITTED`,
`PAYOUT_EXECUTED`, and (SOC-112) `PAYOUT_APPROVAL_REVOKED`, `VENDOR_BANK_REVISION_PROPOSED` and
`VENDOR_BANK_REVISION_APPROVED`, (SOC-111) `PAYOUT_REJECTED`, `PAYOUT_CANCELLED`, `PAYOUT_FAILED`
and `PAYOUT_RETURNED`, (SOC-169) `COMMITTEE_DELEGATION_GRANTED` and
`COMMITTEE_DELEGATION_REVOKED`, whose operation ID is the leave cover's ID, and (SOC-144)
`ACCESS_LOG_CHECKPOINT`, which seals a day of the [access log](access-log.md).
Committee changes use `COMMITTEE_ACCESS_TRANSFERRED` and `BANK_SIGNATORIES_CHANGED`.
`SOCIETY_SETTING_CHANGED` records each [society setting revision](society-settings.md).
E-voting (SOC-162, [e-voting](e-voting.md)) uses `RESOLUTION_OPENED` (the resolution's ID),
`VOTE_RECORDED` (the participation's ID: who voted, never what), `VOTE_REJECTED` (the refused cast's
ID) and `RESOLUTION_TALLIED`, whose operation ID is the first 16 bytes of the tally digest, so the chain
pins the tally and the Merkle root of its ballots. A capex resolution (SOC-163) also writes
`RESOLUTION_SPENDING_FROZEN`, whose operation ID is the first 16 bytes of the digest of its fund lines
and their opening balances, so the chain pins the balances the vote opened on. All five name the
resolution as `governance_resolution`. `DATA_DELETED` is reserved for a later caller.

The operation ID is the payout or bank revision ID. A payout can be approved again after a bank
account change revoked its approval; that revocation and the new approval use an operation ID
derived from the payout ID and the bank revision involved, because the chain keeps one entry per
action and operation ID.

A `limit` outside 1 to 100, or a cursor that the server did not issue, returns `400 SOC-400-VALIDATION`.

## Filter entries (SOC-42)

An auditor can ask who changed one record. Every filter is optional, they combine with AND, and
paging and the page limit work as above. Filters only narrow the request society's chain; no
filter can reach another society.

| Parameter | Matches |
|---|---|
| `resourceType` | the kind of record: `vendor_payout`, `vendor_bank_revision` or `ledger_transaction` today. Lower-case letters, digits and underscores; anything else is `400`. |
| `resourceId` | the record's ID. For a payout, every entry about it, including a revoked and a repeated approval, whose operation IDs are derived. |
| `actorMembershipId` | the membership that acted |
| `from` | entries recorded at or after this instant (ISO 8601, for example `2026-12-20T04:30:00Z`) |
| `to` | entries recorded before this instant; it must be after `from` |

Times are stored to the microsecond. A finer `from` or `to` is rounded up to the next microsecond, so
`from` stays inclusive and `to` exclusive for every entry.

Each filter has its own index: `(tenant_id, resource_type, resource_id, chain_position)`,
`(tenant_id, actor_membership_id, chain_position)` and `(tenant_id, recorded_at, chain_position)`.

**Where the fields come from.** The database triggers that write entries name the record. The actor
is the approved membership of the request's verified identity in that society:
`RequestTenantTransactionListener` sets `app.actor_identity_id` with `app.tenant_id`, and the append
trigger looks the membership up; any value sent in the insert is ignored. Background work, such as an
outbox handler or a scheduled job, has no actor, so `actorMembershipId` is null. Entries written
before V32 name their record (filled in by V32) but have no actor.

**Hash chain.** Entries written from V32 on (`hash_version` 2) also hash `actorMembershipId`,
`resourceId` and `resourceType`, so changing who acted or which record was affected breaks the chain
and verification reports that entry. The version 2 bytes are the version 1 fields, then `0x02`, the
actor and the record ID (each a presence byte and 16 bytes), the record type's length and UTF-8 bytes,
and the action. Entries written before V32 keep `hash_version` 1: their hash covers the action,
operation ID, position and time only, and the record names V32 filled in are search fields.
Verification checks each entry with its own version, and a changed version also breaks the chain.

A bill's history, joining these entries with ledger reversals and notes, comes with SOC-101.

## Download a checkpoint

`GET /api/v1/audit-log/checkpoint`

Returns the head of the chain as a JSON file
(`Content-Disposition: attachment; filename="audit-checkpoint.json"`,
`Cache-Control: no-store`):

```json
{"tenantId": "uuid", "position": 42, "hash": "64 lowercase hex characters"}
```

Each download is recorded in the [access log](access-log.md) as a `DOWNLOAD`. An empty chain
returns `204 No Content`. Export a checkpoint during a trusted session and keep it
outside the application database, so later tampering can be detected.

## Verify the chain

`POST /api/v1/audit-log/verification`

The request body is a previously saved checkpoint. `tenantId` is required, `position` must be
positive, and `hash` must be 64 lowercase hex characters. A body that fails validation returns
`400 SOC-400-VALIDATION`. Unparsable JSON or an invalid UUID currently gets Spring's default `400`
body, because `GlobalExceptionHandler` has no handler for it (SOC-50 target: the same code). A checkpoint for another society returns `403`. The `tenantId` in the
body is compared with the request society; it never chooses the society.

```json
{
  "valid": true,
  "checkpointMatches": true,
  "firstInvalidPosition": null,
  "entryCount": 42,
  "headHash": "64 hex characters"
}
```

`valid` is true only when every entry's hash is correct, there are no gaps, and the hash at the
checkpoint position matches the saved hash. `firstInvalidPosition` is the first broken entry, or
`null`. `headHash` is `null` for an empty chain.

## Known gaps (planned)

- **Filters by business record.** An auditor cannot yet ask for "every entry for this payout" or
  filter by person or date. Planned (SOC-42, FIN-20): queries by business record, actor and date
  range.
- **Reads are not logged.** The chain records changes only. Reveals, exports and downloads are
  planned in a separate access log (SOC-144, PLT-14).
