# SOC-50 — Align the code with the API conventions

Merge state: **Open**, not merged. Stacked on PR #48 (SOC-112), because it changes the same payout
and vendor code; it merges after #48.

## What was built

- **Lists.** `GET /api/v1/audit-log`, `GET /api/v1/memberships`,
  `GET /api/v1/membership-requests/pending` and
  `GET /api/v1/societies/{id}/first-secretary-candidates` return `{items, nextCursor}` with
  `?limit=&cursor=` (keyset paging; `platform.paging`). The audit log no longer takes `after`.
- **Errors.** `platform.error.ProblemCode` is the one catalogue. Every problem body has `traceId`,
  which `TraceIdFilter` sets first (from a valid `traceparent`, else new), puts in the logs and
  returns as `X-Trace-Id`. Unhandled exceptions are `500 SOC-500-INTERNAL` with no detail leaked.
  Unparsable bodies, wrong types, missing headers, wrong methods and unknown paths have catalogue
  codes. Payout codes moved to the shared slugs (table in [conventions](../api/conventions.md)).
- **Idempotency.** `platform.idempotency.IdempotentCommands` stores the first successful response
  in `idempotency_record` (V24) in the same transaction. A replay returns the original status and
  body with `Idempotent-Replayed: true`. Used by `POST /api/v1/payouts`, payout approve and execute,
  `POST /api/v1/vendors` and bank-revision proposals.
- **Unknown fields.** Rejected with `400 SOC-400-VALIDATION` naming the field.
- **Versions.** V24 adds `version` with a raising trigger to `vendor_payout`,
  `vendor_bank_revision` and `society_unit`. Every state-changing command takes `expectedVersion`
  (body) or `If-Match` (no body); memberships use `authorization_version`. A stale version is
  `409 SOC-409-STALE-VERSION`. A membership of another society is now `404` instead of `409`.

## Acceptance criteria

| Criterion | Test |
|---|---|
| Audit log and membership lists return `{items, nextCursor}`, never a bare array | `ApiConventionsIT.membershipAndAuditListsArePagedWithACursor`; `AuditLogIT` |
| Problem responses carry `SOC-<status>-<SLUG>` codes from one catalogue and a `traceId` | `ApiConventionsIT.problemResponsesCarryACatalogueCodeAndTheTraceId`; `GlobalExceptionHandlerTest` |
| A replayed create returns the original status and body | `ApiConventionsIT.aReplayedCommandReturnsTheOriginalStatusAndBody` |
| Unknown JSON fields are rejected, covered by a contract test | `ApiConventionsIT.unknownJsonFieldsAreRejected` |
| Every state-changing command takes `expectedVersion` and returns `409` on a stale version | `ApiConventionsIT.staleVersionsAreRejected`; `VendorIT`, `PayoutIT`, `UnitAdministrationIT` and `MembershipServiceIT` send versions |

## Decisions

- Commands without a body take `If-Match` instead of a body, so no empty bodies are invented.
- Membership commands use `authorizationVersion`, because it already rises on every change the
  commands make; a separate column would also rise when claims sync completes and make clients
  retry for nothing.
- Not versioned: creates, `PUT /api/v1/me/contact-phone` (copied from the caller's own verified
  token) and audit verification (changes nothing).
- Stored responses have no retention period yet.

## Not done

- A `202` status link for payout execute needs the payout `GET` from SOC-111.
- Other creates (society, membership request) take no `Idempotency-Key` yet; they are unique by
  nature.
- The open PRs (#32, #38, #39, #43, #44) still use their own codes and list shapes and take no
  versions. Each should align before it merges; their migrations renumber above V24 if this merges
  first.
- `GET /api/v1/gate/sync` still returns a bare array. Gate tablets store the last operation's
  `cursor` and pass it back as `after`, so wrapping the feed in `{items, nextCursor}` ships with a
  gate app release that reads both shapes. It is the one exception that
  `ApiConventionsIT.noGetRouteReturnsABareArray` allows.
