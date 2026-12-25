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
| `GET` | `/api/v1/audit-log?limit=50&cursor=<opaque>` | `200`, `{items, nextCursor}` in chain order |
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
    "entryHash": "64 hex characters"
  }
  ],
  "nextCursor": "opaque or null"
}
```

Action codes are `LEDGER_POSTED`, `PAYOUT_REQUESTED`, `PAYOUT_APPROVED`, `PAYOUT_SUBMITTED`,
`PAYOUT_EXECUTED`, and (SOC-112) `PAYOUT_APPROVAL_REVOKED`, `VENDOR_BANK_REVISION_PROPOSED` and
`VENDOR_BANK_REVISION_APPROVED`.
Committee changes use `COMMITTEE_ACCESS_TRANSFERRED` and `BANK_SIGNATORIES_CHANGED`.
`SOCIETY_SETTING_CHANGED` records each [society setting revision](society-settings.md).
`VOTE_RECORDED` and `DATA_DELETED` are reserved for later callers.

The operation ID is the payout or bank revision ID. A payout can be approved again after a bank
account change revoked its approval; that revocation and the new approval use an operation ID
derived from the payout ID and the bank revision involved, because the chain keeps one entry per
action and operation ID.

A `limit` outside 1 to 100, or a cursor that the server did not issue, returns `400 SOC-400-VALIDATION`.

## Download a checkpoint

`GET /api/v1/audit-log/checkpoint`

Returns the head of the chain as a JSON file
(`Content-Disposition: attachment; filename="audit-checkpoint.json"`,
`Cache-Control: no-store`):

```json
{"tenantId": "uuid", "position": 42, "hash": "64 lowercase hex characters"}
```

An empty chain returns `204 No Content`. Export a checkpoint during a trusted session and keep it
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
