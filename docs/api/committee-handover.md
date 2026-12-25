# Committee handover API (SOC-164)

When a society's managing committee changes, the outgoing committee generates a handover pack and
transfers committee access to the incoming committee. The pack bundles vendor contracts, bank
signatories, open tickets, payouts still in flight, and pointers to the financial statements.
Payout values are copied into a timestamped snapshot because they are open items. Financial report
pointers are explicitly live links, not snapshots of their figures.

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md), SOC-13); bodies and paths
cannot choose another one, and a record ID from another society returns `404`. Members are
identified by membership ID (the `id` from `GET /api/v1/memberships`). Errors use
`application/problem+json` with codes `SOC-4xx-GOVERNANCE`, `SOC-4xx-TREASURY-RECORD` or, for tickets,
`SOC-4xx-HELPDESK`. Lists take
`page` (from 0) and `size` (1 to 100) and return `{items, page, size, hasMore}`.

Committee roles are `SECRETARY`, `TREASURER` and `COMMITTEE_MEMBER` (SOC-12).

## Flow

1. The secretary records the **sitting committee** once (`POST /api/v1/committee-terms`). Its seats
   must match exactly the committee roles members hold today.
2. After an election, the sitting secretary **starts a handover** with the incoming seats and, for
   each bank account whose mandate changes, the complete new signatory set.
3. Any outgoing committee member **generates the pack**. Each generation is a new immutable version
   with a SHA-256 digest of its stored content (`sha256(content::text)` in PostgreSQL).
4. The outgoing secretary **transfers**, naming the latest pack version they reviewed. In one
   transaction: committee roles are revoked from every member outside the incoming committee and
   granted to the incoming members (each changed member's authorization version increases, so their
   old tokens stop working at once and Firebase claims are re-synced), the planned signatories take
   effect from the transfer date, the outgoing term ends and the incoming term starts, and a
   `COMMITTEE_ACCESS_TRANSFERRED` audit entry is appended (SOC-40). If any step fails, nothing changes.
5. The incoming committee (after refreshing its tokens) **reads and acknowledges** the pack.

## Committee terms

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/committee-terms` | `SECRETARY` | `201`, sitting term `ACTIVE`; `409` if one exists or seats differ from current roles |
| `GET` | `/api/v1/committee-terms` | committee or `AUDITOR` | newest first |
| `GET` | `/api/v1/committee-terms/{id}` | committee or `AUDITOR` | one term |

```json
{ "electedOn": "2025-03-15", "startsOn": "2025-04-01",
  "seats": [ { "membershipId": "uuid", "role": "SECRETARY", "postTitle": "Honorary Secretary" },
             { "membershipId": "uuid", "role": "TREASURER" } ] }
```

A term is `PROPOSED` → `ACTIVE` → `ENDED`, or `PROPOSED` → `WITHDRAWN`. Every committee needs a
secretary, and every member must be an approved resident. A seat may carry a `postTitle` (up to 80
characters, such as Chairman or Joint Secretary, SOC-169). It is what members call the seat; only
the `role` decides access. Handover seats take a `postTitle` the same way.

## Committee roster and leave cover (SOC-169)

| Method | Path | Role | Result |
|---|---|---|---|
| `GET` | `/api/v1/committee` | any resident, committee or `AUDITOR` (not `GUARD`) | the sitting committee's seats and today's cover |
| `POST` | `/api/v1/committee/delegations` | `SECRETARY` of the sitting committee | `201`; needs `Idempotency-Key` |
| `GET` | `/api/v1/committee/delegations` | committee or `AUDITOR` | the sitting committee's cover, newest first, with reasons |
| `GET` | `/api/v1/committee/delegations/{id}` | committee or `AUDITOR` | one cover |
| `POST` | `/api/v1/committee/delegations/{id}/revoke` | `SECRETARY` of that committee | ends it early; again is a no-op |

```json
{ "delegatorMembershipId": "uuid", "delegateMembershipId": "uuid", "role": "TREASURER",
  "startsOn": "2026-12-24", "endsOn": "2026-12-31", "reason": "Treasurer travelling" }
```

Leave cover gives the delegate the delegator's seat role from `startsOn` to `endsOn`, both days
included (Asia/Kolkata dates). The delegator keeps their own seat and access. The delegator must hold
that role in the sitting committee, the delegate must be another approved resident member who is
not an `ACCOUNTANT` (SOC-51: an accountant never also approves or executes money commands), the
period starts today or later and lasts at most 366 days, and a reason is required (`400` otherwise).
Only the sitting committee's Secretary records or revokes cover (`403`), and with no sitting
committee recorded the request is refused (`409`). Each delegation and revocation appends
`COMMITTEE_DELEGATION_GRANTED` or `COMMITTEE_DELEGATION_REVOKED` to the audit chain.

The role is given on the first day, at once for cover that starts today, and taken away after the
last day or on revocation by the daily `governance.committee-delegations` job. Each change gives the
member a new authorization version and syncs their token claims, so tokens from before it stop
working. A role is taken away only if the cover gave it, no other running cover gives it, and the
delegate does not hold that seat. A handover ends the term, and its access transfer resets
committee access, so cover of an ended term is closed without further changes.
If the delegate is no longer an approved resident when the cover starts (suspended after it was
recorded, for example), or has become an `ACCOUNTANT` since, the cover gives nothing that day and is tried again on each run until it is
over; the rest of the society's cover, and expired roles, are still handled in that run.

`GET /api/v1/committee` returns `termId`, `startsOn`, `seats` (`membershipId`, `role`, `postTitle`)
and `coverToday` (`delegatorMembershipId`, `delegateMembershipId`, `role`, `endsOn`), without the
reason. Cover responses carry `status`: `SCHEDULED`, `ACTIVE`, `ENDED` or `REVOKED` as of today.
Names come with SOC-16's member display name.

## Handovers and packs

| Method | Path | Role | Who else | Result |
|---|---|---|---|---|
| `POST` | `/api/v1/committee-handovers` | `SECRETARY` | sitting secretary | `201`, `DRAFT`; one draft per society |
| `GET` | `/api/v1/committee-handovers[/{id}]` | committee or `AUDITOR` | | handover with both terms |
| `POST` | `/api/v1/committee-handovers/{id}/packs` | committee | outgoing seat, `DRAFT` only | `201`, next version |
| `GET` | `/api/v1/committee-handovers/{id}/packs` | resident, committee or `AUDITOR` | see below | `{items, nextCursor: null}`, versions without content |
| `GET` | `/api/v1/committee-handovers/{id}/packs/latest` or `/{version}` | resident, committee or `AUDITOR` | see below | one version with content |
| `POST` | `/api/v1/committee-handovers/{id}/transfer` | any member | outgoing secretary for a `DRAFT`; see below for a retry | `200`, `TRANSFERRED`; retry is a no-op |
| `POST` | `/api/v1/committee-handovers/{id}/cancel` | `SECRETARY` | outgoing secretary, `DRAFT` only | `200`, `CANCELLED` |
| `POST` | `/api/v1/committee-handovers/{id}/acknowledgements` | committee | incoming seat, after transfer | `200`, `ACKNOWLEDGED`; once per member |

Pack readers: the incoming committee once the handover is not cancelled, the outgoing committee while
the handover is `DRAFT` or `CANCELLED`, and auditors always. Access therefore moves with the transfer,
and a cancel ends the incoming committee's access because it withdraws their term.

Transfer is checked by committee seat, not by the caller's current roles. A transfer moves committee
roles, so the departing secretary may hold no roles when the response is lost. A retry of a completed
transfer is accepted from whoever made the transfer and from any outgoing or incoming seat; it returns
the same handover for the same pack version and `409` for another version. Everyone else gets `403`.

Create body:

```json
{ "electedOn": "2026-11-01",
  "incomingSeats": [ { "membershipId": "uuid", "role": "SECRETARY" } ],
  "signatoryPlan": [ { "bankAccountId": "uuid", "signatoryMembershipIds": ["uuid", "uuid"] } ] }
```

Transfer body: `{ "packVersion": 2 }`. It returns `409` if no pack exists or a newer version exists.

Pack content (`schema: societix.committee-handover-pack/v1`):

| Section | Contents |
|---|---|
| `committee` | outgoing and incoming terms with seats and dates |
| `vendorContracts` | every non-terminated contract: vendor, scope, value, dates, renewal, document reference, and the executed and pending payouts under its vendor reference |
| `bankAccounts` | label, bank, IFSC, last four digits, signatories in effect on the generation date, scheduled future changes, and planned signatories |
| `openTickets` | `OPEN` and `IN_PROGRESS` tickets (no descriptions) |
| `openPayouts` | `snapshotAt` plus copied values for payouts requested, approved or submitted but not executed |
| `meetingNotices` | `snapshotAt`, `issuedSince` (the outgoing term's start) and every AGM or EGM notice issued since then: meeting type, title, venue and time, the notice's issue time, notice period and recipient count, delivery totals by outcome, each recipient's proof (membership ID, preferred and first channel, outcome, delivering channel and time, attempt count), and `proofLink` to the live SOC-160 proof with the full attempt history |
| `financialReportLinks` | `kind: live-report-link` plus links to the SOC-105 trial balance, P&L and balance sheet for the outgoing term |
| `summary` | counts and totals |

Each pack is read from one database snapshot taken when generation starts, so every section describes
the same moment. A generation that overlaps another for the same handover returns `409` and stores
nothing; generating again then succeeds.

The pack carries membership IDs only: no names, phone numbers or full account numbers. Notice
recipients are listed by membership ID, and the notice body and agenda stay with the meeting. Delivery
can still progress after generation, so the recipient outcomes are a snapshot and `proofLink` gives the
current proof.

Signatory periods include `effectiveFrom` and exclude `effectiveTo`. APIs resolve current
signatories in UTC today; packs use their generation date. Future changes remain scheduled and do
not alter today's set. Changes append in date order, and transfer returns `409` atomically if a
planned account already has a later scheduled change.
Handover creation and pack generation perform the same check, so they also return `409` naming the
account before persisting an unusable handover or pack. A second different change on an already-used
effective date returns `409`; an identical set on that date remains an idempotent no-op.

## Vendor contracts

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/vendor-contracts` | `TREASURER` or `SECRETARY` | `201` |
| `GET` | `/api/v1/vendor-contracts[/{id}]` | committee or `AUDITOR` | with payout link |
| `POST` | `/api/v1/vendor-contracts/{id}/termination` `{terminatedOn, expectedVersion}` | `TREASURER` or `SECRETARY` | `200`; same date again is a no-op, another date `409` |

```json
{ "vendorId": "6f1c0a52-3d0e-4c3e-9b1e-2f4a7d9c8b11", "scope": "Annual maintenance",
  "contractValueMinor": 1200000, "startsOn": "2025-04-01", "endsOn": "2027-03-31",
  "renewalType": "AUTO_RENEW", "renewalNoticeDays": 30, "documentReference": "contracts/2025/lift-amc.pdf" }
```

`renewalType` is `NONE`, `AUTO_RENEW` or `RENEW_ON_NOTICE`; a renewing contract needs `endsOn` and
`renewalNoticeDays`. `vendorId` is a vendor of the same society from the SOC-112 vendor master
([vendors](vendors.md)); an unknown vendor returns `400` and an inactive one `409`. The contract
finds its payouts through that vendor. Responses carry `vendorId`, plus `vendorReference` (the
vendor's display name) and `vendorName` (its legal name) as recorded when the contract was made.

## Bank accounts and signatories

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/bank-accounts` | `TREASURER` or `SECRETARY` | `201`; label unique per society |
| `GET` | `/api/v1/bank-accounts[/{id}]` | committee or `AUDITOR` | with full signatory history |
| `PUT` | `/api/v1/bank-accounts/{id}/signatories` `{signatoryMembershipIds, effectiveFrom, expectedVersion}` | `TREASURER` or `SECRETARY` | `200`; the same set again is a no-op |

```json
{ "accountLabel": "Maintenance collections", "bankName": "State Bank of India", "ifsc": "SBIN0001234",
  "accountNumberLast4": "4321", "signatoryMembershipIds": ["uuid"], "signatoriesEffectiveFrom": "2025-04-01" }
```

Only the last four digits are accepted or stored. Signatory changes end the leaving rows and add new
ones; they cannot take effect before the latest change, and each appends a
`BANK_SIGNATORIES_CHANGED` audit entry. A change through `PUT .../signatories` takes effect today or
later (UTC); an earlier `effectiveFrom` returns `400`, so a direct change never rewrites who could sign
on a past day. `signatoriesEffectiveFrom` at creation may be in the past, because it records an
account the society already has.

Bank accounts and vendor contracts return a `version` (SOC-50). `PUT .../signatories` and
`POST .../termination` take the `expectedVersion` the caller read: a missing one returns `400`, a
different one `409 SOC-409-STALE-VERSION` and changes nothing. Every signatory change advances the
account's version, including one made by a completed handover, so a list read before the handover
cannot replace the one it set. A retry after a successful change is therefore stale; read the
account again first.

## Tickets

Tickets belong to the helpdesk module (`com.societix.helpdesk`, review item HD-01), not to governance:
complaints are daily resident work. The handover pack reads open tickets through the module's
`open-tickets` named interface, without their descriptions.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/tickets` | `OWNER`, `TENANT`, `GUARD` or committee | `201`, `OPEN` |
| `GET` | `/api/v1/tickets?status=…` | committee or `AUDITOR` | default `OPEN` and `IN_PROGRESS` |
| `GET` | `/api/v1/tickets/mine` | `OWNER`, `TENANT`, `GUARD` or committee | own tickets |
| `GET` | `/api/v1/tickets/{id}` | same, plus `AUDITOR` | reporter, committee or auditor; others `404` |
| `PUT` | `/api/v1/tickets/{id}/assignee` | committee | assignee must hold a committee role |
| `PUT` | `/api/v1/tickets/{id}/status` | committee | `{ "status": "RESOLVED", "note": "…" }` |

Category: `MAINTENANCE`, `SECURITY`, `BILLING`, `AMENITIES`, `GOVERNANCE`, `OTHER`. The list lives in the
application, so adding a category needs no migration (HD-02). Workflow:
`OPEN` → `IN_PROGRESS` / `RESOLVED` / `CLOSED`; `IN_PROGRESS` → `OPEN` / `RESOLVED` / `CLOSED`;
`RESOLVED` → `IN_PROGRESS` / `CLOSED`; `CLOSED` is final. Every change is kept in the ticket history.

## Diagrams

These follow the tables in `V20__create_committee_handover.sql` (review item GOV-09). They replace the
archived governance diagrams for committees and handovers.

```mermaid
classDiagram
    class committee_term {
      +uuid id
      +text status
    }
    class committee_term_seat {
      +uuid term_id
      +uuid membership_id
      +text role
    }
    class committee_handover {
      +uuid id
      +uuid outgoing_term_id
      +uuid incoming_term_id
      +text status
      +int transferred_pack_version
    }
    class committee_handover_pack {
      +uuid handover_id
      +int version
      +text content_sha256
    }
    class committee_handover_acknowledgement {
      +uuid handover_id
      +uuid membership_id
      +int pack_version
    }
    committee_term "1" --> "*" committee_term_seat
    committee_handover "*" --> "1" committee_term : outgoing term
    committee_handover "*" --> "1" committee_term : incoming term
    committee_handover "1" --> "*" committee_handover_pack
    committee_handover_pack "1" --> "*" committee_handover_acknowledgement
```

Every foreign key to `society_membership` includes `tenant_id` (review item PLT-23), so a row can never
point at a member of another society.

Handover states (`committee_handover.status`):

```mermaid
stateDiagram-v2
    [*] --> DRAFT: outgoing secretary starts a handover
    DRAFT --> TRANSFERRED: outgoing secretary transfers
    DRAFT --> CANCELLED: outgoing secretary cancels
    TRANSFERRED --> ACKNOWLEDGED: incoming committee acknowledges
    ACKNOWLEDGED --> [*]
    CANCELLED --> [*]
```

Committee term states (`committee_term.status`):

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: sitting committee recorded once
    [*] --> PROPOSED: incoming committee named in a handover
    PROPOSED --> ACTIVE: handover transferred
    PROPOSED --> WITHDRAWN: handover cancelled
    ACTIVE --> ENDED: handover transferred to the next term
    ENDED --> [*]
    WITHDRAWN --> [*]
```
