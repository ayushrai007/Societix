# NoBrokerHood comparison: required changes register

**What this is:** the list of changes that the December 2026 NoBrokerHood comparison review asks of
Societix. It is grouped by pull request (merged or open) and then by upcoming ticket. For each
change it gives the review item id, what to change, why, the priority and the ticket that will carry
it.
**Who should read it:** anyone picking up a ticket, reviewing an open PR, or planning the backlog.

The review compared Societix with a research study of the NoBrokerHood society-management product.
It produced 120 change items in twelve groups (GATE, RES, FIN, HD, AMN, PRK, VEN, INV, GOV, RPT,
AI, PLT) and 16 deliberate do-not-copy rules (DNC-01..16). Comparator behaviour is described here in
our own words; nothing from its UI text, routes, assets or branding is reproduced.

## How to read this register

- **Item id** (e.g. `GATE-03`) is the review item. The [item index](#item-index) at the end lists
  all 120 with their follow-up ticket.
- **Priority:** `must` means correctness, legal, a blocker for planned tickets, or cheap now and
  costly later. `should` means clear user value or parity. `could` means optional; `could` items get
  no ticket and are **parked**.
- **Ticket:** the backlog task that carries the change. `(new)` marks a task this review added to
  [`docs/jira/backlog.md`](../jira/backlog.md) with Sprint `Backlog` and label `nbh-review`.
  "This PR" means the docs change was made in the PR that added this register.
- **Inferred** marks a claim the review reasoned rather than observed (for example Indian
  co-operative practice); treat it as a hypothesis to confirm, with counsel or a chartered
  accountant where it says so.
- **Migrations:** never edit a merged migration. A change to shipped schema is a new migration in
  its ticket, numbered by the reservation table in
  [`docs/database-migrations.md`](../database-migrations.md) (V17 PR #43, V18 PR #32, V19
  PR #38, V20 PR #39, V21 proposed for SOC-180, V22 PR #44, then V23 or later), and applied in that order. Changes to an open PR's
  unmerged migration stay inside that migration.
- **Open PR branches were not touched.** Each change an open PR needs is written here for its author.
  Only the ticket docs on `master` were edited.

## Re-check against the current code (2026-12-14, updated 2026-12-20)

The review was written against `master` at `7928b59`. Since then only PR #40 (assignees) has merged. Open
PRs were re-read, most recently on 2026-12-20:

| What changed since the review | Effect on items |
|---|---|
| PR [#32](https://github.com/ayushrai007/Societix/pull/32) was rebased onto `master`, renamed its migration to `V18__create_gate_operations.sql`, and now addresses each visit to a `society_unit` with a routing version, fans the approval out to the unit's current occupants (`gate_visit_recipient`) and lets the first decision win. | **GATE-01 adjusted:** the unit addressing, fan-out and first-decision rule are done; states, exit, expiry, entry point, category and the committee list remain. **PLT-22 adjusted:** the V16 clash is gone; only the #38/#39 order remains. |
| PR [#41](https://github.com/ayushrai007/Societix/pull/41) (SOC-31 Twilio delivery, opened after the review) maps a Twilio "read" status callback to `DELIVERED`, as `master` already does for WhatsApp. | **GOV-02 widened** to PR #41 (inferred from its code, not from the review). |
| PR [#40](https://github.com/ayushrai007/Societix/pull/40) merged on 2026-12-15 | SOC-180..183 belong to Aditya. This PR keeps that and now also lists SOC-10 under Aditya in `docs/05-building-it.md`. |
| PRs [#43](https://github.com/ayushrai007/Societix/pull/43) and [#44](https://github.com/ayushrai007/Societix/pull/44) (SOC-100 part 2A and 2B, opened after the review) | They use V17 and V22. The full order is in [`docs/database-migrations.md`](../database-migrations.md#order-of-the-reserved-versions). |
| PRs [#38](https://github.com/ayushrai007/Societix/pull/38), [#39](https://github.com/ayushrai007/Societix/pull/39) | #38 was updated on 2026-12-16 (head `0b6ab94`): it is now up to date with `master`, and its proof report is read from one database snapshot. It still reads the delivery log, so GOV-02 is unchanged. #39 is unchanged and still forks from `15504bc`. |
| Re-read on 2026-12-20: #32 (head `ddd5b62`) added only ADR-0009 and task-doc notes on 2026-12-18; #41 (head `6aebaa3`) changed only its SMS test-sender rule on 2026-12-17 and still maps a Twilio "read" callback to `DELIVERED`; #38, #39, #43 and #44 are unchanged since the last re-read. | No item changes. |
| PR #42 review by the repo owner on 2026-12-20: a check-in can pass the retention window before its first accepted upload, and PR #32's push rejects a blank `visitorName`. | **GATE-10 widened:** an expired check-in still waiting to upload is uploaded without personal fields and kept as non-personal history. Rules in the [M4 gate design](../delivery/tasks/M4-gate-design.md#check-ins-that-expire-before-their-first-upload-gate-10); acceptance criteria in SOC-121 and SOC-141. |

**No item was dropped as already done.** Two were adjusted (GATE-01, PLT-22) and two were widened
(GOV-02, GATE-10), as above. Every master-side claim the review makes about missing endpoints, columns and
handlers was confirmed (for example: no payout GET, no `springdoc`, no `society.timezone`, only two
outbox handlers, `platform.membership.claims.sync` missing from `docs/api/events.md`).

### Decision since the review (2026-12-15)

**FIN-01 Delta 3 is decided: import the full transaction history, and keep all other source data for
later features.** It replaces this register's earlier recommendation to load balances only. The design
is in [`docs/delivery/tasks/SOC-200-history-import.md`](../delivery/tasks/SOC-200-history-import.md).

| Point | Result |
|---|---|
| Separate balance-loading endpoint | Removed from the SOC-100 part 2 plan. The export's starting balances are one balanced journal inside the import. |
| SOC-201 (MyGate) leftovers | **Kept the same way**, except visitor personal data, which DNC-12 limits to 30 days after the visit ended or, when no end is recorded, after arrival. The stored file must have that data removed too. |
| Health or quarantine data in an export | Dropped and counted, never retained (DNC-02). |
| How long retained source data is kept | **Open question.** No number is proposed. |
| SOC-200 estimate | 3 points predates the decision. Re-estimate it before it starts. |

## Changes by pull request

### Open PRs

#### PR [#32](https://github.com/ayushrai007/Societix/pull/32) — gate offline check-in, sync and approval (SOC-120, SOC-121, SOC-122)

| Item | Priority | What to change in the PR | Why | Ticket |
|---|---|---|---|---|
| GATE-01 | must | Add a `gate_visit` with states `INVITED, ARRIVED, AWAITING_HOST, ADMITTED, DENIED, TIMED_OUT, EXPIRED, REVOKED, EXITED`, an exit command and expiry; keep `operation_id` and the HLC as the event identity. Unit addressing and occupant fan-out are already done. | Without an exit nobody knows who is inside, overstay cannot be checked, and the 30-day deletion has no "visit ended" date. | SOC-122 |
| GATE-01 | must | **Route clash:** the PR uses `GET /api/v1/gate/visits` for the resident's pending list. The committee list wants that path with `unitId, state, from, to, cursor`. Move the resident list to `GET /api/v1/me/visits`. | One path, one audience; residents and the committee need different filters and authorization. | SOC-122 |
| GATE-02 | must | Add `category` (GUEST, DELIVERY, CAB, SERVICE_PROVIDER, DAILY_HELP, STAFF, CONTRACTOR, OTHER) and `entry_mode` (PRE_APPROVED_PASS, HOST_APPROVED, STAFF_PASSCODE, GUARD_OVERRIDE, VEHICLE_TAG); `GUARD_OVERRIDE` needs a reason code. Document both in `docs/api/gate.md`. | Residents want deliveries left at the gate and their cook always let in, not a yes/no prompt; reports and retention differ by category. | SOC-122 |
| GATE-03 | must | Add a society `gate_policy` (approval timeout, on-timeout action DENY / ESCALATE_TO_COMMITTEE_ON_DUTY / GUARD_DECIDES_WITH_REASON, delivery default, quiet hours) and a `TIMED_OUT` state; record the final actor. Add a "Gate decisions" section to `docs/api/gate.md`. | An unanswered call is the most common gate case; silence must never become permission, and an auditor must be able to check the rule. | SOC-122 |
| GATE-07 | should | Add `entry_point` and `gate_device.entry_point_id`, plus `guard_shift` with re-authentication at handover. | Two gates deciding offline on one pass is the conflict case the design must reproduce and test. | SOC-120 |
| GATE-10 | must | Add the retention table to `docs/api/gate.md`: delete name, phone, photo, vehicle number and notes (including `gate_operation.visitor_name`) at visit end + 30 days. If no end is recorded within 24 hours of arrival (proposed default), the daily job closes the visit and the clock starts from the arrival time; keep unit, category, entry point, times, decision actor and device event ids. The tablet's SQLite operation log (`gateStore.ts`, which also stores check-ins pulled from other devices) follows the same window even while offline, and a pull never restores a purged name (added 2026-12-17 at the owner's request). | The privacy promise must say exactly what survives, on the server and on the tablet. | SOC-141, SOC-121 |
| GATE-10 | must | Accept a redacted check-in in `POST /api/v1/gate/sync`: with `personalDataExpired: true` and no personal fields it is stored as non-personal history, with no approval request, no notification and no stale-routing rejection; a redacted replay of an operation already accepted with its name is the same operation. V18's check constraint requires `visitor_name` on every `CHECK_IN`, which blocks both this and SOC-141's purge of that column; relax it inside the unmerged V18 (for example, allow a null name once the row records when its personal data expired or was purged). The tablet keeps an expired `WAITING` operation queued without its personal fields instead of deleting it. Proposed rules in [`docs/delivery/tasks/M4-gate-design.md`](../delivery/tasks/M4-gate-design.md#check-ins-that-expire-before-their-first-upload-gate-10) (added 2026-12-20 from the owner's PR #42 review). | An outage can outlast the window while check-ins wait to upload: deleting them loses check-ins, and a blank `visitorName` fails the whole batch today. | SOC-121, SOC-141 |
| GATE-11 | should | Optional in this PR: a unit delivery preference and a parcel handover log. | Parcels are the main reason residents are interrupted (inferred). | SOC-122 / SOC-123 |
| GATE-12 | should | Define the 1.5 s target as p95 scan-to-decision on the local path on a named reference device with N passes cached, and test the five adverse cases (interrupted sync, duplicated device event, shift change, clock skew, host do-not-disturb). | An unmeasurable target cannot pass or fail a pilot. | SOC-122 |
| GATE-14 | must | Put the visit lifecycle diagram, the sync sequence (key binding, cursor paging, accepted/rejected arrays, stale routing version) and a two-gate conflict sequence in `docs/api/gate.md`. Drafts are now in `docs/delivery/tasks/M4-gate-design.md`. | The old diagrams describe local-only decisions that the backlog no longer follows. | SOC-121 / SOC-122 |

Rules for this PR: DNC-06, DNC-08, DNC-12. Migration: all of the above stays in the unmerged V18.

#### PR [#38](https://github.com/ayushrai007/Societix/pull/38) — meeting notices with proof of delivery (SOC-160, V19)

| Item | Priority | What to change in the PR | Why | Ticket |
|---|---|---|---|---|
| GOV-02 | must | Proposed (GOV-02, not decided yet): record `READ` as its own delivery state with `read_at`; state precedence is `READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN`. A `failed` callback after `SENT` or `ACCEPTED` is applied and still starts the channel fallback. It never replaces `DELIVERED` or `READ`. The proof endpoint reports `delivered_at`, `read_at` and channel per recipient. State in `docs/api/meetings.md` that legal proof is delivery to the registered channel, not reading (inferred; confirm with counsel). | `NotificationDeliveryAttemptStore` on `master` (V14, PR #29) stores a read callback as `DELIVERED`, and this PR reads that log. Once read is folded into delivered the evidence can never be split again. | SOC-160 (platform part: SOC-33) |
| GOV-01 | should | Keep the append-only and proof guarantees so `governance_meeting_notice` can later become the `MEETING_NOTICE` kind of a general notice. No change needed now beyond not hard-coding "one notice type". | Two notice models would mean two inboxes. | SOC-166 (new) |
| GOV-09 | should | Move the governance diagrams into `docs/api/meetings.md`, named after the shipped tables. Updated drafts are in `docs/delivery/tasks/M2-governance-design.md`. | Diagrams that disagree with tables mislead new teammates. | SOC-160; SOC-8 |
| PLT-22 | must | Merge #38 before #39, then rebase #39 onto it with one unified `GovernanceExceptionHandler`. #38 is up to date with `master` (2026-12-16). | Both PRs add the same handler class with different content, and both edit the migration table. | — |

#### PR [#39](https://github.com/ayushrai007/Societix/pull/39) — committee handover packs (SOC-164, V20; draft)

| Item | Priority | What to change in the PR (before merge, or in the named follow-up) | Why | Ticket |
|---|---|---|---|---|
| HD-01 | must | Move `ticket`, `ticket_event` and `/api/v1/tickets` into a `helpdesk` module exposing `helpdesk::open-tickets` for the pack (same migration, different package). | Module boundaries are hard to move once other modules depend on them, and complaints are daily resident value, not a governance artefact. | SOC-220 (new) if not done in the PR |
| HD-02 | should | If the tickets stay: composite `(tenant_id, …)` foreign keys, and avoid a CHECK enum for categories. | Tenant-safe keys; adding a category should not need a migration. | SOC-221 (new) |
| VEN-05 | must | Add `vendor_contract.vendor_id` (vendor master), replace free-text `document_reference` with a stored-file id, add `renewal_reminder_on`; link contracts to payouts by `vendor_id` and date range, not string equality. | String matching silently drops payouts whose reference is spelled differently. | SOC-112 (new) if not done in the PR |
| VEN-01 | must | Do not add a second free-text vendor key; take `vendor_id` from the vendor master. | Changing a vendor's bank account is the classic payment-fraud vector; one master with maker-checker closes it. | SOC-112 (new) |
| PLT-04 | must | `document_reference` becomes a file id from the private file service. | Files are the easiest personal-data leak. | SOC-52 (new) |
| PLT-08 | must | Register the 13 new event types (consumer or audit-only) before merge. | Otherwise they retry until parked and bury real failures. | SOC-24 (new) |
| PLT-23 | should | Make every foreign key to `society_membership` tenant-qualified (`(tenant_id, membership_id)`), as V16 does. | RLS stops reads, not a cross-tenant link. | SOC-44 (new) |
| FIN-12 | should | Give `bank_account` a `ledger_account_id`, a purpose (OPERATING, SINKING_FUND, REPAIR_FUND, FD, SETTLEMENT) and a status; keep last four digits plus an encrypted full number. | One bank account fact in one place for signatories, the bank book and settlement. | SOC-102 |
| GOV-03 | should | Add `committee_term_seat.post_title` separate from the access role; optionally a delegation table and `GET /api/v1/committee`. | Members need to know the office bearers; access must not depend on titles. | SOC-169 (new) if not done in the PR |
| GOV-09 | should | Add the handover (`DRAFT → TRANSFERRED → ACKNOWLEDGED / CANCELLED`) and committee-term (`PROPOSED → ACTIVE → ENDED / WITHDRAWN`) state diagrams to `docs/api/committee-handover.md`. Drafts are in `docs/delivery/tasks/M2-governance-design.md`. | The archive diagrams show none of this. | SOC-164 |
| PLT-22 | must | Rebase onto #38 after it merges (see above). | Duplicate handler, migration table conflict. | — |

#### PR [#41](https://github.com/ayushrai007/Societix/pull/41) — Twilio SMS and WhatsApp delivery (SOC-31; not in the review, inferred)

| Item | Priority | What to change in the PR | Why | Ticket |
|---|---|---|---|---|
| GOV-02 | must | Proposed (GOV-02, not decided yet): map a `read` status callback to a distinct `READ` state (with `read_at`) instead of `DELIVERED`, with the precedence above, or leave a clear TODO pointing to SOC-33. | `NotificationDeliveryAttemptStore` on `master` already does this for WhatsApp; this PR adds the same mapping for Twilio. | SOC-33 (new) |
| PLT-15 | should | No change needed now; SOC-33 adds message classes and quiet hours on top. The review's separate `channel_event` table is deliberately dropped: V14 `notification_delivery_attempt` already keeps one row per channel attempt, and SOC-33 extends it. | One delivery log, not two. | SOC-33 (new) |

#### PRs [#43](https://github.com/ayushrai007/Societix/pull/43) and [#44](https://github.com/ayushrai007/Societix/pull/44) — accounting periods (SOC-100 part 2A, V17, and part 2B, V22; not in the review)

| Item | Priority | What to change in the PR | Why | Ticket |
|---|---|---|---|---|
| FIN-01 | must | No change needed: #43 seals committed journals (`created_in_xact`) and adds the read API at `/api/v1/accounting-periods`. | The two gaps the review found in the plan. | SOC-100 part 2 |
| — | must | Decided 2026-12-16: a society's first manual period starts on 1 April of its financial year, and a year closes only with continuous cover from 1 April to 31 March. #43 enforces the 1 April start from head `672ed94`. #44 (`1302de4`) still needs to rebase onto it, and its year-close check only requires the periods to reach 31 March. | A closed year accepts no new period, so an uncovered start could never be fixed. | SOC-100 part 2 |
| PLT-08 | must | #44 registers an acknowledging (or real) handler for its five event types (`treasury.period.closing-started`, `.closed`, `.close-rejected`, `.reopened` and `treasury.financial-year.closed`), next to #43's `AccountingPeriodEventHandlers`, and its outbox test proves none of them is parked. | #44's `docs/api/events.md` says no handler is registered, so these events retry and are then parked, and later consumers never see them. Found by the second review of this PR. | SOC-100 part 2 |

### Merged PRs

Merged code is never edited in place; each change below is carried by the named ticket (and a new
migration where schema changes).

| PR | Ticket | Item | Priority | What to change | Why | Carried by |
|---|---|---|---|---|---|---|
| [#5](https://github.com/ayushrai007/Societix/pull/5) | SOC-1 | PLT-11 | must | Add a "Docs status" checklist to the PR template and point it at `docs/api/conventions.md`. | Backlog status, task docs and `docs/api` drifted from the code. | This PR |
| [#6](https://github.com/ayushrai007/Societix/pull/6), [#7](https://github.com/ayushrai007/Societix/pull/7), [#9](https://github.com/ayushrai007/Societix/pull/9), [#11](https://github.com/ayushrai007/Societix/pull/11) | SOC-4, SOC-3, SOC-5 | PLT-11 | must | Task docs still say "Open, not merged"; backlog shows To Do. Mark merged and Done; explain why V7/V8 are unused. | Teammates and agents read these as the truth. | This PR |
| [#9](https://github.com/ayushrai007/Societix/pull/9) | SOC-5 | PLT-23 | should | Document that tenant-table foreign keys include `tenant_id`; add a `pg_constraint` check. | Defence in depth for the isolation non-negotiable. | This PR (rule); SOC-44 (new) |
| [#13](https://github.com/ayushrai007/Societix/pull/13) | SOC-10 | PLT-09 | should | `POST /api/v1/societies` returns a `Location` with no GET; add `GET /api/v1/societies/{id}` and a test that follows every 201 `Location`. | Clients and SDKs follow Location. | SOC-54 (new) |
| [#13](https://github.com/ayushrai007/Societix/pull/13) | SOC-10 | PLT-07 | must | Add `society.timezone` (default `Asia/Kolkata`) and a business date. | Due dates and reminders computed from UTC fire on the wrong day. | SOC-23 (new) |
| [#13](https://github.com/ayushrai007/Societix/pull/13) | SOC-10 | PLT-11 | must | `docs/api/societies.md` creation-flag text was stale. | Stale docs. | This PR |
| [#14](https://github.com/ayushrai007/Societix/pull/14) | SOC-20/21 | PLT-08 | must | Add an event-type registry with consumers or an audit-only marker; test registry against `docs/api/events.md`. | Payout events have no handler and will be parked. | SOC-24 (new) |
| [#15](https://github.com/ayushrai007/Societix/pull/15) | SOC-41 | PLT-17 | should | Add a readiness group, separate the metrics flag from the society-creation flag, document all flags. | A started app that cannot send OTP claims or notifications should not take traffic. | SOC-43 (new) |
| [#16](https://github.com/ayushrai007/Societix/pull/16) | SOC-22 | PLT-07 | must | The daily job runs in a UTC default and has no per-tenant deduplication; add `job_run` and the society business date. | No double reminders after a retry; correct due dates. | SOC-23 (new) |
| [#17](https://github.com/ayushrai007/Societix/pull/17) | SOC-100 part 1 | FIN-01 | must | V11 blocks UPDATE/DELETE but not appending balanced lines to an old journal; add sealing in V17. | An old journal could be changed by addition. | SOC-100 part 2 |
| [#17](https://github.com/ayushrai007/Societix/pull/17) | SOC-100 part 1 | FIN-08 | should | Add voucher types and numbers to ledger transactions and a manual voucher flow. | Bank charges and year-end entries need a manual path; auditors expect voucher numbers (inferred). | SOC-109 (new) |
| [#17](https://github.com/ayushrai007/Societix/pull/17) | SOC-100 part 1 | FIN-04 | should | Seed an `UNMATCHED_RECEIPTS` suspense liability (new migration). | Unmatched money must sit somewhere visible. | SOC-108 (new) |
| [#18](https://github.com/ayushrai007/Societix/pull/18) | docs | PLT-12 | must | The rendered PDFs come from HTML that is not committed; commit the source or drop the PDFs. | They cannot be regenerated. | SOC-8 (new) |
| [#19](https://github.com/ayushrai007/Societix/pull/19), [#21](https://github.com/ayushrai007/Societix/pull/21) | SOC-11 | RES-01 | must | One active society per identity (V9 index) and one `tenantId` claim; allow several societies with a server-validated selection. | Landlords and family members hold homes in two societies (inferred); the index swap is cheap before production data. | SOC-15 (new) |
| [#19](https://github.com/ayushrai007/Societix/pull/19), [#21](https://github.com/ayushrai007/Societix/pull/21) | SOC-11 | RES-02 | must | No display name on identity or membership; add one to the membership. | A Secretary cannot approve a phone number they do not recognise. | SOC-16 (new) |
| [#22](https://github.com/ayushrai007/Societix/pull/22) | SOC-12 | PLT-02 | must | Authorization is role plus tenant only; add unit-scoped object checks returning 404. | A tenant must not see the landlord's arrears (inferred). | SOC-19 (new) |
| [#22](https://github.com/ayushrai007/Societix/pull/22) | SOC-12 | PLT-03 | should | Add FACILITY_MANAGER and ACCOUNTANT, a generated capability matrix and `GET /api/v1/me/capabilities`. | Otherwise outsiders must be made Secretary or Treasurer, breaking maker-checker. | SOC-51 (new) |
| [#22](https://github.com/ayushrai007/Societix/pull/22) | SOC-12 | RES-07 | should | `GET /api/v1/memberships` returns every phone in clear as a bare array; mask by default, page it, add a logged reveal. | It is the largest personal-data exposure. | SOC-142, SOC-144 (new) |
| [#20](https://github.com/ayushrai007/Societix/pull/20) | SOC-30 | PLT-05 | should | `resident_notification` has no read column and no GET; add the resident inbox. | Stored in-app notifications nobody can read. | SOC-32 (new) |
| [#24](https://github.com/ayushrai007/Societix/pull/24) | SOC-105 | FIN-09, RPT-05 | should | Add the statutory report pack, rename P&L to Income & Expenditure in the UI (inferred), fiscal-year trial balance with comparatives. | The auditor and the AGM need these; SOC-202/203 need ledger-level reports. | SOC-110 (new) |
| [#24](https://github.com/ayushrai007/Societix/pull/24) | SOC-105 | RPT-01 | should | Large ranges move to asynchronous report runs with expiring downloads. | Large ledgers time out; exports are where personal data leaves. | SOC-25 (new) |
| [#25](https://github.com/ayushrai007/Societix/pull/25) | SOC-106 | FIN-11 | must | No GET, no reject/cancel/fail/return states, no consumer for payout events, no provider inbox. | A merged money path that cannot complete; a checker cannot see the queue. | SOC-111 (new) |
| [#25](https://github.com/ayushrai007/Societix/pull/25) | SOC-106 | VEN-01 | must | Replace free-text `vendor_reference` with a vendor master and approved bank revisions. | Payment-fraud vector; TDS needs PAN. | SOC-112 (new) |
| [#25](https://github.com/ayushrai007/Societix/pull/25) | SOC-106 | PLT-09 | should | `Location: /payouts/{id}` has no GET. | Contract correctness. | SOC-111 (new) |
| [#25](https://github.com/ayushrai007/Societix/pull/25) | SOC-106 | VEN-03 | should | Move payout approval onto a reusable approval-chain engine with thresholds. | One approvals inbox; societies delegate by amount (inferred). | SOC-114 (new) |
| [#25](https://github.com/ayushrai007/Societix/pull/25) | SOC-106 | PLT-01 | must | A replayed create returns 201 again; conventions require the original status. | One idempotency behaviour for all money commands. | SOC-50 (new) |
| [#26](https://github.com/ayushrai007/Societix/pull/26) | SOC-100 part 2 plan | FIN-01 | must | Add the three deltas (sealing, period read API, full-history import decided 2026-12-15) to the plan. PR #43 uses `/api/v1/accounting-periods`. | Payouts cannot run and no bill can post until periods exist. | This PR (plan); SOC-100 part 2 |
| [#27](https://github.com/ayushrai007/Societix/pull/27) | SOC-13 | RES-01, DNC-06 | must | The request-scoped tenant binding must take a server-validated selected society when multi-society arrives, never a client parameter. | Fail-closed tenancy. | SOC-15 (new) |
| [#28](https://github.com/ayushrai007/Societix/pull/28) | M2 assignment | PLT-11 | must | `docs/jira/README.md` still listed SOC-160/161/164 under Shree and SOC-163 under Ayush. | Owner lists disagreed. | This PR |
| [#29](https://github.com/ayushrai007/Societix/pull/29) | SOC-31 | PLT-15, GOV-02 | should / must | Add message classes, quiet hours, a community digest and (proposed, GOV-02 not decided) a distinct `READ` state. | Resident attention; statutory evidence. | SOC-33 (new) |
| [#30](https://github.com/ayushrai007/Societix/pull/30) | SOC-40 | FIN-20 | should | Filter the audit log by resource, actor and date. | "Who changed this bill" is the first auditor question. | SOC-42 (new) |
| [#30](https://github.com/ayushrai007/Societix/pull/30) | SOC-40 | PLT-14 | should | Add an append-only access log for reveals, exports and downloads. | The privacy promise needs evidence of who looked at what. | SOC-144 (new) |
| [#30](https://github.com/ayushrai007/Societix/pull/30) | SOC-40 | PLT-11 | must | No `docs/api` page for the three audit-log endpoints. | Undocumented API. | This PR |
| [#33](https://github.com/ayushrai007/Societix/pull/33)–[#36](https://github.com/ayushrai007/Societix/pull/36) | SOC-14 | RES-03 | must | One active occupancy per membership; OWNER/TENANT only; vacating suspends owners. Add dated ownership and widen residence. | In a co-operative society the member is the owner (inferred); SOC-101 and SOC-162 need ownership apart from residence. | SOC-17 (new) |
| [#33](https://github.com/ayushrai007/Societix/pull/33)–[#36](https://github.com/ayushrai007/Societix/pull/36) | SOC-14 | RES-08, RES-09 | must / should | Unit label unique per society with free-text wing; add blocks and billing attributes. | Two towers can both have flat 101; formulas need attributes to read. | SOC-18 (new) |
| [#33](https://github.com/ayushrai007/Societix/pull/33)–[#36](https://github.com/ayushrai007/Societix/pull/36) | SOC-14 | RES-13 | must | SOC-14 showed To Do; add Known limits and the research-baseline note. | Teammates read the backlog as the source of truth. | This PR |
| [#33](https://github.com/ayushrai007/Societix/pull/33)–[#36](https://github.com/ayushrai007/Societix/pull/36) | SOC-14 | PLT-01 | must | Units use offset paging; allowed only for capped admin lists per the new conventions. | One list shape. | SOC-50 (new) |
| [#40](https://github.com/ayushrai007/Societix/pull/40) | SOC-180..183 owners | AI-01..05 | must / should | Nothing: it only moved SOC-180..183 to Aditya. The review's changes to these tasks are in their backlog entries and prompts. | Owner and scope changes stay separate. | SOC-180..183 |

## Upcoming tickets: what changed on `master`

These tasks are not built (some have an open PR, noted above). Their backlog entry, CSV row and
codegen prompt were edited in this PR; each prompt gained a "Review deltas" section with its
do-not-copy rules.

| Ticket | Items | Main change |
|---|---|---|
| SOC-100 part 2 | FIN-01 | Journal sealing, period read API, and a schema that lets SOC-200 add earlier years (full-history import, decided 2026-12-15). |
| SOC-101 | FIN-02, FIN-07, FIN-13, FIN-14, FIN-17, RES-04, PRK-03 | Bill heads, versioned charge rules, previewed bill runs, frozen payer and unit snapshot, GST lines, corrections as reversals, bill PDF at posting, resident dues. **Needs re-estimating** (review sizes it XL). New preconditions SOC-17, SOC-18, SOC-23, SOC-52, SOC-19. |
| SOC-102 | FIN-12 | Settlement uses the bank-account master linked to a ledger account. |
| SOC-103 | FIN-03, FIN-04, FIN-13, FIN-15 | Webhook posts through the general receipt model (SOC-107); unmatched money to suspense; resident statement. |
| SOC-104 | FIN-05, FIN-06 | Reminder rule table, dated interest rules from bylaws, waivers, disputes, deferments, arrears endpoint, quiet hours. |
| SOC-120 / 121 / 122 / 123 / 124 | GATE-01..04, 07, 11..14, PRK-01, PLT-19 | See PR #32 above; passes as signed offline-verifiable tokens; ANPR adapter that never auto-opens on low confidence; language set from `docs/standards/nfr.md`. |
| SOC-140 / 141 / 142 | DNC-01, GATE-10, PLT-13, RES-07, PLT-14 | No-ads rule; retention table and shorter-only window; restore replays purges; masked member list with logged reveal. |
| SOC-160 / 161 / 162 / 163 / 164 | GOV-01..03, GOV-06, FIN-10, HD-01, VEN-05, FIN-12, PLT-08, PLT-23 | READ state (proposed, GOV-02 not decided); voter roll from ownership (needs SOC-17); PR #39 fixes above. |
| SOC-180 / 181 / 182 / 183 | AI-01..05, GOV-07, VEN-04 | Help corpus first; corpus sources must exist and be versioned; citations or abstention; role and unit-scoped, read-only; confirmed ticket drafts; minutes and quotations need their stores. |
| SOC-200 / 201 / 202 / 203 | FIN-01, RES-10, FIN-16, PRK-01, FIN-09 | Full transaction history with one starting journal; import jobs with preview and source keys; explicit Tally account mapping; unused source data retained under privacy rules; vehicles into the register; verification at each period end; ledger-level comparison. |

## New backlog tickets

Added with Sprint `Backlog`, Status `To Do` and label `nbh-review`. Assignee is the owner of the task
being followed up where that is obvious, otherwise `TBD`. Points: S = 1–2, M = 3, L = 5, XL = 8
(split before starting). Numbers take the next free id inside each epic's block; SOC-145 and SOC-150
were skipped because they appear as examples in the git-workflow guide.

| Ticket | Epic | Title | Items (priority) | Points | Priority | Assignee |
|---|---|---|---|---|---|---|
| SOC-7 | Foundations: Project Setup | Machine-readable API contract (OpenAPI) and drift check | PLT-10 (should) | 3 | Medium | TBD |
| SOC-8 | Foundations: Project Setup | Current diagrams and a Flyway-generated ERD | PLT-12 (must) | 3 | High | TBD |
| SOC-9 | Foundations: Project Setup | Label simulated demo flows | PLT-21 (should) | 1 | Medium | TBD |
| SOC-15 | Foundations: Auth & Tenancy | Membership in more than one society | RES-01 (must) | 5 | High | Shree |
| SOC-16 | Foundations: Auth & Tenancy | Member display name and optional email | RES-02 (must) | 2 | High | Shree |
| SOC-17 | Foundations: Auth & Tenancy | Separate unit ownership, residence and membership | RES-03 (must) | 5 | Highest | Shree |
| SOC-18 | Foundations: Auth & Tenancy | Blocks/wings in unit identity, and unit billing attributes | RES-08 (must), RES-09 (should) | 3 | High | Shree |
| SOC-19 | Foundations: Auth & Tenancy | Unit-scoped object authorization | PLT-02 (must) | 5 | High | Shree |
| SOC-23 | Foundations: Outbox & Jobs | Society timezone, business date and tenant job-run ledger | PLT-07 (must) | 3 | Highest | Ayush |
| SOC-24 | Foundations: Outbox & Jobs | Event type registry: no event without a consumer | PLT-08 (must) | 2 | Highest | Ayush |
| SOC-25 | Foundations: Outbox & Jobs | Asynchronous report runs with expiring downloads | RPT-01 (should) | 3 | Medium | TBD |
| SOC-32 | Foundations: Notifications | Resident notification inbox with read state | PLT-05 (should) | 2 | Medium | Ayush |
| SOC-33 | Foundations: Notifications | Message classes, quiet hours, digest and a READ delivery state | PLT-15 (should), GOV-02 (must) | 3 | Medium | Ayush |
| SOC-42 | Foundations: Audit & Monitoring | Audit-log queries by business record | FIN-20 (should) | 2 | Medium | Ayush |
| SOC-43 | Foundations: Audit & Monitoring | Readiness probe and configuration contract | PLT-17 (should) | 2 | Medium | Shree |
| SOC-44 | Foundations: Audit & Monitoring | Tenant-qualified foreign-key check | PLT-23 (should) | 1 | Medium | Aditya |
| SOC-50 | Foundations: Platform Services | Align the code with the API conventions | PLT-01 (must) | 3 | High | TBD |
| SOC-51 | Foundations: Platform Services | Capability matrix, facility-manager and accountant roles | PLT-03 (should) | 3 | Medium | TBD |
| SOC-52 | Foundations: Platform Services | Private file and attachment service | PLT-04 (must) | 3 | High | TBD |
| SOC-53 | Foundations: Platform Services | Per-society settings registry | PLT-06 (should) | 3 | Medium | TBD |
| SOC-54 | Foundations: Platform Services | Every Location header resolves | PLT-09 (should) | 1 | Medium | TBD |
| SOC-55 | Foundations: Platform Services | Committee dashboard summary | RPT-03 (should) | 2 | Medium | TBD |
| SOC-60 | Residents & Units | Move-in and move-out requests with document checklists | RES-05 (should) | 5 | Medium | TBD |
| SOC-61 | Residents & Units | Ownership transfer as a dated event | RES-06 (should) | 3 | Medium | TBD |
| SOC-107 | M1 Treasury (Money) | General receipts: manual entry, claims, allocation, advances, bounces | FIN-03 (must) | 5 | High | TBD |
| SOC-108 | M1 Treasury (Money) | Bank-statement reconciliation and suspense account | FIN-04 (should) | 5 | Medium | TBD |
| SOC-109 | M1 Treasury (Money) | Manual vouchers with types, series and maker-checker | FIN-08 (should) | 3 | Medium | Aditya |
| SOC-110 | M1 Treasury (Money) | Statutory report pack and fiscal-year statements | FIN-09 (should), RPT-05 (should) | 5 | Medium | Aditya |
| SOC-111 | M1 Treasury (Money) | Finish the payout lifecycle | FIN-11 (must) | 5 | High | Aditya |
| SOC-112 | M1 Treasury (Money) | Vendor master with approved bank revisions | VEN-01 (must), VEN-05 (must) | 3 | High | Aditya |
| SOC-113 | M1 Treasury (Money) | Vendor bills and payment against bills | VEN-02 (should) | 5 | Medium | TBD |
| SOC-114 | M1 Treasury (Money) | Reusable approval chains and an approvals inbox | VEN-03 (should) | 5 | Medium | TBD |
| SOC-115 | M1 Treasury (Money) | Purchase requests, quotations and purchase orders | VEN-04 (should) | 8 | Medium | TBD |
| SOC-125 | M4 Gate (Visitors, offline) | Workers: society staff and household help | GATE-05 (should) | 5 | Medium | TBD |
| SOC-126 | M4 Gate (Visitors, offline) | Vehicle register | PRK-01 (must) | 3 | High | TBD |
| SOC-127 | M4 Gate (Visitors, offline) | Parking areas, slots and dated allotments | PRK-02 (should), PRK-05 (should) | 3 | Medium | TBD |
| SOC-143 | M5 Privacy Shield | DPDP data-principal rights service and data map | PLT-13 (must) | 5 | High | TBD |
| SOC-144 | M5 Privacy Shield | Access log for reveals, exports and downloads | PLT-14 (should) | 3 | Medium | TBD |
| SOC-165 | M2 Governance & e-AGM | Society document repository | GOV-04 (must) | 3 | Highest | TBD |
| SOC-166 | M2 Governance & e-AGM | General notices and circulars | GOV-01 (should) | 3 | Medium | Aditya |
| SOC-167 | M2 Governance & e-AGM | Non-binding polls | GOV-05 (should) | 3 | Medium | TBD |
| SOC-168 | M2 Governance & e-AGM | Minutes as versioned records | GOV-07 (should) | 2 | Medium | TBD |
| SOC-169 | M2 Governance & e-AGM | Committee posts, delegation and public roster | GOV-03 (should) | 2 | Medium | Aditya |
| SOC-204 | M6 Smart-Switch Migration | Society data export package | PLT-18 (should) | 3 | Medium | TBD |
| SOC-220 | Helpdesk | Helpdesk module owns tickets | HD-01 (must) | 2 | High | TBD |
| SOC-221 | Helpdesk | Complaint tickets: categories, priority, reference, unit, reopen | HD-02 (should), HD-06 (should) | 3 | Medium | TBD |
| SOC-222 | Helpdesk | Assignment rules, SLA timers and escalation | HD-03 (should) | 5 | Medium | TBD |
| SOC-240 | Amenities | Amenity resources, slots and versioned policy | AMN-01 (should), AMN-02 (should) | 3 | Medium | TBD |
| SOC-241 | Amenities | Amenity holds and conflict-safe bookings | AMN-03 (should), AMN-06 (should) | 5 | Medium | TBD |
| SOC-242 | Amenities | Amenity fees and refundable deposits | AMN-04 (should) | 3 | Medium | TBD |
| SOC-260 | Assets & Maintenance | Asset register | INV-01 (should), INV-02 (should) | 3 | Medium | TBD |
| SOC-261 | Assets & Maintenance | Planned preventive maintenance schedules | INV-03 (should) | 5 | Medium | TBD |

## Parked "could" items

No ticket; revisit when the related module exists: GATE-06 (attendance from gate events, after
SOC-125), GATE-08 (material gate passes), GATE-09 (patrol checkpoints and incidents), GATE-15
(emergency contacts and SOS), RES-11 (leases), RES-12 (household emergency contacts and pets, opt-in
only), FIN-10 (budgets), FIN-18 (non-member and metered billing), HD-04 (visit slots and canned
replies), HD-05 (work permits), AMN-05 (classes and amenity visitors), PRK-04 (visitor parking
sessions), VEN-06 (local-services directory as a vendor role), INV-04 (store inventory), INV-05
(asset gate pass), GOV-08 (community events), RPT-04 (scheduled reports), AI-06 (help articles and
tutorials), PLT-16 (global search). GATE-13 is `could` but already has a ticket (SOC-124), so its
acceptance criteria were updated.

## Do-not-copy rules

These are deliberate differences from the comparator, not gaps. Each is also written into the
prompts and design docs it constrains.

| Rule | Societix does | Recorded in |
|---|---|---|
| DNC-01 | No advertising, tracking or cross-selling in transactional or governance flows; Societix earns by subscription. | prompts SOC-9, SOC-140; `delivery/tasks/M5-privacy-design.md` |
| DNC-02 | Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation. | prompts SOC-60, SOC-141, SOC-142, SOC-143, SOC-200, SOC-201; `delivery/tasks/SOC-200-history-import.md`, `delivery/tasks/M5-privacy-design.md` |
| DNC-03 | Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed. | prompts SOC-100, SOC-101, SOC-103, SOC-107, SOC-108, SOC-109, SOC-111, SOC-113, SOC-200, SOC-242; `api/billing-journals.md`, `api/billing.md`, `archive/modules/module-1-treasury-erp.md`, `delivery/tasks/SOC-100-accounting-periods.md`, `delivery/tasks/SOC-200-history-import.md` |
| DNC-04 | One versioned API whose list parameters are domain filters plus a cursor; no second legacy surface and no UI-grid query parameters. | prompts SOC-7, SOC-50; `api/conventions.md` |
| DNC-05 | Errors are problem+json with the real HTTP status; never a 200 response that hides a failure in the body. | prompts SOC-50, SOC-127; `api/conventions.md` |
| DNC-06 | The tenant comes from the verified membership and token. A selected society is a server-validated session choice, never a trusted request parameter. | prompts SOC-15, SOC-19, SOC-54, SOC-122; `api/conventions.md`, `api/request-tenancy.md`, `delivery/tasks/M4-gate-design.md` |
| DNC-07 | No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses. | prompts SOC-25, SOC-52, SOC-55, SOC-110, SOC-140, SOC-142, SOC-144, SOC-165, SOC-181, SOC-204; `api/reports.md`, `delivery/tasks/M3-ai-copilot-design.md`, `delivery/tasks/M5-privacy-design.md` |
| DNC-08 | No biometric attendance. Attendance comes from gate entries and exits; store an ID-verification outcome (who verified, when, document type, last four digits) rather than document images unless a police-verification process requires a copy. | prompts SOC-120, SOC-122, SOC-125; `delivery/tasks/M4-gate-design.md`, `delivery/tasks/M5-privacy-design.md` |
| DNC-09 | Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor. | prompts SOC-51, SOC-53, SOC-114, SOC-169, SOC-222, SOC-240 |
| DNC-10 | Only the committee sends notices. Vendors never message residents through Societix. | prompts SOC-33, SOC-112, SOC-160, SOC-166; `delivery/tasks/M2-governance-design.md` |
| DNC-11 | Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded. | prompts SOC-60, SOC-101, SOC-104, SOC-107, SOC-240, SOC-241; `api/billing.md`, `archive/modules/module-1-treasury-erp.md` |
| DNC-12 | Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly. | prompts SOC-53, SOC-121, SOC-122, SOC-123, SOC-124, SOC-125, SOC-126, SOC-141, SOC-143, SOC-201; `delivery/tasks/M4-gate-design.md`, `delivery/tasks/M5-privacy-design.md`, `delivery/tasks/SOC-200-history-import.md` |
| DNC-13 | The assistant never raises a ticket on its own. It proposes a draft that the user confirms, and the conversation stays in its own access-controlled store. | prompts SOC-168, SOC-180, SOC-181, SOC-182, SOC-183, SOC-221; `delivery/tasks/M3-ai-copilot-design.md` |
| DNC-14 | One vendor master with roles; never a second, unrelated vendor list. | prompts SOC-112, SOC-115, SOC-164 |
| DNC-15 | Build from Societix's own information architecture. Never copy the comparator's route names, screen names, UI text, layout, assets or branding. | prompts SOC-127 |
| DNC-16 | Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist. | prompts SOC-17, SOC-161, SOC-162, SOC-180, SOC-220; `delivery/tasks/M2-governance-design.md`, `delivery/tasks/M3-ai-copilot-design.md` |

## Item index

All 120 review items. "Docs changed here" names what this PR edited ("M4 design" means
`docs/delivery/tasks/M4-gate-design.md`, and so on for M2, M3 and M5); "Re-check" is the status
against the current code and PRs.

| Item | Title | Priority | Ticket | Docs changed here | Re-check |
|---|---|---|---|---|---|
| GATE-01 | Replace "operations addressed to a resident" with a visit addressed to a unit | must | SOC-122 (PR #32) | SOC-122 backlog/prompt, M4 design | Adjusted: partly done in PR #32 (unit addressing, occupant fan-out, first decision wins, V18). Remaining: states, exit, expiry, entry point, committee list |
| GATE-02 | Add visitor categories and entry modes to the contract | must | SOC-122 (PR #32) | SOC-122 backlog/prompt, M4 design | Applies |
| GATE-03 | Define what happens when the resident does not answer | must | SOC-122 (PR #32) | SOC-122 backlog/prompt, M4 design | Applies |
| GATE-04 | Specify pre-approved passes as a resource | should | SOC-123 | SOC-123 backlog/prompt, M4 design | Applies |
| GATE-05 | Model staff and household help as workers with assignments | should | SOC-125 (new) | new ticket and prompt | Applies |
| GATE-06 | Derive attendance from gate events | could | parked (could; builds on SOC-125) | noted in M4 design | Applies |
| GATE-07 | Model entrances (entry points) and guard shifts | should | SOC-120 (PR #32) | SOC-120 backlog/prompt, M4 design | Applies |
| GATE-08 | Personal and material gate passes (items leaving the society) | could | parked (could) | noted in M4 design | Applies |
| GATE-09 | Patrolling checkpoints and incident log | could | parked (could) | noted in M4 design | Applies |
| GATE-10 | Write down what the 30-day deletion keeps, and whether a society may shorten it | must | SOC-141; gate.md in PR #32; SOC-121 (tablet store) | SOC-141 backlog/prompt (server and tablet copies), SOC-121 prompt, M4 design, M5 design | Applies |
| GATE-11 | Delivery handling without an approval prompt | should | SOC-122, SOC-123 | SOC-122/123 backlog/prompts, M4 design | Applies |
| GATE-12 | State the gate latency target precisely | should | SOC-122 | SOC-122 AC, docs/standards/nfr.md, 04-the-6-modules | Applies |
| GATE-13 | Vehicle tags, ANPR and boom barriers: adapter first, hardware later | could | SOC-124 | SOC-124 backlog/prompt, M4 design | Applies |
| GATE-14 | Draw the gate diagrams the team will actually build | must | SOC-121/122 (PR #32); SOC-8 | new lifecycle, sync and two-gate diagrams in M4 design | Applies |
| GATE-15 | Society emergency contacts and SOS | could | parked (could) | noted in M4 design | Applies |
| RES-01 | Allow one person to belong to more than one society | must | SOC-15 (new) | new ticket; membership-onboarding and request-tenancy known limits | Applies |
| RES-02 | Store a display name (and optional email) for every member | must | SOC-16 (new) | new ticket; membership-onboarding known limits | Applies |
| RES-03 | Separate ownership, residence and society membership | must | SOC-17 (new) | new ticket; units.md and SOC-14 task doc known limits | Applies |
| RES-04 | Record who pays for each unit, and freeze it on the invoice | must | SOC-101 | SOC-101 backlog/prompt, docs/api/billing.md | Applies |
| RES-05 | A move-in / move-out workflow with configurable document checklists | should | SOC-60 (new) | new ticket and prompt | Applies |
| RES-06 | Ownership transfer as a dated event | should | SOC-61 (new) | new ticket and prompt | Applies |
| RES-07 | A masked resident directory and a paginated admin member list | should | SOC-142 | SOC-142 backlog/prompt, M5 design | Applies |
| RES-08 | Unit identity: block/wing must be part of uniqueness | must | SOC-18 (new) | new ticket; units.md known limits | Applies |
| RES-09 | Unit attributes needed for billing and operations | should | SOC-18 (new) | new ticket | Applies |
| RES-10 | Bulk unit and member import with a preview | should | SOC-200, SOC-201 | SOC-200/201 backlog/prompts, module-6 | Applies |
| RES-11 | Leases (rent agreements) for tenants | could | parked (could) | - | Applies |
| RES-12 | Household emergency contacts and pets (opt-in, minimal) | could | parked (could) | - | Applies |
| RES-13 | Fix the SOC-14 documentation status and research baseline | must | done in this PR | SOC-14 marked Done; Known limits in docs/tasks/SOC-14.md | Applies |
| FIN-01 | Build SOC-100 part 2 as planned, and add journal sealing | must | SOC-100 part 2; SOC-200 (history) | SOC-100 and SOC-200 backlog/prompts, accounting-periods plan review deltas, new SOC-200 import plan | Applies |
| FIN-02 | Specify the billing engine as bill heads → bill run → preview → post → invoices | must | SOC-101 | SOC-101 backlog/prompt, docs/api/billing.md | Applies |
| FIN-03 | Receipts beyond the virtual account: manual entry, claims, allocation, advances, bounces | must | SOC-107 (new), SOC-103 | new ticket; SOC-103 backlog/prompt; billing.md | Applies |
| FIN-04 | Bank-statement reconciliation and a suspense account | should | SOC-108 (new), SOC-103 | new ticket; billing.md | Applies |
| FIN-05 | Arrears, interest and late fees as dated, auditable rules | must | SOC-104 | SOC-104 backlog/prompt, billing.md, module-1 | Applies |
| FIN-06 | Make the reminder cadence a rule table, not four hard-coded days | should | SOC-104 | SOC-104 backlog/prompt, billing.md | Applies |
| FIN-07 | Corrections: credit/debit notes, cancellations and adjustments as reversals | must | SOC-101 | SOC-101 backlog/prompt, billing.md | Applies |
| FIN-08 | Manual vouchers with types, series and maker-checker | should | SOC-109 (new) | new ticket | Applies |
| FIN-09 | Complete the statutory report pack | should | SOC-110 (new) | new ticket; financial-statements.md planned follow-ups | Applies |
| FIN-10 | Budgets and budget-versus-actual | could | parked (could) | noted on SOC-163 | Applies |
| FIN-11 | Finish the payout lifecycle: consumers, provider evidence, failure states and read endpoints | must | SOC-111 (new) | new ticket; payouts.md known gaps | Applies |
| FIN-12 | One bank-account master shared by signatories, the bank book and settlement | should | SOC-102; PR #39 | SOC-102 backlog/prompt | Applies |
| FIN-13 | Resident-facing dues, statement of account and dispute | should | SOC-101, SOC-103 | SOC-101/103 backlog/prompts, billing.md | Applies |
| FIN-14 | Bill documents and delivery | should | SOC-101 | SOC-101 backlog/prompt, billing.md | Applies |
| FIN-15 | Add worked journal examples to the docs | should | done in this PR | new docs/api/billing-journals.md | Applies |
| FIN-16 | Tally mapping and import contract | should | SOC-200, SOC-202 | SOC-200/202 backlog/prompts, module-6, SOC-200 import plan | Applies; widened to full history (2026-12-15) |
| FIN-17 | GST on member bills (taxable flag, SAC, split CGST/SGST) | must | SOC-101 | SOC-101 backlog/prompt, billing.md | Applies |
| FIN-18 | Non-member and utility billing | could | parked (could) | - | Applies |
| FIN-19 | Correct the M1 narrative so it promises what will be built | must | done in this PR | M1 in docs/04-the-6-modules.md rewritten with Built/In PR/Planned | Applies |
| FIN-20 | Query the audit chain by business record | should | SOC-42 (new) | new ticket; docs/api/audit-log.md | Applies |
| HD-01 | Decide helpdesk ownership before PR #39 merges | must | SOC-220 (new); PR #39 | new epic and ticket; operations section in 04-the-6-modules | Applies |
| HD-02 | Extend the ticket schema for real complaints | should | SOC-221 (new); PR #39 | new ticket | Applies |
| HD-03 | Assignment rules, SLA timers and escalation | should | SOC-222 (new) | new ticket | Applies |
| HD-04 | In-home visit slots and canned replies | could | parked (could) | - | Applies |
| HD-05 | Work permits for contractor work | could | parked (could) | - | Applies |
| HD-06 | Ticket lifecycle diagram and API page | should | SOC-221 (new) | new ticket | Applies |
| AMN-01 | Add an Amenities epic and a scope decision | should | SOC-240 (new) | new epic; scope decision in 04-the-6-modules | Applies |
| AMN-02 | Resource, slot template and policy model (versioned) | should | SOC-240 (new) | new ticket | Applies |
| AMN-03 | Holds, bookings and conflict-safe capacity | should | SOC-241 (new) | new ticket | Applies |
| AMN-04 | Fees and refundable deposits through the ledger | should | SOC-242 (new) | new ticket | Applies |
| AMN-05 | Classes and amenity visitors | could | parked (could) | - | Applies |
| AMN-06 | Reservation state diagram | should | SOC-241 (new) | new ticket | Applies |
| PRK-01 | Add a vehicle register, because two tickets already depend on it | must | SOC-126 (new) | new ticket; SOC-124/201 depend on it | Applies |
| PRK-02 | Parking areas, slots and dated allotments with an exclusion constraint | should | SOC-127 (new) | new ticket | Applies |
| PRK-03 | Parking charges from allotments | should | SOC-101 | SOC-101 backlog/prompt, billing.md | Applies |
| PRK-04 | Visitor parking sessions | could | parked (could) | noted in M4 design | Applies |
| PRK-05 | Parking diagram and API page | should | SOC-127 (new) | new ticket | Applies |
| VEN-01 | A vendor master that payouts, contracts and TDS can reference | must | SOC-112 (new) | new ticket; payouts.md known gaps | Applies |
| VEN-02 | Vendor bills (payables) and payment against bills | should | SOC-113 (new) | new ticket | Applies |
| VEN-03 | A reusable approval-chain engine | should | SOC-114 (new) | new ticket | Applies |
| VEN-04 | Purchase requests, quotations and purchase orders | should | SOC-115 (new) | new ticket; SOC-183 depends on it | Applies |
| VEN-05 | Fold PR #39's vendor contracts into the vendor master | must | PR #39, else SOC-112 | SOC-164 backlog/prompt | Applies |
| VEN-06 | Service-vendor directory for residents (local services) | could | parked (could) | - | Applies |
| INV-01 | Scope decision: asset register and PPM first, store inventory later | should | SOC-260 (new) | new epic; scope decision in 04-the-6-modules | Applies |
| INV-02 | Asset register linked to vendors, contracts and the ledger | should | SOC-260 (new) | new ticket | Applies |
| INV-03 | PPM schedules that generate one task per occurrence | should | SOC-261 (new) | new ticket | Applies |
| INV-04 | Store inventory with signed stock movements | could | parked (could) | - | Applies |
| INV-05 | Asset gate pass | could | parked (could) | - | Applies |
| GOV-01 | Generalise the notice model beyond AGM notices | should | SOC-166 (new) | new ticket; M2 design | Applies |
| GOV-02 | Record "read" separately from "delivered" for statutory proof | must | SOC-160 (PR #38), SOC-33 (new); PR #41 | SOC-160 backlog/prompt, M2 design, events.md | Applies, and also to PR #41 (new since the report). Proposed: awaits a team decision |
| GOV-03 | Committee roster with posts and terms, and time-bounded offices | should | PR #39, else SOC-169 (new) | new ticket; M2 design | Applies |
| GOV-04 | A society document repository (bylaws, registration, audit reports, minutes) | must | SOC-165 (new) | new ticket; M2 design, M3 design | Applies |
| GOV-05 | Polls that are clearly not elections | should | SOC-167 (new) | new ticket; M2 design | Applies |
| GOV-06 | E-voting eligibility must come from ownership, not roles | must | SOC-161, SOC-162 | SOC-161/162 backlog/prompts, M2 design, dd-03 | Applies |
| GOV-07 | Minutes as a versioned record, not only an AI draft | should | SOC-168 (new), SOC-183 | new ticket; SOC-183 backlog/prompt | Applies |
| GOV-08 | Community events with RSVP | could | parked (could) | - | Applies |
| GOV-09 | Governance diagrams: update for PR #38/#39 reality | should | PR #38, PR #39; SOC-8 | M2 design diagrams renamed to shipped tables | Applies |
| RPT-01 | Asynchronous report runs with immutable parameters and expiring downloads | should | SOC-25 (new) | new ticket; docs/api/reports.md | Applies |
| RPT-02 | Report catalogue document | should | done in this PR | new docs/api/reports.md | Applies |
| RPT-03 | A dashboard summary endpoint with an "as of" time | should | SOC-55 (new) | new ticket | Applies |
| RPT-04 | Scheduled report delivery | could | parked (could) | noted in reports.md | Applies |
| RPT-05 | Financial statement endpoints: fiscal-year awareness and opening/closing proof | should | SOC-110 (new) | new ticket; financial-statements.md | Applies |
| AI-01 | Start with a product-help assistant grounded in Societix's own help docs | should | SOC-180, SOC-181 | backlog/prompts, M3 in 04-the-6-modules, M3 design | Applies |
| AI-02 | A conversation API with citations, abstention and deduplicated turns | should | SOC-181 | SOC-181 backlog/prompt, M3 design | Applies |
| AI-03 | Human handoff by reviewed ticket draft, and separate support from complaints | should | SOC-181; SOC-221 | SOC-181 backlog/prompt, M3 design | Applies |
| AI-04 | Write down the read-only, role-scoped guarantees | must | SOC-181, SOC-182 | backlog/prompts, M3 design, dd-04 | Applies |
| AI-05 | Corpus sources must exist, be versioned and honour deletion | must | SOC-180 | SOC-180 backlog/prompt, M3 design, dd-04 | Applies, stricter on deletion: a deleted or erased source is removed (never only flagged) within 24 hours; only a superseded source may be flagged. Changed after the second review of this PR, so deleted text cannot stay searchable. |
| AI-06 | Tutorials and in-app help content | could | parked (could) | - | Applies |
| PLT-01 | One active API conventions document that matches the code | must | done in this PR (doc); SOC-50 (new) for code | new docs/api/conventions.md; archive guide marked superseded | Applies |
| PLT-02 | Object-level authorization inside a society | must | SOC-19 (new) | new ticket | Applies |
| PLT-03 | Capability matrix and the missing operational personas | should | SOC-51 (new) | new ticket | Applies |
| PLT-04 | A private file and attachment service | must | SOC-52 (new) | new ticket | Applies |
| PLT-05 | Resident notification inbox API with read state | should | SOC-32 (new) | new ticket | Applies |
| PLT-06 | Per-society settings with defaults, versions and audit | should | SOC-53 (new) | new ticket | Applies |
| PLT-07 | Society timezone, business date and a tenant job-run ledger | must | SOC-23 (new) | new ticket; module-1 timezone line | Applies |
| PLT-08 | Event contract registry, with no event left without a consumer | must | SOC-24 (new); PRs #39, #44 | new ticket; events.md consumers | Applies |
| PLT-09 | Every `Location` header must resolve | should | SOC-54 (new), SOC-111 | new ticket; societies.md, payouts.md | Applies |
| PLT-10 | Publish a machine-readable API contract and test against it | should | SOC-7 (new) | new ticket | Applies |
| PLT-11 | Fix stale active docs found in this review | must | done in this PR | the stale docs listed in the item are corrected | Applies |
| PLT-12 | Current diagrams: architecture, ERD for V1–V20 and per-module flows | must | SOC-8 (new) | new ticket; archive ERD marked historical | Applies |
| PLT-13 | DPDP data-principal rights as a working service | must | SOC-143 (new), SOC-141 | new ticket; M5 design | Applies |
| PLT-14 | Access audit for reveals, exports and downloads | should | SOC-144 (new) | new ticket; M5 design | Applies |
| PLT-15 | Channel delivery states, quiet hours and digest | should | SOC-33 (new) | new ticket; events.md | Applies |
| PLT-16 | Quick-create shortcuts and a global search | could | parked (could) | - | Applies |
| PLT-17 | Readiness probe and configuration contract | should | SOC-43 (new) | new ticket | Applies |
| PLT-18 | An exit export package | should | SOC-204 (new) | new ticket; module-6 | Applies |
| PLT-19 | Accessibility and localisation as explicit NFRs | should | done in this PR (nfr.md); SOC-124 | new docs/standards/nfr.md; SOC-124 AC | Applies |
| PLT-20 | Performance, availability and recovery targets as measured hypotheses | should | done in this PR | nfr.md targets table; conflicting numbers replaced | Applies |
| PLT-21 | Label simulated behaviour in the demo and prototype | should | SOC-9 (new) | new ticket | Applies |
| PLT-22 | Merge-order plan for the open PRs (migration and handler clashes) | must | PRs #32, #38, #39 | merge order in database-migrations.md and this register | Adjusted: PR #32 already moved to V18 and rebased on master |
| PLT-23 | Tenant-qualified foreign keys as an enforced migration rule | should | SOC-44 (new); PR #39 | rule added to database-migrations.md | Applies |
| PLT-24 | Resolve archive-versus-active contradictions explicitly | should | done in this PR | contradictions table in docs/archive/README.md | Applies |
