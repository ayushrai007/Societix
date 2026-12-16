# M4 — Offline Gate Infrastructure

**Document:** SOC-DOC-M4 · **BRD FRs:** FR-4.1 … FR-4.3

> Anchors: [Architecture](../01-architecture.md) · [Glossary](../glossary.md) ·
> [Data model](../03-data-model.md) · [API spec](../04-api-specification.md) ·
> Deep dive: [dd-02 Offline Gate CRDT Sync](../deep-dives/dd-02-offline-gate-crdt.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed this design. Item ids such as GATE-03 point to
the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
The current gate code is draft PR #32 (`V18__create_gate_operations.sql`, `docs/api/gate.md`).
Where this section and the text below disagree, this section wins.

**Superseded below:**

| Archive text | Status | Replaced by |
|---|---|---|
| §1 "Hot-path rule": check-in decisions are edge-local | Superseded | GATE-03: resident approval needs the network. Only pre-approved passes and staff passcodes decide locally. |
| §3 class diagram (`VisitorPass.kind`, `VisitEvent`, `SyncOp`, `GateDevice.siteId`) | Historical | GATE-01, GATE-02, GATE-04, GATE-07 below |
| §4.1 offline sync sequence (CRDT SyncOps, Lamport clock) | Historical | §4.3: PR #32's push/pull protocol (operation IDs, HLC, cursor) |
| §4.2 decision state diagram | Replaced | §4.2 visit lifecycle (GATE-14) |
| §5 "check-in decisions are local" and `GET /api/v1/gate/sync/since/{clock}` | Superseded | GATE-03; PR #32 uses `GET /api/v1/gate/sync?after={cursor}` |
| §7 "Hot path" acceptance | Superseded | GATE-12 |
| §7 "PII TTL" (30 days from capture) | Superseded | GATE-10: 30 days from visit end, or from arrival when no end is recorded |
| §10 open question on delivery-partner identity | Answered in part | GATE-11 |

### GATE-01 · A visit belongs to a unit (partly done in PR #32)

PR #32 already does three things. A check-in is addressed to a unit (`society_unit`) with a
`routingVersion`. The approval request fans out to the unit's current occupants
(`gate_visit_recipient`). The first decision wins, enforced by a unique index.

Still needed. Planned (SOC-122):
- A `gate_visit` row per visit with `unit_id`, `category`, `entry_point_id`, `state`, `version`,
  `expected_from`, `expected_until`, `arrived_at`, `decided_at`, `exited_at` and the creating device.
  PR #32's `gate_operation` log stays the event record; `operationId` and HLC stay the event identity.
- States: `INVITED`, `ARRIVED`, `AWAITING_HOST`, `TIMED_OUT`, `ADMITTED`, `DENIED`, `EXPIRED`,
  `REVOKED`, `EXITED`. See the lifecycle in §4.2.
- Exit: `POST /api/v1/gate/visits/{id}/exit`. Without an exit nobody knows who is inside, overstay
  cannot be checked, and the 30-day clock (GATE-10) has no start.
- Expiry: an invitation not used by `expected_until` becomes `EXPIRED`.
- Committee list: `GET /api/v1/gate/visits?unitId&state&from&to&cursor`, cursor-paged.
- Resident view: `GET /api/v1/me/visits` for the caller's own units. PR #32 serves the resident's
  pending list at `GET /api/v1/gate/visits` today, so one of the two routes has to move.

Schema goes into PR #32's V18 if it has not merged, otherwise a new migration (V23 or later).

### GATE-02 · Category and entry mode are two fields

The archive `kind` (`GUEST_QR|DELIVERY|ANPR|WALKIN`) mixes who came with how they got in. Planned (SOC-122):

| Field | Values |
|---|---|
| `category` | `GUEST`, `DELIVERY`, `CAB`, `SERVICE_PROVIDER`, `DAILY_HELP`, `STAFF`, `CONTRACTOR`, `OTHER` |
| `entry_mode` | `PRE_APPROVED_PASS`, `HOST_APPROVED`, `STAFF_PASSCODE`, `GUARD_OVERRIDE`, `VEHICLE_TAG` |

`GUARD_OVERRIDE` requires a reason code. Reports and retention differ by category.

### GATE-03 · When the resident does not answer

An unanswered request is the most common gate case. Planned (SOC-122): a society-level `gate_policy`.

| Field | Meaning |
|---|---|
| `approval_timeout_seconds` | How long to wait for an occupant's decision |
| `on_timeout` | `DENY`, `ESCALATE_TO_COMMITTEE_ON_DUTY` or `GUARD_DECIDES_WITH_REASON` |
| `delivery_default` | `LEAVE_AT_GATE` or `ASK` |
| `quiet_hours` | A window in which residents are not prompted and a short fallback applies (GATE-11) |

Rules:
- "No response" never becomes permission. A timed-out visit is decided only by the fallback actor.
- Every visit records the final actor: occupant, committee member on duty, or guard (with reason).
- Resident approval needs the network. The tablet decides locally only for pre-approved passes
  (GATE-04) and staff passcodes (GATE-05). An offline tablet cannot ask the host, so it applies
  `on_timeout` and never admits by default (to confirm in SOC-122).

### GATE-04 · Pre-approved passes

Planned (SOC-123): `visitor_pass(tenant_id, id, unit_id, issued_by_membership_id, category,
valid_from, valid_until, max_entries, entries_used, revoked_at, token_kid)`.
- The QR carries a short signed token (`pass_id`, `unit_id`, window, `kid`). The tablet verifies it
  offline with a society key it pulled earlier.
- API: `POST /api/v1/visitor-passes` (201, `Idempotency-Key`), `POST /api/v1/visitor-passes/{id}/revoke`,
  `GET /api/v1/me/visitor-passes`.
- `max_entries` settles offline double scans on sync. Losing scans are kept and flagged for review,
  never silently dropped. See §4.4.

### GATE-07 · Entry points and guard shifts

Planned (SOC-120): `entry_point(tenant_id, id, name, kind ∈ {PEDESTRIAN, VEHICLE, SERVICE})`, with
`entry_point_id` on `gate_device` and `gate_visit`. Add `guard_shift(tenant_id, id, device_id,
guard_membership_id, started_at, ended_at)`. A shift handover on a shared tablet requires the
incoming guard to re-authenticate. Named entrances are needed to reproduce the two-gate case (§4.4).

### GATE-10 · What the 30-day deletion keeps

Planned (SOC-141). The clock starts when the visit ends (exit, denial, expiry or revocation). If no
end is recorded within 24 hours of arrival, the daily job closes the visit and the clock starts from the
arrival time. So personal data is deleted at most 30 days after arrival when no end is recorded. The 24
hours is **Proposed**: a default the team can change.

| Data | Rule |
|---|---|
| Visitor name (incl. PR #32 `gate_operation.visitor_name`), phone, photo, vehicle number, free-text notes | Deleted at visit end + 30 days, or arrival + 30 days when no end is recorded |
| `unit_id`, category, entry point, times, decision actor, device event IDs | Kept as non-personal operational history |

- A society may choose a shorter window, never a longer one (DNC-12).
- A recorded legal hold for an incident can pause deletion for named visits only.
- Every purge run is recorded in the SOC-40 audit chain.
- A database restore must replay purge records before it goes live.

### GATE-11 · Deliveries without an approval prompt

Planned (SOC-122 / SOC-123): `delivery_preference(tenant_id, unit_id, mode ∈ {ASK, LEAVE_AT_GATE,
ALLOW_TO_DOOR}, valid_until)` and a parcel handover log `parcel(tenant_id, id, unit_id, carrier,
received_by_guard, received_at, collected_by_membership_id, collected_at)`. API:
`PUT /api/v1/me/delivery-preference` and `POST /api/v1/gate/parcels/{id}/collect`. Parcel handover is
separate from entry.

### GATE-12 · The 1.5 s target, made measurable

1.5 s means p95 from scan to on-screen decision, on the local path, on a named reference device,
with N passes cached. SOC-122 names the device and N. Add five adverse test cases to SOC-122:
1. Sync interrupted mid-push.
2. The same device event sent twice.
3. Guard shift change on the device.
4. Tablet clock skew.
5. Host in quiet hours or not answering.

### GATE-13 · Vehicles: adapter first, hardware later

Planned (SOC-124): `vehicle_access_event(tenant_id, entry_point_id, source ∈ {ANPR, RFID, FASTAG,
MANUAL}, raw_plate_hash, matched_vehicle_id NULL, confidence, vendor_event_id, observed_at)` with
`UNIQUE (tenant_id, source, vendor_event_id)`. A low-confidence read becomes a manual-review visit and
never opens the barrier by itself. Matches need the vehicle register, Planned (SOC-126).

### GATE-14 · Diagrams

§4.2 now shows the visit lifecycle. §4.3 shows PR #32's sync protocol. §4.4 shows a two-gate
conflict. These should move to `docs/api/gate.md` so they ship with the code.

### Related and parked items

- GATE-05 workers (society staff and household help with assignments and passcodes): Planned (SOC-125).
  A staff passcode entry creates a `DAILY_HELP` visit and an "arrived" notice, not an approval prompt.
- Parked "could" items, no ticket: GATE-06 attendance derived from gate entries and exits, GATE-08
  material passes for goods leaving, GATE-09 patrol checkpoints and incident log, GATE-15 emergency
  contacts and SOS, PRK-04 visitor parking sessions closed by the visit exit, and HD-04 technician
  visits as pre-approved `SERVICE_PROVIDER` visits.

## Do-not-copy rules

- **DNC-06:** the tenant comes from the verified membership and the bound device, never from a
  society ID the client sends. A tablet is bound to one society.
- **DNC-08:** no biometric attendance and no blanket ID-document images. Attendance comes from gate
  entries and exits; store a verification outcome, not the document, unless police verification
  needs a copy.
- **DNC-12:** gate personal data is kept at most 30 days after the visit ends or, when no end is
  recorded, after arrival. A society may shorten this, never lengthen it, except under a recorded legal
  hold for an incident.

## 1. Purpose & scope

M4 runs the security gate. The guard tablet is **authoritative offline**: it keeps operating through
wifi blackouts on a local **SQLite** store and reconciles to the cloud via **CRDTs** on reconnect, so
no visitor event is ever lost (BRD: zero loss over a 6-hour blackout). It presents a **multilingual
audio UI** in 8 Indian languages, and operates **smart access rails** — pre-approved visitor QR,
delivery-partner fast-track, and ANPR vehicle scanning. Every visit it logs feeds M5's 30-day purge.

**Hot-path rule.** Gate check-in decisions are made **edge-local** (never a cloud round-trip on the
critical path), targeting < 1.5 s (BRD NFR). The cloud is for sync, notification, and reporting only.

> **Superseded (GATE-03).** Resident approval needs the network. Only pre-approved passes and staff
> passcodes are decided on the tablet. See [Review deltas](#review-deltas-nobrokerhood-comparison-2026-12).

**Out of scope:** the purge itself (owned by M5), billing/access-fee logic (M1), and physical gate
hardware control beyond reading ANPR/QR inputs.

## 2. Functional requirements (traceability)

| FR-id | Requirement | Notes |
|---|---|---|
| FR-4.1 | Local SQLite Edge Sync | operate during gate wifi blackouts; CRDT merge on reconnect — see [dd-02](../deep-dives/dd-02-offline-gate-crdt.md) |
| FR-4.2 | Multilingual Audio UI | guard tablet in **8 Indian languages**, voice prompts |
| FR-4.3 | Smart Access Rails | pre-approved visitor QR, delivery-partner fast-track, ANPR vehicle scanning |

## 3. Domain model

Edge-local entities (SQLite) mirror a cloud projection. Each mutation is a CRDT operation tagged with
a device/site id and a logical clock for deterministic merge. See
[dd-02](../deep-dives/dd-02-offline-gate-crdt.md) and [`../03-data-model.md`](../03-data-model.md).

> **Historical.** The class diagram below predates PR #32 and GATE-01/02/04/07. See
> [Review deltas](#review-deltas-nobrokerhood-comparison-2026-12).

```mermaid
classDiagram
    class VisitorPass {
      +uuid id
      +enum kind // GUEST_QR|DELIVERY|ANPR|WALKIN
      +string nameMasked
      +string phone // PII, 30-day TTL
      +datetime validFrom
      +datetime validTo
    }
    class VisitEvent {
      +uuid id
      +uuid passId
      +enum dir // IN|OUT
      +datetime at
      +string deviceId
      +bytes photo // PII, 30-day TTL
    }
    class SyncOp {
      +uuid opId
      +string deviceId
      +long lamportClock
      +enum state // PENDING|SYNCED
    }
    class GateDevice {
      +string deviceId
      +string siteId
      +string locale // one of 8 languages
    }
    VisitorPass "1" --> "*" VisitEvent
    VisitEvent "1" --> "1" SyncOp
    GateDevice "1" --> "*" VisitEvent : captured at
```

## 4. Key workflows

### 4.1 Offline check-in + reconnect sync (FR-4.1 / FR-4.3)

> **Historical.** PR #32 does not use CRDT SyncOps or Lamport clocks. Its protocol is in §4.3.

```mermaid
sequenceDiagram
    participant V as Visitor
    participant G as Gate Tablet (SQLite/CRDT)
    participant GW as API Gateway
    participant M4 as Gate Sync (cloud)
    participant K as Outbox + poller
    Note over G: wifi BLACKOUT
    V->>G: show visitor QR / ANPR plate read
    G->>G: validate against local pass store (edge-local, <1.5s)
    G->>G: write VisitEvent + SyncOp (Lamport clock) to SQLite WAL
    G-->>V: allow / deny + audio prompt (local)
    Note over G,M4: wifi RECONNECTS
    G->>GW: push pending SyncOps (batch)
    GW->>M4: CRDT merge (idempotent, conflict-free)
    M4->>K: emit gate.visit.logged per merged event
    M4-->>G: ack + pull cloud-side pass updates
    K->>K: fan-out: M5 purge scheduler (30-day TTL), resident notification
```

Conflict resolution (two gates, same pass, overlapping edits) is handled by the CRDT merge —
derivation and the chosen CRDT type are in [dd-02](../deep-dives/dd-02-offline-gate-crdt.md).

### 4.2 Visit lifecycle (GATE-01, GATE-03, GATE-14)

Planned (SOC-122, SOC-123). This replaces the archive decision diagram. A visit is addressed to a
unit. A walk-in starts at `ARRIVED`; a pre-approved invitation starts at `INVITED`.

```mermaid
stateDiagram-v2
    [*] --> INVITED: host issues a pass
    [*] --> ARRIVED: guard records a walk-in
    INVITED --> ARRIVED: pass scanned at an entry point
    INVITED --> EXPIRED: window ends unused
    INVITED --> REVOKED: host revokes the pass
    ARRIVED --> ADMITTED: valid pass or staff passcode, decided locally
    ARRIVED --> ADMITTED: guard override with reason code
    ARRIVED --> AWAITING_HOST: request sent to current occupants
    ARRIVED --> DENIED: guard refuses with reason code
    AWAITING_HOST --> ADMITTED: first occupant approves
    AWAITING_HOST --> DENIED: first occupant denies
    AWAITING_HOST --> TIMED_OUT: approval timeout passes
    TIMED_OUT --> ADMITTED: fallback actor admits
    TIMED_OUT --> DENIED: on_timeout DENY or fallback actor denies
    ADMITTED --> EXITED: exit recorded, or closed by the daily job
    ARRIVED --> EXPIRED: closed by the daily job
    AWAITING_HOST --> EXPIRED: closed by the daily job
    TIMED_OUT --> EXPIRED: closed by the daily job
    DENIED --> [*]
    EXPIRED --> [*]
    REVOKED --> [*]
    EXITED --> [*]
    note right of TIMED_OUT
        No response never means yes.
        The fallback actor comes from gate_policy
        and is recorded on the visit.
    end note
```

`DENIED`, `EXPIRED`, `REVOKED` and `EXITED` start the 30-day clock for personal fields (GATE-10). The
daily job closes a visit that has no recorded end 24 hours after arrival (proposed default); its clock
then starts from the arrival time. Each entry made with a pass is its own visit and counts against the
pass's `max_entries`.

**Historical** (archive decision states, kept for reference only; superseded by the diagram above):

```text
Presented -> PreApproved | DeliveryFastTrack | ANPRMatch | ManualReview
PreApproved, DeliveryFastTrack, ANPRMatch -> Admitted
ManualReview -> Admitted (guard override, logged) | Denied
```

### 4.3 PR #32 sync protocol (GATE-14)

This is what draft PR #32 builds (`POST/GET /api/v1/gate/sync`). Routes and rules come from its
`docs/api/gate.md`.

```mermaid
sequenceDiagram
    participant T as Gate tablet
    participant API as Gate API
    participant DB as PostgreSQL with RLS
    participant R as Current occupants
    T->>API: GET /api/v1/gate/units?after=lastUnitId
    API-->>T: up to 100 units, each with routingVersion
    Note over T: guard records a check-in, possibly offline<br/>operationId is deviceId plus a counter, with an HLC
    T->>API: POST /api/v1/gate/sync with deviceId, deviceKey, 1 to 100 operations
    alt first push from this device
        API->>DB: bind deviceId to the hash of deviceKey
    else later push
        API->>DB: compare key hash
        Note over API: wrong key denies the whole push
    end
    loop each operation
        API->>DB: store new operation, exact replay adds nothing
        Note over API,DB: reject changed replay, wrong device prefix,<br/>unknown or stale unit, HLC over 5 min ahead
    end
    API->>DB: record recipients from current occupancy
    API-->>T: accepted and rejected arrays of operation IDs
    opt check-in rejected for a stale routingVersion
        T->>API: refresh the unit directory
        Note over T: guard reviews and confirms the visitor<br/>is expected by the current occupants
        T->>API: POST /api/v1/gate/sync with a replacement, retryOf = original ID
    end
    R->>API: PUT /api/v1/gate/visits/visitId/decision
    API->>DB: unique index keeps the first decision
    API-->>R: same decision again returns it, a reversal returns 409
    T->>API: GET /api/v1/gate/sync?after=cursor
    API-->>T: next 100 operations in cursor order
```

### 4.4 Two gates scan the same pass offline (GATE-04, GATE-07)

Planned (SOC-123). Ordering by HLC, then device ID, is proposed here; SOC-123 confirms it.

```mermaid
sequenceDiagram
    participant A as Tablet at entry point A
    participant B as Tablet at entry point B
    participant API as Gate API
    participant C as Committee review queue
    Note over A,B: both offline, both cached pass P with max_entries = 1
    A->>A: verify P signature with the society key, admit
    B->>B: verify P signature with the society key, admit
    Note over A,B: connectivity returns
    A->>API: POST /api/v1/gate/sync with the entry for P
    API->>API: entries_used 0 to 1, entry counts
    B->>API: POST /api/v1/gate/sync with the entry for P
    API->>API: order both entries by HLC, the later one exceeds max_entries
    API-->>B: entry stored and flagged OVER_LIMIT
    API->>C: review item for P showing both scans
    Note over API,C: the losing scan is kept and flagged, never dropped
```

## 5. APIs

Full conventions in [`../04-api-specification.md`](../04-api-specification.md). Gate endpoints are
sync/reporting only — check-in decisions are local.

> **Superseded.** Resident decisions go through the API (GATE-03). PR #32's routes and the planned
> routes are listed in [Review deltas](#review-deltas-nobrokerhood-comparison-2026-12). The table
> below is historical.

| Method | Path | Purpose | Roles |
|---|---|---|---|
| POST | `/api/v1/gate/sync` | Push pending CRDT SyncOps (batch) | Gate device |
| GET | `/api/v1/gate/sync/since/{clock}` | Pull cloud-side pass/config deltas | Gate device |
| POST | `/api/v1/visitor-passes` | Resident pre-approves a visitor (issues QR) | Resident, Tenant |
| GET | `/api/v1/gate/visits` | Visit log (reporting) | Secretary, Committee |
| PUT | `/api/v1/gate/devices/{id}/locale` | Set tablet language (1 of 8) | Secretary |

## 6. Events

From the [topic catalogue](../01-architecture.md#5-event-driven-topology):

**Produces:** `gate.visit.logged` (→ M5 purge scheduler + Notification), `audit.action.recorded`
(overrides, config changes).
**Consumes:** resident pass issuance (to push to device pull-sync); no hot-path consumption.

## 7. Acceptance criteria

- **FR-4.1 / zero loss** — *Given* a 6-hour wifi blackout with N check-ins, *When* connectivity
  returns, *Then* all N `VisitEvent`s merge to the cloud with no loss and no duplicates, and the merge
  is order-independent (deterministic CRDT outcome).
- **Hot path** — *Given* a visitor QR, *When* scanned offline, *Then* an allow/deny decision is
  rendered locally in < 1.5 s without any network call.
- **FR-4.2 / 8 languages** — *Given* a tablet set to any of the 8 supported Indian languages, *When*
  check-in runs, *Then* all prompts (visual + audio) render in that language.
- **FR-4.3** — *Given* a pre-approved QR within its validity window, *Then* fast-track admit; *Given*
  an expired/invalid QR, *Then* route to manual review (never silent admit).
- **PII TTL** — *Given* a logged visit, *Then* its photo + phone carry a 30-day TTL so M5 can purge
  (see [M5](module-5-privacy-shield.md)).

## 8. Edge cases & failure modes

- **Clock skew across devices:** Lamport/logical clocks, not wall-clock, drive CRDT ordering.
- **Duplicate QR scan / double-tap:** idempotent SyncOp ids; one VisitEvent.
- **ANPR misread:** low-confidence plate falls to manual review, never auto-deny a resident.
- **Device lost/wiped mid-blackout:** unsynced WAL is the risk window; mitigations (periodic local
  snapshot, device enrolment) in [dd-02](../deep-dives/dd-02-offline-gate-crdt.md).
- **Tenant/society boundary at shared gates:** each device is bound to one `siteId`/tenant.
- **Battery/offline for days:** sync batches are bounded and resumable; backpressure on reconnect.

## 9. Dependencies

- **Internal:** M5 (consumes `gate.visit.logged`, owns purge + masking of the gate directory),
  Notification (resident "visitor at gate" push), Audit (overrides), IAM (device enrolment).
- **External:** ANPR camera / gate hardware, FCM/APNs for resident push, on-device TTS/ASR for the
  audio UI.

## 10. Open questions

- CRDT type selection and merge guarantees — finalized in [dd-02](../deep-dives/dd-02-offline-gate-crdt.md)?
- Which 8 languages ship in v1, and is audio on-device or cached cloud TTS?
- Delivery-partner identity source (platform QR vs OTP vs face) and its PII implications under M5.
- Offline duration SLO beyond the 6-hour BRD floor — cap on unsynced backlog per device.
