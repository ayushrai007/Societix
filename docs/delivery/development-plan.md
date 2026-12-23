# Phased Development Plan

> [!WARNING]
> **Superseded delivery plan:** This historical 12–14 sprint planning document has been superseded
> by the active 8-week execution plan in [`../05-building-it.md`](../05-building-it.md) and the
> task backlog in [`../jira/societix-backlog.csv`](../jira/societix-backlog.csv).
> Availability, region, recovery and latency targets are not set here. They live in one place,
> [`../standards/nfr.md`](../standards/nfr.md), as hypotheses until measured. Figures in this plan
> that differ from that page are superseded.

This plan maps the four BRD delivery phases to engineering milestones, 2-week sprints, and
exit criteria. It assumes the architecture in [`../archive/01-architecture.md`](../archive/01-architecture.md),
the module specs in [`../archive/modules/`](../archive/modules/README.md), and the engineering conventions in
[`../standards/`](../standards/). Companion delivery docs:
[epics & stories](../archive/delivery/epics-and-stories.md) · [estimation & team](../archive/delivery/estimation-and-team.md) ·
[testing strategy](../archive/delivery/testing-strategy.md) · [CI/CD & DevOps](../archive/delivery/cicd-devops.md) ·
[Definition of Done](../archive/delivery/definition-of-done.md).

---

## 1. Planning assumptions

| Assumption | Value |
|---|---|
| Sprint length | 2 weeks |
| Phase 1 scale | 20 pilot societies, East Bengaluru |
| Phase 2 scale | 120 Bengaluru societies (~24k units, Yr1 target) |
| Phase 3 scale | Pune + Hyderabad; white-label B2B (JLL, CBRE) |
| Delivery style | Trunk-based, feature-flagged, continuous delivery to staging |
| Build order | Foundations → M1+M4 → M2+M3+M6; **M5 from day 1** |

**Non-negotiable invariants** (from the module dependency map):

- **M1 ledger before M2 and M6.** M2 capex/fund-hike voting references ledger fund balances;
  M6 reconciliation reconstructs the M1 ledger. Neither ships before M1's ledger is stable.
- **Foundations first.** IAM/RBAC, Notification fan-out, Audit log, RLS tenancy, and the
  outbox/event backbone precede all feature modules.
- **M5 privacy guardrails from the first commit.** No module that writes resident/visitor PII
  ships before M5's consent + purge controls cover that data path (BRD build-order invariant).

---

## 2. Phase → engineering milestone map

| BRD Phase | Eng milestone | Modules in scope | Headline outcome |
|---|---|---|---|
| **Phase 0 — Validate** | M0: Foundations + Walking Skeleton | Foundations, M5 (guardrails) | Repo, CI/CD, scaffold, one vertical slice green |
| **Phase 1 — MVP Wedge** | M1A: Autopilot Invoicing / M1B: Offline Gate | **M1**, **M4**, M5 | 20 pilot societies live on invoicing + gate |
| **Phase 2 — Governance** | M2A: e-AGM / M2B: Copilot / M2C: Smart-Switch | **M2**, **M3**, **M6**, M5 | e-AGM + Copilot live; 120 societies migrated |
| **Phase 3 — Scale & B2B** | M3A: Multi-region scale / M3B: White-label | all, hardening | Pune + Hyderabad; white-label ERP for FM firms |

---

## 3. Timeline (≈4 quarters)

```mermaid
gantt
    title Societix delivery roadmap (2-week sprints)
    dateFormat  YYYY-MM-DD
    axisFormat  %b
    section Phase 0 Validate
    Sprint 0 scaffold + walking skeleton    :p0a, 2026-01-05, 28d
    IAM / Tenancy-RLS / Audit / Notify      :p0b, after p0a, 28d
    M5 guardrails (consent, no-SDK, purge)  :p0c, 2026-01-05, 56d
    section Phase 1 MVP Wedge
    M1 Autopilot Invoicing (FR-1.1-1.5)     :p1a, after p0b, 56d
    M4 Offline Gate (FR-4.1-4.3)            :p1b, after p0b, 56d
    20-society pilot hardening              :p1c, after p1a, 28d
    section Phase 2 Governance
    M2 e-AGM (FR-2.1-2.4)                    :p2a, after p1c, 42d
    M3 AI Copilot (FR-3.1-3.4)              :p2b, after p1c, 56d
    M6 Smart-Switch ETL (FR-6.1-6.3)        :p2c, after p1c, 42d
    Scale to 120 societies                  :p2d, after p2a, 28d
    section Phase 3 Scale & B2B
    Multi-region hardening                  :p3a, after p2d, 42d
    White-label ERP (JLL/CBRE)              :p3b, after p3a, 42d
```

---

## 4. Phase 0 / Sprint 0 — Foundations & Walking Skeleton

**Goal:** a deployable skeleton proving the hardest cross-cutting concerns (tenancy, eventing,
payments, ledger) end-to-end before any feature breadth.

### 4.1 Sprint 0 deliverables

| Area | Deliverable |
|---|---|
| Repo & build | Maven project configured by a root `pom.xml`; Spring Modulith package boundaries for `treasury`, `governance`, `copilot`, `gate`, `privacy`, `migration`, and `platform`; `ArchUnit`/Modulith verification in CI |
| CI/CD skeleton | GitHub Actions: build + unit test on PR, Testcontainers integration lane, SAST/secret/dependency scan, image build to registry, deploy-to-dev — see [`../archive/delivery/cicd-devops.md`](../archive/delivery/cicd-devops.md) |
| Auth | Firebase Phone Auth, Firebase ID-token validation in the Spring resource server, and Societix claims (`userId`, `tenantId`, `roles`, `authorizationVersion`) |
| Tenancy / RLS | `tenant_id` on every tenant table; the authorization filter binds the verified token society and a transaction listener sets `app.tenant_id` transaction-locally; Flyway migrations enforce forced, fail-closed RLS; request-level isolation tests cover cross-tenant reads and writes |
| Eventing | Transactional **outbox** table in PostgreSQL + `@TransactionalEventListener` + a ShedLock-guarded `@Scheduled` poller; one event (`billing.invoice.raised`) wired producer→consumer. No broker in v1 — see [ADR-0008](../adr/0008-postgres-outbox-no-broker.md) |
| M5 guardrails | No-third-party-SDK lint gate; consent model stub; purge scheduler skeleton (`privacy.purge.due`) |
| Walking skeleton | **One vertical slice**: raise invoice → pay via PA sandbox (Razorpay/Cashfree) → webhook matched → double-entry ledger posting, all tenant-scoped and audited |

### 4.2 Walking skeleton flow

```mermaid
flowchart LR
    A[Secretary raises invoice] -->|billing.invoice.raised| B[Ledger: DR receivable]
    A --> C[VAN/VPA provisioned]
    D[Resident pays - PA sandbox] -->|payment webhook| E[Webhook Matcher]
    E -->|idempotent match| F[Ledger: CR receivable / DR bank]
    E -->|payment.settled| G[Audit log append]
    F --> G
```

**Sprint 0 exit criteria**

- [ ] `cd backend && ./mvnw verify` green; Modulith boundary tests pass in CI
- [ ] Cross-tenant read test **fails to return rows** (RLS proven)
- [ ] Walking-skeleton slice green in staging against PA sandbox
- [ ] No third-party tracking SDK present (compliance gate green)
- [ ] One synthetic tenant seeded; observability (Actuator health + structured logs with `traceId`) in place — OTel/Grafana deferred to a later scale step

---

## 5. Phase 1 — MVP Wedge (M1 + M4)

**Goal:** the two revenue/retention anchors — Autopilot Invoicing and the Offline Gate — live
across **20 pilot societies in East Bengaluru**. M1 and M4 are independent enough to run in
parallel streams once foundations exist.

| Milestone | Modules | Key deliverables | FRs |
|---|---|---|---|
| **M1A Autopilot Invoicing** | M1 | Multi-formula billing, VAN/VPA provisioning, zero-touch allocation, defaulter cadence (Day +1/+10/+15/+30), maker-checker payouts, double-entry ledger | FR-1.1–1.5 |
| **M1B Offline Gate** | M4 | Offline-authoritative SQLite edge, CRDT reconcile, multilingual guard UI, QR/visitor pre-approval, ANPR intake | FR-4.1–4.3 |
| Cross-cutting | M5 | Visitor-PII 30-day purge live; consent/masking on directory lookups | FR-5.1–5.3 |

**Dependencies:** foundations complete; M5 purge worker goes live with M4 (gate events carry
30-day-TTL PII). Notification fan-out required for defaulter cadence.

**Exit criteria**

- [ ] 20 societies invoicing with ≥95% payments auto-allocated (no manual journal)
- [ ] Gate check-in < **1.5 s** on pilot hardware; **zero data loss** in a simulated 6-hr blackout
- [ ] Defaulter cadence firing on schedule across in-app → WhatsApp → SMS → IVR
- [ ] Visitor PII purged at 30 days, verified by compliance test
- [ ] Pilot NPS / secretary-time-saved baselined (ties to Phase 0 validation interviews)

---

## 6. Phase 2 — Governance (M2 + M3 + M6)

**Goal:** launch e-AGM quorums, AI Copilot, and Smart-Switch ETL; scale to **120 Bengaluru
societies** (~24k units, Yr1 target).

| Milestone | Modules | Key deliverables | FRs |
|---|---|---|---|
| **M2A e-AGM** | M2 | Statutory notices, live quorum, cryptographic balloting, capex/fund-hike voting against M1 balances, committee handover | FR-2.1–2.4 |
| **M2B AI Copilot** | M3 | Grounded NL analytics over M1 ledger + M2 corpus, auto-MoM, bylaw advisor, tender comparison (pgvector RAG + Redis result cache) | FR-3.1–3.4 |
| **M2C Smart-Switch** | M6 | Tally/MyGate ETL ingest, balance verification, zero-downtime parallel run | FR-6.1–6.3 |

**Dependencies (critical path):**

- M2 capex voting **requires** M1 ledger fund balances (Phase 1).
- M3 **indexes** M1 ledger + M2 notices/MoM into pgvector — needs both corpora present.
- M6 **writes into** M1/M2 schemas — best built once those schemas are stable; M6 reconciliation
  reconstructs the M1 ledger, so M1 must be frozen/versioned first.

**Exit criteria**

- [ ] One full statutory e-AGM completed with verifiable tally and audit pack
- [ ] AI query p95 < **2.5 s**; answers grounded (citations to source ledger/notice rows)
- [ ] ≥100 societies migrated via Smart-Switch with balance verification reconciled to zero variance
- [ ] 120 societies live; per-society RLS isolation holds at scale

---

## 7. Phase 3 — Scale & B2B

**Goal:** expand to **Pune & Hyderabad**; ship **white-label ERP** for facility-management firms
(JLL, CBRE). Yr2 target 650 societies / 130k units.

| Milestone | Focus | Key deliverables |
|---|---|---|
| **M3A Multi-region scale** | Reliability | Second region validated; managed-PG failover drills + PITR restore rehearsals; autoscaling tuned; **introduce a message broker if ADR-0004's upgrade trigger has fired**; availability target per [`../standards/nfr.md`](../standards/nfr.md) proven over a quarter |
| **M3B White-label** | B2B | Tenant branding/theming, portfolio (multi-society) admin, FM-firm reporting rollups, contractual SLAs |

**Dependencies:** performance & tenancy isolation hardened in Phase 2; observability/SLOs
(see [`../archive/delivery/cicd-devops.md`](../archive/delivery/cicd-devops.md)) in place before B2B SLA commitments.

**Exit criteria**

- [ ] Region failover drill meets RPO/RTO; availability target from [`../standards/nfr.md`](../standards/nfr.md) sustained
- [ ] First white-label FM-firm portfolio onboarded with isolated branding + rollup reporting
- [ ] Load validated toward Yr2 scale (650 societies) with RLS isolation intact

---

## 8. Milestone summary table

| Milestone | Phase | Modules | Primary exit gate |
|---|---|---|---|
| M0 Foundations | 0 | Foundations + M5 | Walking skeleton green; RLS proven |
| M1A Invoicing | 1 | M1 | ≥95% auto-allocation across 20 societies |
| M1B Gate | 1 | M4 | <1.5s check-in; zero-loss blackout |
| M2A e-AGM | 2 | M2 | One verifiable statutory AGM |
| M2B Copilot | 2 | M3 | Grounded answers p95 <2.5s |
| M2C Smart-Switch | 2 | M6 | Zero-variance balance reconciliation |
| M3A Scale | 3 | all | NFR availability target + failover drill passed |
| M3B White-label | 3 | all | First FM-firm portfolio live |

---

## 9. Cross-phase dependency diagram

```mermaid
flowchart TD
    F[Foundations: IAM, Notify, Audit, RLS, outbox/events] --> M1
    F --> M4
    M5[M5 Privacy Shield - day 1, always on] -.consent/purge gates.-> M1 & M4 & M2
    M1 --> M2
    M1 --> M3
    M2 --> M3
    M1 -.schema stable.-> M6
    M2 -.schema stable.-> M6
    M1 & M4 --> SCALE[Multi-region scale + white-label]
    M2 & M3 & M6 --> SCALE
```
