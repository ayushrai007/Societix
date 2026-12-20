# Prompts — index & build order

**What this is:** one ready-to-paste Claude prompt per backlog task, in the order to build them.
**How to use:** for each task, load the three context docs (`../00-playbook.md`,
`../01-conventions.md`, `../02-tech-blueprint.md`), then paste the task's prompt. Review + test +
merge before the next one. **Do them in order — later tasks assume earlier ones exist.**

> **About surfaces:** prompts are grouped `backend/` and `mobile/` by where most of the work lives.
> Several backend tasks also include **web dashboard UI** (committee screens) and **resident-app UI**
> as part of the same vertical slice — build the UI alongside the backend in that task. There is no
> separate `web/` prompt set because the web work is small per-task and belongs with its API. If you
> prefer to split UI into its own tickets later, each task notes the UI piece in its deliverables.

## Phase 0 — Foundations (do first)

| Order | Task | Prompt |
|---|---|---|
| 1 | SOC-1 Repository & branch rules | [backend/SOC-1](backend/SOC-1-create-the-code-repository-and-branch-ru.md) |
| 2 | SOC-2 Scaffold Spring Boot backend | [backend/SOC-2](backend/SOC-2-scaffold-the-spring-boot-backend-as-a-mo.md) |
| 3 | SOC-3 Local Docker environment | [backend/SOC-3](backend/SOC-3-local-dev-environment-with-docker-compos.md) |
| 4 | SOC-4 CI pipeline | [backend/SOC-4](backend/SOC-4-set-up-the-ci-pipeline-build-test-on-eve.md) |
| 5 | SOC-5 Flyway migrations | [backend/SOC-5](backend/SOC-5-database-migrations-with-flyway.md) |
| 6 | SOC-10 Society (tenant) entity | [backend/SOC-10](backend/SOC-10-define-the-society-tenant-entity-and-onb.md) |
| 7 | SOC-11 Login (Firebase Phone Auth → Firebase ID token) | [backend/SOC-11](backend/SOC-11-user-login-with-otp-oidc.md) |
| 8 | SOC-12 Roles & permissions | [backend/SOC-12](backend/SOC-12-roles-and-permissions-rbac.md) |
| 9 | **SOC-13 Data isolation (RLS)** | [backend/SOC-13](backend/SOC-13-data-isolation-with-row-level-security-r.md) |
| 9a | SOC-14 Flat/Unit & member master records | [backend/SOC-14](backend/SOC-14-flat-unit-and-member-master-records.md) |
| 10 | SOC-20 Outbox table & events | [backend/SOC-20](backend/SOC-20-create-the-outbox-table-and-event-model.md) |
| 11 | SOC-21 Outbox poller | [backend/SOC-21](backend/SOC-21-background-job-that-drains-the-outbox.md) |
| 12 | SOC-22 Scheduled jobs | [backend/SOC-22](backend/SOC-22-scheduled-jobs-for-time-based-automation.md) |
| 13 | SOC-40 Audit log | [backend/SOC-40](backend/SOC-40-append-only-tamper-evident-audit-log.md) |
| 14 | SOC-41 Health & metrics | [backend/SOC-41](backend/SOC-41-health-checks-and-basic-metrics.md) |
| 15 | **SOC-140 No-trackers CI check** | [backend/SOC-140](backend/SOC-140-ci-check-no-ads-or-third-party-trackers.md) |
| 16 | SOC-6 Walking skeleton (end-to-end slice) | [backend/SOC-6](backend/SOC-6-walking-skeleton-one-feature-end-to-end.md) |

## Phase 1 — The valuable core: Treasury + Gate + Privacy

| Order | Task | Prompt |
|---|---|---|
| 17 | SOC-30 Notification service | [backend/SOC-30](backend/SOC-30-notification-service-with-channel-adapte.md) |
| 18 | SOC-31 Channel fallback & delivery log | [backend/SOC-31](backend/SOC-31-channel-fallback-and-delivery-logging.md) |
| 19 | SOC-100 Chart of accounts & ledger | [backend/SOC-100](backend/SOC-100-chart-of-accounts-and-double-entry-ledge.md) |
| 19a | SOC-100 part 2 Accounting periods & period close | [backend/SOC-100 part 2](backend/SOC-100-part-2-accounting-periods.md) |
| 20 | SOC-101 Billing engine | [backend/SOC-101](backend/SOC-101-multi-formula-billing-engine.md) |
| 21 | SOC-102 VAN / UPI VPA per flat | [backend/SOC-102](backend/SOC-102-give-each-flat-a-payment-number-van-upi-.md) |
| 22 | **SOC-103 Zero-touch payment matching (PAIR)** | [backend/SOC-103](backend/SOC-103-zero-touch-payment-matching-pair-task.md) |
| 23 | SOC-104 Defaulter cadence | [backend/SOC-104](backend/SOC-104-defaulter-reminder-cadence-day-1-to-30.md) |
| 24 | SOC-105 Financial statements | [backend/SOC-105](backend/SOC-105-financial-statements-trial-balance-p-l-b.md) |
| 25 | SOC-106 Maker-checker payouts | [backend/SOC-106](backend/SOC-106-maker-checker-vendor-payouts-with-tax-tr.md) |
| 26 | SOC-120 Gate app shell + local store | [mobile/SOC-120](mobile/SOC-120-gate-app-shell-with-local-on-device-stor.md) |
| 27 | SOC-121 Offline sync (CRDT) | [mobile/SOC-121](mobile/SOC-121-offline-sync-with-conflict-free-merge-cr.md) |
| 28 | SOC-122 Visitor check-in & approval | [backend/SOC-122](backend/SOC-122-visitor-check-in-and-resident-approval.md) |
| 29 | SOC-123 QR guest passes | [mobile/SOC-123](mobile/SOC-123-pre-approved-visitor-qr-passes.md) |
| 30 | SOC-124 Multilingual UI + ANPR | [mobile/SOC-124](mobile/SOC-124-multilingual-gate-ui-number-plate-readin.md) |
| 31 | SOC-141 30-day auto-delete | [backend/SOC-141](backend/SOC-141-30-day-automatic-deletion-of-visitor-dat.md) |
| 32 | SOC-142 Consent & directory masking | [backend/SOC-142](backend/SOC-142-resident-consent-and-directory-masking.md) |

**End of Phase 1 = pilot-ready.** A good place to pause and run a real pilot before Phase 2.

## Phase 2 — Governance, Copilot, Migration

| Order | Task | Prompt |
|---|---|---|
| 33 | SOC-160 AGM notices | [backend/SOC-160](backend/SOC-160-agm-meeting-notices-with-proof-of-delive.md) |
| 34 | SOC-161 Quorum engine | [backend/SOC-161](backend/SOC-161-live-quorum-engine.md) |
| 35 | **SOC-162 Secret e-voting (PAIR)** | [backend/SOC-162](backend/SOC-162-secret-verifiable-e-voting-pair-task.md) |
| 36 | SOC-163 Capex voting vs ledger | [backend/SOC-163](backend/SOC-163-capex-voting-linked-to-live-fund-balance.md) |
| 37 | SOC-164 Handover pack | [backend/SOC-164](backend/SOC-164-committee-handover-pack.md) |
| 38 | SOC-200 Tally/Excel import | [backend/SOC-200](backend/SOC-200-import-engine-for-tally-excel-exports.md) |
| 39 | SOC-201 MyGate import | [backend/SOC-201](backend/SOC-201-import-from-mygate-exports.md) |
| 40 | SOC-202 Balance verification | [backend/SOC-202](backend/SOC-202-balance-verification-after-import.md) |
| 41 | SOC-203 Parallel-run comparison | [backend/SOC-203](backend/SOC-203-parallel-run-comparison-for-safe-cut-ove.md) |
| 42 | SOC-180 pgvector + knowledge index | [backend/SOC-180](backend/SOC-180-set-up-pgvector-and-the-knowledge-index.md) |
| 43 | SOC-181 NL financial Q&A (RAG) | [backend/SOC-181](backend/SOC-181-natural-language-financial-q-a-rag.md) |
| 44 | SOC-182 Safe NL→data queries | [backend/SOC-182](backend/SOC-182-safe-natural-language-to-data-queries.md) |
| 45 | SOC-183 Auto-minutes + tender compare | [backend/SOC-183](backend/SOC-183-auto-draft-meeting-minutes-tender-compar.md) |

## Phase 3 — Review follow-ups (unscheduled)

Added by the NoBrokerHood comparison review; reasons are in
[`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
They carry Sprint `Backlog`. The order below follows their dependencies. Some are preconditions of
Phase 1 and 2 tasks: build SOC-17, SOC-18, SOC-19, SOC-23 and SOC-52 before SOC-101, SOC-107 before
SOC-103, SOC-24 before PR #39 merges, SOC-126 before SOC-124 and SOC-201, SOC-165 before SOC-180
indexes bylaws, and SOC-17 before SOC-161/162.
SOC-200 needs SOC-100 part 2, SOC-52 (private files) and SOC-144 (access log) first.
Other preconditions the prompts name: SOC-23 and SOC-53 before SOC-104; SOC-16 and SOC-144 before
SOC-142; SOC-19 and SOC-144 before SOC-181; SOC-168 and SOC-115 before SOC-180 (MOM and QUOTE kinds)
and SOC-183; SOC-18 before SOC-200 and SOC-166.
The Phase 1 and 2 prompts that changed carry a "Review deltas" section.

| Order | Task | Prompt |
|---|---|---|
| 46 | SOC-24 Event type registry: no event without a consumer | [backend/SOC-24](backend/SOC-24-event-type-registry-no-event-without-a-c.md) |
| 47 | SOC-23 Society timezone, business date and tenant job-run ledger | [backend/SOC-23](backend/SOC-23-society-timezone-business-date-and-tenan.md) |
| 48 | SOC-50 Align the code with the API conventions | [backend/SOC-50](backend/SOC-50-align-the-code-with-the-api-conventions.md) |
| 49 | SOC-15 Membership in more than one society | [backend/SOC-15](backend/SOC-15-membership-in-more-than-one-society.md) |
| 50 | SOC-16 Member display name and optional email | [backend/SOC-16](backend/SOC-16-member-display-name-and-optional-email.md) |
| 51 | SOC-17 Separate unit ownership, residence and membership | [backend/SOC-17](backend/SOC-17-separate-unit-ownership-residence-and-me.md) |
| 52 | SOC-18 Blocks/wings in unit identity, and unit billing attributes | [backend/SOC-18](backend/SOC-18-blocks-wings-in-unit-identity-and-unit-b.md) |
| 53 | SOC-19 Unit-scoped object authorization | [backend/SOC-19](backend/SOC-19-unit-scoped-object-authorization.md) |
| 54 | SOC-44 Tenant-qualified foreign-key check | [backend/SOC-44](backend/SOC-44-tenant-qualified-foreign-key-check.md) |
| 55 | SOC-51 Capability matrix, facility-manager and accountant roles | [backend/SOC-51](backend/SOC-51-capability-matrix-facility-manager-and-a.md) |
| 56 | SOC-52 Private file and attachment service | [backend/SOC-52](backend/SOC-52-private-file-and-attachment-service.md) |
| 57 | SOC-53 Per-society settings registry | [backend/SOC-53](backend/SOC-53-per-society-settings-registry.md) |
| 58 | SOC-54 Every Location header resolves | [backend/SOC-54](backend/SOC-54-every-location-header-resolves.md) |
| 59 | SOC-32 Resident notification inbox with read state | [backend/SOC-32](backend/SOC-32-resident-notification-inbox-with-read-st.md) |
| 60 | SOC-33 Message classes, quiet hours, digest and a READ delivery state | [backend/SOC-33](backend/SOC-33-message-classes-quiet-hours-digest-and-a.md) |
| 61 | SOC-42 Audit-log queries by business record | [backend/SOC-42](backend/SOC-42-audit-log-queries-by-business-record.md) |
| 62 | SOC-43 Readiness probe and configuration contract | [backend/SOC-43](backend/SOC-43-readiness-probe-and-configuration-contra.md) |
| 63 | SOC-7 Machine-readable API contract (OpenAPI) and drift check | [backend/SOC-7](backend/SOC-7-machine-readable-api-contract-openapi-an.md) |
| 64 | SOC-8 Current diagrams and a Flyway-generated ERD | [backend/SOC-8](backend/SOC-8-current-diagrams-and-a-flyway-generated-.md) |
| 65 | SOC-9 Label simulated demo flows | [backend/SOC-9](backend/SOC-9-label-simulated-demo-flows.md) |
| 66 | SOC-111 Finish the payout lifecycle | [backend/SOC-111](backend/SOC-111-finish-the-payout-lifecycle.md) |
| 67 | SOC-112 Vendor master with approved bank revisions | [backend/SOC-112](backend/SOC-112-vendor-master-with-approved-bank-revisio.md) |
| 68 | SOC-107 General receipts: manual entry, claims, allocation, advances, bounces | [backend/SOC-107](backend/SOC-107-general-receipts-manual-entry-claims-all.md) |
| 69 | SOC-108 Bank-statement reconciliation and suspense account | [backend/SOC-108](backend/SOC-108-bank-statement-reconciliation-and-suspen.md) |
| 70 | SOC-109 Manual vouchers with types, series and maker-checker | [backend/SOC-109](backend/SOC-109-manual-vouchers-with-types-series-and-ma.md) |
| 71 | SOC-144 Access log for reveals, exports and downloads | [backend/SOC-144](backend/SOC-144-access-log-for-reveals-exports-and-downl.md) |
| 72 | SOC-25 Asynchronous report runs with expiring downloads | [backend/SOC-25](backend/SOC-25-asynchronous-report-runs-with-expiring-d.md) |
| 73 | SOC-110 Statutory report pack and fiscal-year statements | [backend/SOC-110](backend/SOC-110-statutory-report-pack-and-fiscal-year-st.md) |
| 74 | SOC-60 Move-in and move-out requests with document checklists | [backend/SOC-60](backend/SOC-60-move-in-and-move-out-requests-with-docum.md) |
| 75 | SOC-61 Ownership transfer as a dated event | [backend/SOC-61](backend/SOC-61-ownership-transfer-as-a-dated-event.md) |
| 76 | SOC-143 DPDP data-principal rights service and data map | [backend/SOC-143](backend/SOC-143-dpdp-data-principal-rights-service-and-d.md) |
| 77 | SOC-126 Vehicle register | [backend/SOC-126](backend/SOC-126-vehicle-register.md) |
| 78 | SOC-125 Workers: society staff and household help | [backend/SOC-125](backend/SOC-125-workers-society-staff-and-household-help.md) |
| 79 | SOC-127 Parking areas, slots and dated allotments | [backend/SOC-127](backend/SOC-127-parking-areas-slots-and-dated-allotments.md) |
| 80 | SOC-165 Society document repository | [backend/SOC-165](backend/SOC-165-society-document-repository.md) |
| 81 | SOC-166 General notices and circulars | [backend/SOC-166](backend/SOC-166-general-notices-and-circulars.md) |
| 82 | SOC-168 Minutes as versioned records | [backend/SOC-168](backend/SOC-168-minutes-as-versioned-records.md) |
| 83 | SOC-169 Committee posts, delegation and public roster | [backend/SOC-169](backend/SOC-169-committee-posts-delegation-and-public-ro.md) |
| 84 | SOC-167 Non-binding polls | [backend/SOC-167](backend/SOC-167-non-binding-polls.md) |
| 85 | SOC-114 Reusable approval chains and an approvals inbox | [backend/SOC-114](backend/SOC-114-reusable-approval-chains-and-an-approval.md) |
| 86 | SOC-113 Vendor bills and payment against bills | [backend/SOC-113](backend/SOC-113-vendor-bills-and-payment-against-bills.md) |
| 87 | SOC-115 Purchase requests, quotations and purchase orders | [backend/SOC-115](backend/SOC-115-purchase-requests-quotations-and-purchas.md) |
| 88 | SOC-55 Committee dashboard summary | [backend/SOC-55](backend/SOC-55-committee-dashboard-summary.md) |
| 89 | SOC-204 Society data export package | [backend/SOC-204](backend/SOC-204-society-data-export-package.md) |
| 90 | SOC-220 Helpdesk module owns tickets | [backend/SOC-220](backend/SOC-220-helpdesk-module-owns-tickets.md) |
| 91 | SOC-221 Complaint tickets: categories, priority, reference, unit, reopen | [backend/SOC-221](backend/SOC-221-complaint-tickets-categories-priority-re.md) |
| 92 | SOC-222 Assignment rules, SLA timers and escalation | [backend/SOC-222](backend/SOC-222-assignment-rules-sla-timers-and-escalati.md) |
| 93 | SOC-240 Amenity resources, slots and versioned policy | [backend/SOC-240](backend/SOC-240-amenity-resources-slots-and-versioned-po.md) |
| 94 | SOC-241 Amenity holds and conflict-safe bookings | [backend/SOC-241](backend/SOC-241-amenity-holds-and-conflict-safe-bookings.md) |
| 95 | SOC-242 Amenity fees and refundable deposits | [backend/SOC-242](backend/SOC-242-amenity-fees-and-refundable-deposits.md) |
| 96 | SOC-260 Asset register | [backend/SOC-260](backend/SOC-260-asset-register.md) |
| 97 | SOC-261 Planned preventive maintenance schedules | [backend/SOC-261](backend/SOC-261-planned-preventive-maintenance-schedules.md) |

## Reminders

- **Order matters.** Each prompt lists its preconditions; if one isn't built, Claude is told to stop
  and say so.
- **Two end-to-end verification checkpoints:**
  1. *Early check:* **SOC-6 Walking skeleton** (scaffold + compose + DB migrations + basic slice).
  2. *Full-chain proven milestone:* after **SOC-103 / SOC-104** where the complete chain — tenancy
     isolation (SOC-13), transactional outbox (SOC-20/21), payment matching (SOC-103), and double-entry
     ledger posting (SOC-100/104) — is proven end-to-end.
- **Backend first:** All backend services, scheduled pollers, and database migrations are built first
  (Weeks 1–8, ending 1 Jan 2027). Tablet and mobile screens (SOC-120, SOC-121, SOC-123, SOC-124) and
  web console screens start after 1 Jan 2027.
- **The two PAIR tasks** (SOC-103, SOC-162) are the riskiest — have two people review, and don't
  rush them into a sprint's final days.
- **Every task ends with passing tests + human review before merge.** That gate is what makes the
  output trustworthy — see [`../00-playbook.md`](../00-playbook.md).
