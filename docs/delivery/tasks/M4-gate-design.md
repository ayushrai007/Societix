# M4 — Gate design (active)

**Status:** active design. It was moved here, unchanged in meaning, from the [archived M4 spec](../../archive/modules/module-4-gate-infra.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed this design. Item ids such as GATE-03 point to
the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
The current gate code is PR #32 (`V18__create_gate_operations.sql`, `docs/api/gate.md`).
Where this page and the [archived M4 spec](../../archive/modules/module-4-gate-infra.md) disagree, this page wins.

**Superseded in the archived spec** (section numbers refer to it):

| Archive text | Status | Replaced by |
|---|---|---|
| §1 "Hot-path rule": check-in decisions are edge-local | Superseded | GATE-03: resident approval needs the network. Only pre-approved passes and staff passcodes decide locally. |
| §3 class diagram (`VisitorPass.kind`, `VisitEvent`, `SyncOp`, `GateDevice.siteId`) | Historical | GATE-01, GATE-02, GATE-04, GATE-07 below |
| §4.1 offline sync sequence (CRDT SyncOps, Lamport clock) | Historical | [PR #32 sync protocol](#pr-32-sync-protocol-gate-14): its push/pull protocol (operation IDs, HLC, cursor) |
| §4.2 decision state diagram | Replaced | [Visit lifecycle](#visit-lifecycle-gate-01-gate-03-gate-14) (GATE-14) |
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
  `REVOKED`, `EXITED`. See the
  [visit lifecycle](#visit-lifecycle-gate-01-gate-03-gate-14).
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
  never silently dropped. See
  [two gates, one pass](#two-gates-scan-the-same-pass-offline-gate-04-gate-07).

### GATE-07 · Entry points and guard shifts

Planned (SOC-120): `entry_point(tenant_id, id, name, kind ∈ {PEDESTRIAN, VEHICLE, SERVICE})`, with
`entry_point_id` on `gate_device` and `gate_visit`. Add `guard_shift(tenant_id, id, device_id,
guard_membership_id, started_at, ended_at)`. A shift handover on a shared tablet requires the
incoming guard to re-authenticate. Named entrances are needed to reproduce the
[two-gate case](#two-gates-scan-the-same-pass-offline-gate-04-gate-07).

### GATE-10 · What the 30-day deletion keeps

Built (PR #32 and SOC-141). The clock starts when the visit ends (exit, denial, expiry or revocation). If no
end is recorded within 24 hours of arrival, the daily job closes the visit and the clock starts from the
arrival time. So personal data is deleted at most 30 days after arrival when no end is recorded. The 24
hours is **Proposed**: a default the team can change.

| Data | Rule |
|---|---|
| Visitor name (incl. PR #32 `gate_operation.visitor_name`), phone, photo, vehicle number, free-text notes | Deleted at visit end + 30 days, or arrival + 30 days when no end is recorded |
| Visitor name in the gate tablet's encrypted SQLite operation log (PR #32), including check-ins pulled from other devices | Deleted or blanked on the tablet by the same window, even offline (device clock and last server time). A pull never resends personal fields past the window, so a reconnect cannot restore them |
| A check-in still waiting for its first accepted upload when its window passes | Personal fields removed on the tablet; the operation is kept and uploaded without them, then kept as non-personal history. See [check-ins that expire before their first upload](#check-ins-that-expire-before-their-first-upload-gate-10) |
| `unit_id`, category, entry point, times, decision actor, device event IDs | Kept as non-personal operational history |

- A society may choose a shorter window, never a longer one (DNC-12).
- A recorded legal hold for an incident can pause deletion for named visits only.
- Every purge run is recorded in the SOC-40 audit chain.
- A database restore must replay purge records before it goes live. Built as a purge at startup,
  before the web server starts (SOC-141, decided 2026-12-23).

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

The three diagrams at the end of this page show the visit lifecycle, PR #32's sync protocol and a
two-gate conflict. These should move to `docs/api/gate.md` so they ship with the code.

### Related and parked items

- PRK-01 vehicle register and PRK-02 parking areas, slots and allotments: Built (SOC-126, SOC-127;
  see the [vehicle register](../../api/vehicles.md) and [parking](../../api/parking.md) pages).
- GATE-05 workers (society staff and household help with assignments and passcodes): Built (SOC-125;
  see the [workers page](../../api/workers.md)). The passcode is checked online; deciding it on an
  offline tablet is not built.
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

## Diagrams

### Visit lifecycle (GATE-01, GATE-03, GATE-14)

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
    ADMITTED --> EXITED: guard records exit
    ADMITTED --> EXPIRED: no recorded exit after 24 hours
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

### Check-ins that expire before their first upload (GATE-10)

**Proposed** (SOC-121 and SOC-141; added 2026-12-20 from the PR #42 review). An outage can outlast the
retention window while check-ins are still waiting to upload. Deleting them loses the check-ins, and
blanking `visitorName` makes PR #32's push reject the whole batch, because each name must be non-blank.

On the tablet:

- A `WAITING` operation past the window keeps its row. Its personal fields are removed, it is marked
  `personal_data_expired`, and it stays queued with its operation ID, HLC, visit, unit, routing version
  and guard. It is never deleted before the server accepts it.
- A `REJECTED` operation past the window loses its personal fields too. If it was rejected only for a
  stale routing version, the tablet sends it again as a redacted replacement (`retryOf` set) without
  asking the guard, because the visit is over and nobody can be asked to approve it.
- A `SYNCED` or pulled operation past the window may be deleted whole or kept without personal fields.

In the push (`POST /api/v1/gate/sync`):

- A redacted check-in carries `personalDataExpired: true` and no `visitorName` or other personal field.
  `visitorName` stays required when the flag is absent.
- The server stores it as non-personal history: no approval request to the current occupants, no
  notification, and no rejection for a stale routing version. The unit must still belong to the society.
- A redacted check-in is accepted whatever its HLC says, because the name cannot be recovered; the server
  counts check-ins redacted while still inside the window, so a wrong tablet clock shows up.
- A named check-in whose HLC is already past the window is stored without its personal fields.
- A redacted replay of an operation already accepted with its name is the same operation: the push
  answers `accepted`, adds nothing and restores nothing. Only the personal fields may differ.
- A pull returns the operation with no personal fields.
- PR #32's V18 check constraint requires `visitor_name` on every `CHECK_IN`. That blocks both the redacted
  form and SOC-141's purge of the column, so the constraint must allow a null name once the row records
  when its personal data expired or was purged. Change it inside the unmerged V18.

Test: with the network disabled, record check-in A, advance the tablet and test-server clocks together past
A's window (or seed A with an HLC already older than the window), record check-in B, then reconnect. A and B
are each accepted exactly once, A has no name on the server or the tablet, B keeps its name and its approval
request, and a later pull does not restore A's name. Moving only the tablet clock would make B more than five
minutes ahead of the server, which PR #32 rejects. A separate clock-skew case checks that a named check-in
more than five minutes ahead is still rejected.

### PR #32 sync protocol (GATE-14)

This is what PR #32 builds (`POST/GET /api/v1/gate/sync`). Routes and rules come from its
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

### Two gates scan the same pass offline (GATE-04, GATE-07)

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
