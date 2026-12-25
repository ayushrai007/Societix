# SOC-16 — Member display name and optional email

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V26.

## What was built

- **V26** adds `society_membership.display_name` (1 to 120 characters, NOT NULL), `email_cipher`,
  and `name_verified_at` with `name_verified_by_firebase_uid` (both set or both null). Existing rows
  are backfilled with `Name not given` before the column becomes NOT NULL. The backfill runs as the
  table owner with forced RLS lifted for the migration's transaction only, so it works under a
  non-superuser, non-`BYPASSRLS` deployer (`MemberNameMigrationIT`). The column also defaults to `Name not given`, so an instance
  that predates V26 (during a rolling deploy or after an app-only rollback) can still insert a membership.
- **Request:** `POST /api/v1/onboarding/membership-requests` requires `displayName` and accepts an
  optional `email`. The name is trimmed. The email is encrypted with `PhoneNumberProtector`'s key
  under its own associated-data label (`encryptEmail`, `decryptEmail`), so a phone cipher and an
  email cipher can never be swapped. It is not logged and not returned.
- **Responses:** pending requests carry `displayName` and `unitLabel`; the managed member list
  carries `displayName`, `nameVerified` and the `unitLabel` of the member's current occupancy.
- **Verification:** approving a request records the Secretary as having verified the name, unless
  the name is the pre-SOC-16 placeholder.

## Acceptance criteria

| Criterion | Test |
|---|---|
| A membership request must carry a display name of at most 120 characters | `MembershipServiceIT.aMembershipRequestMustCarryADisplayNameOfAtMost120Characters` (missing, blank and 121 characters give `400`; 120 is accepted) |
| Pending and managed membership responses include the display name and unit label | `pendingAndManagedMembersShowTheirNameAndUnitLabel` |
| Email is optional, stored encrypted and never logged | `theEmailIsStoredEncryptedAndTheNameIsRequiredByTheDatabase` (no plaintext in the column, decrypts back, cannot be read as a phone cipher, null when not given). No code path logs it. |
| Existing rows are backfilled and the column is NOT NULL after the migration | `MemberNameMigrationIT` (existing rows get the placeholder under a non-superuser deployer; NOT NULL; forced RLS restored); the service test also checks `is_nullable = NO` |

## Notes for other PRs

- Every test that inserts `society_membership` directly now supplies `display_name`. Open PRs whose
  tests insert memberships (for example #32, #38, #39, #43, #44) need the same one-word change after
  this merges.
- Not built: changing a name later, and a self-service view of one's own email. Neither is in the
  acceptance criteria.
