# M5 — DPDP Act Privacy Shield

**Document:** SOC-DOC-M5 · **BRD FRs:** FR-5.1 … FR-5.3

> Anchors: [Architecture](../01-architecture.md) · [Glossary](../glossary.md) ·
> [Data model](../03-data-model.md) · [API spec](../04-api-specification.md) ·
> Compliance: [`../05-security-compliance.md`](../05-security-compliance.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as PLT-13
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this section and the text below disagree, this section wins. Nothing here is built yet: the
`privacy` package is empty.

**Superseded below:**

| Archive text | Status | Replaced by |
|---|---|---|
| §3 `PurgeSchedule.dataClass` (`PHOTO\|PHONE`) and `purgeAfter = created_at + 30d` | Superseded | GATE-10: more fields, and the clock starts at visit end, or at arrival when no end is recorded |
| §4.1 note that de-identified visit metadata is kept "per the society's policy" | Superseded | GATE-10 keep-list below |
| §5 `POST /api/v1/privacy/dsr` | Superseded | PLT-13 rights requests below |
| §7 "DPDP DSR" acceptance | Extended | PLT-13 |
| §10 open questions 1 (what metadata survives) and 2 (rights-request window) | Answered in part | GATE-10, PLT-13 |

### GATE-10 · Gate retention, summarised

Planned (SOC-141). Full rules are in [M4 review deltas](module-4-gate-infra.md#review-deltas-nobrokerhood-comparison-2026-12).

| Data | Rule |
|---|---|
| Visitor name, phone, photo, vehicle number, free-text notes | Deleted at visit end + 30 days, or arrival + 30 days when no end is recorded within 24 hours (proposed default) |
| Unit, category, entry point, times, decision actor, device event IDs | Kept as non-personal history |

A society may choose a shorter window only. Each purge run is recorded in the SOC-40 audit chain. A
restore replays purge records before going live.

### PLT-13 · DPDP rights as a working service

Planned (SOC-143, with purge records in SOC-141).
- **Data map.** SOC-143 produces `docs/privacy/data-map.md`. For each table and column it lists the
  personal-data class, purpose, lawful basis, retention class, and whether it is erasable or must be
  kept. Books of account are kept for statutory periods (inferred).
- **Requests.** `data_rights_request(tenant_id, id, membership_id, kind, status, due_on, handled_by,
  outcome)` with `kind ∈ {ACCESS, CORRECTION, ERASURE, GRIEVANCE, NOMINATION}`.
- **API.** `POST /api/v1/me/privacy/requests` for members, and `GET /api/v1/privacy/requests` for a
  designated grievance officer. The grievance contact is published in the app.
- **Erasure.** A job tombstones personal fields. It cascades to files (SOC-52) and to copilot
  embeddings (AI-05). It writes a deletion record that is replayed after any restore.
- **Imported data.** Access and erasure also cover the source data that SOC-200 and SOC-201 retain. See
  the [import plan](../../delivery/tasks/SOC-200-history-import.md#retained-source-data).
- **Dates.** The DPDP Rules were notified in November 2025, with phased commencement of about 18
  months for most duties (inferred from public reporting). Counsel must confirm dates and duties.

### PLT-14 · Access log for sensitive reads

Planned (SOC-144). `audit_log` (SOC-40) records changes, not reads. Add an append-only
`access_log(tenant_id, id, actor_membership_id, action, subject_type, subject_id, purpose, at,
trace_id)` with `action ∈ {REVEAL_PHONE, EXPORT, DOWNLOAD, COPILOT_QUERY, DIRECTORY_SEARCH}`. It is
kept apart from the audit chain so the chain stays small; a daily checkpoint hash may be written into
`audit_log`. Auditors read it through `GET /api/v1/access-log?cursor`.

### RES-07 · Masked member list and resident directory

Planned (SOC-142). Today `GET /api/v1/memberships` returns every member's decrypted phone number in
one unpaged list. The change:
- `GET /api/v1/memberships?status&role&unitId&q&limit&cursor` returns `items`, `nextCursor` and a
  masked phone such as `+91 ••••• •4321`.
- `POST /api/v1/memberships/{id}/phone-reveal` takes a `purpose`, writes an `access_log` row and
  returns the full number.
- `GET /api/v1/directory` lets residents find each other and honours the SOC-142 consent choices.
- Exports need a separate permission and carry a watermark.

## Do-not-copy rules

- **DNC-01:** no ads, tracking or cross-selling in any transactional or governance flow. Societix earns
  by subscription.
- **DNC-02:** no health, quarantine or vaccination records. Pets, vehicles and emergency contacts are
  collected only with a stated purpose and a way to withdraw.
- **DNC-07:** no tenant data in third-party dashboards or reports emailed to arbitrary addresses.
  Reports are links to role-checked downloads.
- **DNC-08:** no biometric attendance and no blanket ID-document images. Store a verification
  outcome, not the document, unless police verification needs a copy.
- **DNC-12:** gate personal data is kept at most 30 days after the visit ends or, when no end is
  recorded, after arrival. A society may shorten this, never lengthen it, except under a recorded legal
  hold for an incident.

## 1. Purpose & scope

M5 operationalizes Societix's core promise: **privacy by construction**, compliant with the
**DPDP Act 2023** (society = Data Fiduciary, Societix = Data Processor). It enforces the **zero-ad /
zero third-party-tracking** guarantee, auto-**purges visitor PII (photos + phone numbers) after 30
days**, and gives residents **granular consent** to mask their directory details (phone, occupancy)
without losing security access.

**Cross-cutting, not downstream.** M5 is not a leaf module — its consent and masking decisions **gate**
what M1 (resident directory) and M4 (gate directory lookups) may expose, and its purge worker consumes
`gate.visit.logged` from M4. It is designed in from Phase 0 (see
[modules/README](README.md#recommended-build-order--brd-delivery-phases)).

**Out of scope:** the society's own lawful-basis decisions (that is the Fiduciary's call); M5 provides
the mechanisms and evidence, not the legal determination.

## 2. Functional requirements (traceability)

| FR-id | Requirement | Notes |
|---|---|---|
| FR-5.1 | Zero-Ad SDK Guarantee | no third-party ad/tracking SDKs anywhere; enforced in build + CI (SBOM/dependency allowlist) |
| FR-5.2 | 30-Day Auto Data Purge | visitor facial photos + phone numbers hard-deleted after 30 days |
| FR-5.3 | Granular Resident Consent | self-manage directory masking of phone/occupancy without losing security access |

## 3. Domain model

Key entities: **ConsentRecord** (per resident, per purpose, versioned), **MaskingRule** (what is
hidden from whom), **PurgeSchedule** (TTL-driven deletion of PII), and **PurgeAudit** (proof of
deletion). Encryption of PII columns uses per-tenant envelope keys (see
[Architecture §6](../01-architecture.md#6-multi-tenancy-model)).

```mermaid
classDiagram
    class ConsentRecord {
      +uuid residentId
      +enum purpose // DIRECTORY|NOTIFICATIONS|...
      +bool granted
      +int version
      +datetime at
    }
    class MaskingRule {
      +uuid residentId
      +enum field // PHONE|OCCUPANCY
      +enum visibleTo // COMMITTEE_ONLY|NONE
    }
    class PurgeSchedule {
      +uuid subjectId   // visit event / pass
      +enum dataClass // PHOTO|PHONE
      +datetime purgeAfter // created_at + 30d
      +enum state // PENDING|PURGED
    }
    class PurgeAudit {
      +uuid subjectId
      +datetime purgedAt
      +string method // HARD_DELETE
    }
    ConsentRecord "1" --> "*" MaskingRule
    PurgeSchedule "1" --> "0..1" PurgeAudit
```

Full schema + key management in [`../03-data-model.md`](../03-data-model.md) and
[`../05-security-compliance.md`](../05-security-compliance.md).

## 4. Key workflows

### 4.1 30-day purge scheduler (FR-5.2)

```mermaid
sequenceDiagram
    participant M4 as Gate (M4)
    participant K as Outbox + poller
    participant SCH as Purge Scheduler (M5)
    participant W as Purge Worker
    participant DB as PostgreSQL (RLS)
    participant AUD as Audit
    M4->>K: gate.visit.logged (photo + phone, created_at)
    K->>SCH: consume → create PurgeSchedule(purgeAfter = +30d)
    Note over SCH: daily tick
    SCH->>K: emit privacy.purge.due for rows past TTL
    K->>W: consume purge.due
    W->>DB: HARD DELETE photo + phone (idempotent)
    W->>AUD: record audit.action.recorded (proof of deletion)
    W->>DB: PurgeSchedule.state = PURGED
```

The purge is a **hard delete** of the PII columns (not a flag); visit *metadata* needed for audit
(timestamps, allow/deny) may be retained in de-identified form per the society's policy.

### 4.2 Consent / directory masking (FR-5.3)

```mermaid
stateDiagram-v2
    [*] --> Default: resident onboarded (safe defaults)
    Default --> Masked: resident hides phone/occupancy
    Masked --> Default: resident unmasks
    Masked --> SecurityException: gate needs contact for active visit
    SecurityException --> Masked: visit ends
    note right of Masked: directory hides field from\nother residents; committee/gate\nretain minimal security access
    note right of SecurityException: masking never blocks a\nlegitimate security need
```

Masking governs **directory visibility**, not the existence of the data — a resident can hide their
phone from neighbours while the gate still reaches them for an active visitor. Every consent change is
versioned and audited.

## 5. APIs

Full conventions in [`../04-api-specification.md`](../04-api-specification.md).

| Method | Path | Purpose | Roles |
|---|---|---|---|
| GET | `/api/v1/privacy/consent` | View my consent/masking state | Resident, Tenant |
| PUT | `/api/v1/privacy/consent` | Update consent / masking rules | Resident, Tenant |
| GET | `/api/v1/privacy/purge/status` | Purge-schedule / compliance report | Secretary, Auditor |
| POST | `/api/v1/privacy/dsr` | DPDP data-subject request (access/erasure) | Resident, Tenant |
| GET | `/api/v1/privacy/sdk-attestation` | Zero-ad/no-tracking SBOM attestation | Auditor, Platform admin |

## 6. Events

From the [topic catalogue](../01-architecture.md#5-event-driven-topology):

**Produces:** `privacy.purge.due` (→ purge worker), `audit.action.recorded` (consent changes + proof
of deletion).
**Consumes:** `gate.visit.logged` (M4) to schedule purges; resident consent updates.

## 7. Acceptance criteria

- **FR-5.2 / 30-day purge** — *Given* a visitor photo and phone captured on day 0, *When* day 30
  passes, *Then* both are hard-deleted, a `PurgeAudit` proof exists, and the purge is idempotent
  (re-running deletes nothing new and errors on nothing).
- **FR-5.1 / zero-ad** — *Given* a production build, *When* CI runs the dependency/SBOM check, *Then*
  the presence of **any** third-party ad or tracking SDK fails the build; the attestation endpoint
  reflects a clean bill.
- **FR-5.3** — *Given* a resident masks their phone, *When* another resident views the directory,
  *Then* the phone is hidden; *When* the gate has an active visit for that resident, *Then* security
  access still functions. Consent state is versioned and auditable.
- **DPDP DSR** — *Given* an erasure request, *When* processed, *Then* the resident's personal data is
  deleted/anonymized within the policy window with an audit trail, subject to statutory retention.

## 8. Edge cases & failure modes

- **Purge during backup/replica lag:** deletion must propagate to standby (Hyderabad) and backups per
  retention policy — "deleted" means deleted everywhere recoverable.
- **Legal hold vs purge:** an active legal hold (e.g. M1 legal-notice case) suspends purge for the
  specific records, logged with justification.
- **Masking vs security tension:** masking never blocks a legitimate active-visit contact path; the
  exception is scoped and time-boxed.
- **Consent race:** last-writer-wins by version; stale client updates rejected.
- **Purge worker crash mid-batch:** idempotent per-row; resumes without double-auditing.
- **Zero-ad regression via transitive dep:** SBOM allowlist checks the full dependency tree, not just
  direct deps.

## 9. Dependencies

- **Internal:** M4 (source of visitor PII + `gate.visit.logged`), M1 (resident directory masking,
  legal-hold signals), M3 (masked fields excluded from retrieval), Audit (proof of deletion), IAM.
- **External:** CI/SBOM tooling (dependency allowlist), per-tenant KMS/envelope keys, backup/replica
  subsystem for propagated deletion.

## 10. Open questions

- Exact de-identified metadata retained post-purge vs fully deleted — policy per society or global?
- DSR SLA window and the interaction with statutory retention (e.g. financial records under M1).
- Legal-hold ownership: who can place/lift a hold, and its audit requirements?
- Consent-version schema: how far back do we retain prior consent states for proof?
