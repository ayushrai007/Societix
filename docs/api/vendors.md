# Vendor master API

SOC-112 gives each society one vendor master (DNC-14). Payouts name a vendor from it by `vendorId`,
and a vendor's bank account changes only through maker-checker bank revisions. Changing a vendor's
bank account is the classic payment-fraud route, so a new account needs a second person's approval,
and payouts approved against the old account must be approved again.

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md), SOC-13). A vendor or bank
revision of another society returns `404`, as for one that does not exist. Errors use
`application/problem+json`.

| Method | Path | Role | Result |
|---|---|---|---|
| `GET` | `/api/v1/vendors?status=&page=0&size=50` | `TREASURER`, `COMMITTEE_MEMBER`, `SECRETARY` or `ACCOUNTANT` | `200`, `{items, page, size, totalElements}`; `size` at most 100; ordered by display name |
| `GET` | `/api/v1/vendors/{id}` | same | `200` |
| `POST` | `/api/v1/vendors` | `TREASURER` or `ACCOUNTANT` | `201` with `Location`; needs `Idempotency-Key` |
| `PATCH` | `/api/v1/vendors/{id}` | `TREASURER` or `ACCOUNTANT` | `200`; needs `expectedVersion` |
| `POST` | `/api/v1/vendors/{id}/deactivate` | `TREASURER` | `200`; needs `expectedVersion` |
| `GET` | `/api/v1/vendors/{id}/bank-revisions` | `TREASURER`, `COMMITTEE_MEMBER`, `SECRETARY` or `ACCOUNTANT` | `200`, `{items}`, newest first, at most 100 |
| `GET` | `/api/v1/vendors/{id}/bank-revisions/{revisionId}` | same | `200`, one revision (the proposal's `Location`); `404` for another vendor's |
| `POST` | `/api/v1/vendors/{id}/bank-revisions` | `TREASURER` or `ACCOUNTANT` | `201`, status `PROPOSED`; needs `Idempotency-Key` |
| `POST` | `/api/v1/vendors/{id}/bank-revisions/{revisionId}/approve` with `If-Match: "<version>"` | `COMMITTEE_MEMBER`, not the proposer | `200`, status `APPROVED` |

## Vendors

Request body for `POST /api/v1/vendors`:

```json
{
  "legalName": "Sparkle Housekeeping LLP",
  "displayName": "Sparkle",
  "gstin": "27ABCDE1234F1Z5",
  "pan": "ABCDE1234F",
  "tdsSectionDefault": "194C",
  "msmeUdyam": "UDYAM-MH-01-0000001",
  "category": "HOUSEKEEPING",
  "payableAccountId": 42
}
```

- `legalName` and `category` are required. `displayName` defaults to `legalName`.
- `gstin`, `pan`, `tdsSectionDefault` and `msmeUdyam` are optional and checked against their
  formats. Letters are upper-cased. Two vendors of one society cannot share a GSTIN (`409
  SOC-409-CONFLICT`).
- `category` is a code in capital letters and underscores, such as `HOUSEKEEPING` or `LIFT_AMC`.
- `payableAccountId`, when given, must be an active `LIABILITY` account of the society's ledger.
- The `pan` field is stored only as AES-GCM ciphertext (`SOCIETIX_VENDOR_ENCRYPTION_KEY`, falling
  back to the phone key). It is never returned; responses carry `panOnFile`.
- A GSTIN contains the holder's PAN (characters 3 to 12). A GSTIN is a public identifier: it is
  printed on every tax invoice and anyone can look it up on the GST portal. So `gstin` is stored and
  returned in full, and for a vendor with a GSTIN its PAN is visible through it. Only a PAN given
  without a GSTIN stays confidential.
- Replaying the same `Idempotency-Key` with the same body returns the original `201` response with
  `Idempotent-Replayed: true` (SOC-50); the same key with another body or caller returns
  `409 SOC-409-IDEMPOTENCY-CONFLICT`. Proposing a bank account works the same way.

`PATCH` takes `expectedVersion` and any of the fields above. A field that is absent or `null` keeps
its value, so a field cannot be cleared yet. A version that is not the current one returns
`409 SOC-409-STALE-VERSION` and changes nothing. Each change adds 1 to `version`.

`deactivate` takes `{"expectedVersion": n}` and sets `status` to `INACTIVE`. New payouts to an
inactive vendor return `409`; payouts already requested are not changed. Deactivating an inactive
vendor returns it unchanged, whatever version is sent.

Response body:

```json
{
  "id": "uuid",
  "legalName": "Sparkle Housekeeping LLP",
  "displayName": "Sparkle",
  "gstin": "27ABCDE1234F1Z5",
  "panOnFile": true,
  "tdsSectionDefault": "194C",
  "msmeUdyam": "UDYAM-MH-01-0000001",
  "category": "HOUSEKEEPING",
  "status": "ACTIVE | INACTIVE",
  "payableAccountId": 42,
  "version": 0,
  "createdAt": "instant",
  "updatedAt": "instant"
}
```

V23 created one vendor (category `UNCATEGORISED`) for each distinct free-text payout reference that
existed before it, and linked those payouts to it.

## Bank revisions

Request body for `POST /api/v1/vendors/{id}/bank-revisions`:

```json
{
  "accountNumber": "50100123456789",
  "ifsc": "HDFC0001234",
  "beneficiaryName": "Sparkle Housekeeping LLP"
}
```

The account number (9 to 18 digits) is stored only as ciphertext; responses show `accountLast4`.
Proposed bank details cannot be edited. To change them, propose a new revision.

`approve` takes the revision's `version` in `If-Match` (SOC-50; an older one returns
`409 SOC-409-STALE-VERSION`) and needs a committee member who did not propose the revision (`409 SOC-409-MAKER-CHECKER`
otherwise). On approval:

1. The vendor's previous current account stops being current (`validTo` is set).
2. The new revision becomes current (`validFrom` is the approval time, `validTo` is `null`).
3. Every `APPROVED` payout of the vendor goes back to `REQUESTED` and must be approved again against
   the new account. The response lists them in `reapprovalRequiredPayoutIds`. Payouts already
   `SUBMITTED` to the payment aggregator are not changed.

Bank-account approval and payout approval or submission take the vendor's lock first and then the
payout's, so they never interleave: a payout approval that starts during a bank-account change waits
for it and then approves against the new account.

Approving again as the same approver returns the revision with an empty list. Approval by another
user of an already approved revision returns `409 SOC-409-INVALID-TRANSITION-VENDOR`. So does
approving a proposal that was made before the vendor's current account was approved, so an old
proposal cannot silently replace a newer account; propose it again instead.

Response body of `approve`:

```json
{
  "revision": {
    "id": "uuid",
    "vendorId": "uuid",
    "accountLast4": "6789",
    "ifsc": "HDFC0001234",
    "beneficiaryName": "Sparkle Housekeeping LLP",
    "status": "PROPOSED | APPROVED",
    "current": true,
    "proposedBy": "uuid",
    "proposedAt": "instant",
    "approvedBy": "uuid or null",
    "approvedAt": "instant or null",
    "validFrom": "instant or null",
    "validTo": "instant or null",
    "version": 0
  },
  "reapprovalRequiredPayoutIds": ["uuid"]
}
```

The proposal and list endpoints return the `revision` object alone.

## Database guards

- `vendor` and `vendor_bank_revision` have forced row-level security on `app.tenant_id`, and their
  foreign keys include `tenant_id`.
- `vendor_bank_revision` refuses `approved_by = proposed_by`, allows one current approved revision
  per vendor, and a trigger keeps proposed details immutable. The runtime role can update only the
  approval columns.
- `vendor_payout.vendor_bank_revision_id` must belong to the payout's vendor. A trigger lets a payout
  be approved only against the vendor's current account, and submitted only while that is still
  the current account.
- Proposals, approvals and payout approval revocations are written to the audit chain
  ([audit log](audit-log.md)).

## Rolling deploys

V23 makes `vendor_id` required on payouts and contracts. An instance still running the pre-V23 app,
during a rolling deploy or after an app-only rollback, inserts both without it. A `BEFORE INSERT`
trigger links such a row only through `vendor_legacy_reference`, the map of references the back-fill
saw. Any other reference gets a new `UNCATEGORISED` vendor with no bank account
(`VendorRolloutCompatibilityIT`). The current app always sends `vendor_id`, so the trigger does
nothing for it. A later migration drops it once no pre-V23 instance can run.

Payout approval and submission run only on upgraded instances. The upgraded app marks those two
statements, and V23's transition trigger refuses them without the mark, so a pre-V23 instance cannot
approve or submit a payout. A payout approved before V23 has no snapshot and cannot be submitted;
approving the vendor's first bank account revokes it for a new approval. See
[SOC-112](../tasks/SOC-112.md#rollout-and-rollback).

## Contract renewal reminders

`vendor_contract.renewal_reminder_on` is `ends_on` less `renewal_notice_days` (a stored generated
column; none without both), and contract responses return it as `renewalReminderOn`. The daily
due-work job `treasury.contract-renewal-reminders` claims each active contract's reminder once in
`vendor_contract_renewal_reminder` (one row per contract and reminder date) when the date has come in
the society's own time zone (SOC-23's `BusinessCalendar.dateOf` for the run's instant) and
the contract has not ended, and writes `treasury.contract.renewal-due` in the same transaction. A
repeated, concurrent or late run announces nothing twice. The claim table, written in the same
transaction as the event, is the record, so the job needs no `job_run` claim of its own.

## Not built yet

- Vendor contracts keep a free-text `document_reference` until SOC-52 adds stored files.
- `treasury.contract.renewal-due` waits for the notification consumer; nobody is told yet.
- A proposal cannot be withdrawn or rejected; an unapproved proposal simply stays `PROPOSED`.
- No `treasury.vendor.*` events are written; the audit chain records bank changes.
