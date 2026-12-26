# M5 — Privacy design (active)

**Status:** active design. It was moved here, unchanged in meaning, from the [archived M5 spec](../../archive/modules/module-5-privacy-shield.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as PLT-13
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this page and the [archived M5 spec](../../archive/modules/module-5-privacy-shield.md) disagree, this page wins. Nothing here is built yet: the
`privacy` package is empty.

**Superseded in the archived spec** (section numbers refer to it):

| Archive text | Status | Replaced by |
|---|---|---|
| §3 `PurgeSchedule.dataClass` (`PHOTO\|PHONE`) and `purgeAfter = created_at + 30d` | Superseded | GATE-10: more fields, and the clock starts at visit end, or at arrival when no end is recorded |
| §4.1 note that de-identified visit metadata is kept "per the society's policy" | Superseded | GATE-10 keep-list below |
| §5 `POST /api/v1/privacy/dsr` | Superseded | PLT-13 rights requests below |
| §7 "DPDP DSR" acceptance | Extended | PLT-13 |
| §10 open questions 1 (what metadata survives) and 2 (rights-request window) | Answered in part | GATE-10, PLT-13 |

### GATE-10 · Gate retention, summarised

Built (PR #32 and SOC-141; see [the gate API](../../api/gate.md#visitor-data-retention)). Phone, photo,
vehicle number and notes are not collected. Full rules are in [the M4 gate design](M4-gate-design.md#review-deltas-nobrokerhood-comparison-2026-12).

| Data | Rule |
|---|---|
| Visitor name, phone, photo, vehicle number, free-text notes | Deleted at visit end + 30 days, or arrival + 30 days when no end is recorded within 24 hours (proposed default) |
| Visitor name in the gate tablet's encrypted SQLite operation log (PR #32), including check-ins pulled from other devices | Deleted or blanked on the tablet by the same window, even offline (device clock and last server time). A pull never resends personal fields past the window, so a reconnect cannot restore them |
| A check-in still waiting for its first accepted upload when its window passes | Personal fields removed on the tablet; uploaded without them and kept as non-personal history ([M4 rules](M4-gate-design.md#check-ins-that-expire-before-their-first-upload-gate-10)) |
| Unit, category, entry point, times, decision actor, device event IDs | Kept as non-personal history |

A society may choose a shorter window only. Each purge run is recorded in the SOC-40 audit chain. A
restore re-runs the purge at startup, before the web server starts (decided 2026-12-23; an exported
purge ledger was not built).

### PLT-13 · DPDP rights as a working service

Built in SOC-143; see [the task record](../../tasks/SOC-143.md) for what differs from the points below. Purge records are in SOC-141.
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
  the [import plan](SOC-200-history-import.md#retained-source-data).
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
