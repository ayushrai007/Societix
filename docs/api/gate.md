# Gate API

Gate routes use a verified society-scoped Firebase bearer token. A device is bound to one society
and one entry point. Residents decide only for their original, still-active occupancy; the first
eligible decision wins. A locally saved check-in never grants entry while the device is offline.

## Routes

| Method and route | Caller | Request and result |
| --- | --- | --- |
| GET `/api/v1/gate/units?cursor` | Guard | `{items, nextCursor}` with up to 100 active, occupied units in UUID order. Each carries its label, `wing`, floor and `routingVersion`, without resident identities. `wing` is the unit's block name, or the legacy free-text wing for a unit without a block, so flat 101 in Tower A and flat 101 in Tower B show as different units. Pass `nextCursor` back until it is `null`. |
| GET / POST `/api/v1/gate/entry-points` | Read: guard or Secretary. Create: Secretary | `{items, nextCursor: null}`, or create a named `PEDESTRIAN`, `VEHICLE` or `SERVICE` entry point. The first unconfigured device may use the default Main gate. |
| POST `/api/v1/gate/shifts` | Guard | Start or resume a shift using `deviceId`, `deviceKey` and optional `entryPointId`. An incoming guard needs fresh sign-in; their shift ends the previous open shift on that tablet. |
| POST `/api/v1/gate/shifts/{id}/end` | Guard who owns the shift | End the shift. A retry returns the original end time. |
| POST `/api/v1/gate/sync` | Guard | Push 1–100 operations with `deviceId` and `deviceKey`. Returns `accepted` and `rejected` operation IDs. |
| GET `/api/v1/gate/sync?after={cursor}` | Guard | Up to 100 operations in cursor order. Start with `0`, then use the last cursor as a decimal string. |
| GET `/api/v1/me/visits?state&cursor` | Resident | `{items, nextCursor}` for the caller's active, snapshotted occupancy. The resident desk requests `state=AWAITING_HOST`. |
| GET `/api/v1/gate/visits?unitId&state&from&to&cursor&overstaying` | Secretary, Treasurer, committee or Auditor | `{items, nextCursor}` for the verified society. Date filters are UTC instants with an inclusive lower and exclusive upper bound. |
| PUT `/api/v1/gate/visits/{id}/decision` | Addressed resident | `{"decision":"APPROVED"}` or `{"decision":"DENIED"}`. A matching replay returns the existing decision. |
| POST `/api/v1/gate/visits/{id}/exit` | Guard | Records exit for an admitted visit, or returns its existing exit on replay. |
| GET `/api/v1/gate/retention` | Guard | Fetch the latest retention window before uploading queued check-ins. |
| PUT `/api/v1/gate/policy` | Secretary | Set a timeout in seconds, timeout action, duty member if needed, delivery default, time zone, optional quiet window and retention days. |
| PUT `/api/v1/gate/visits/{id}/fallback` | Guard or the designated committee member | Decide a timed-out visit when the configured policy permits it. Supply `decision` and a `reasonCode`. |
| PUT `/api/v1/me/delivery-preference` | Occupant of the unit | Set `unitId`, `mode` (`ASK`, `LEAVE_AT_GATE`, `ALLOW_TO_DOOR`) and optional `validUntil`. |
| PUT `/api/v1/gate/parcels/{id}` | Guard | Log a separate parcel receipt with `unitId` and `carrier`. Use a stable UUID on retry. |
| POST `/api/v1/gate/parcels/{id}/collect` | Occupant of the unit | Record collection by the caller, returning the original collection time on replay. |

A check-in carries `visitId`, `unitId`, `capturedBy`, the cached 64-character `routingVersion`,
`visitorName` (at most 120 characters), and `category`. Categories are `GUEST`, `DELIVERY`, `CAB`,
`SERVICE_PROVIDER`, `DAILY_HELP`, `STAFF`, `CONTRACTOR` and `OTHER`. Older clients default to
`GUEST`. The operation ID is the device UUID, colon, and a 12-digit counter. HLC consists of
13-digit epoch milliseconds, a colon, and a 12-digit logical counter. The server records the
authenticated uploading guard separately from the guard that captured the check-in.

Exact replays add nothing. Changed replays, wrong device prefixes, invalid units, stale routing
versions and named captures more than five minutes ahead of the server are rejected individually.
A guard-confirmed retry refreshes the directory, preserves the visit ID and capturing guard,
and includes the original operation ID in `retryOf`. An invalid device credential denies the
batch. Keep the device key in secure storage and send it over HTTPS.

## Gate decisions

A walk-in creates a visit at its device's entry point. The first eligible resident decision
moves the visit to `ADMITTED` or `DENIED`. Guard fallback admission records `GUARD_OVERRIDE`
and the reason. The visit schema also supports `PRE_APPROVED_PASS`, `STAFF_PASSCODE` and
`VEHICLE_TAG` for their respective tickets. It does not accept a claim of local admission in a
walk-in sync request.

The Secretary configures `approvalTimeoutSeconds`, `onTimeout`, `dutyMembershipId`,
`deliveryDefault`, `quietStart`, `quietEnd`, `timeZone` and `retentionDays`.
An unanswered approval becomes `TIMED_OUT`. `DENY` records a policy denial,
`ESCALATE_TO_COMMITTEE_ON_DUTY` notifies the named approved committee member, and
`GUARD_DECIDES_WITH_REASON` enables the guard's explicit fallback. Quiet hours use the same
fallback immediately without prompting residents. With no policy configured, there is no
implicit admission or fallback. Unfinished walk-ins close after 24 hours. Delivery entry without
a prompt requires a current explicit `ALLOW_TO_DOOR` preference. A parcel left at the gate is
recorded separately from visitor admission.

```mermaid
stateDiagram-v2
    [*] --> ARRIVED: walk-in
    INVITED --> ARRIVED: pass scan in SOC-123
    INVITED --> EXPIRED: invitation window ends
    INVITED --> REVOKED: pass revoked in SOC-123
    ARRIVED --> AWAITING_HOST: request occupant decision
    ARRIVED --> ADMITTED: explicit delivery preference
    ARRIVED --> DENIED: leave delivery at gate
    AWAITING_HOST --> ADMITTED: first approval
    AWAITING_HOST --> DENIED: first denial
    AWAITING_HOST --> TIMED_OUT: timeout or quiet hours
    TIMED_OUT --> ADMITTED: explicit fallback approval
    TIMED_OUT --> DENIED: explicit or policy denial
    AWAITING_HOST --> EXPIRED: no end after 24 hours
    TIMED_OUT --> EXPIRED: no end after 24 hours
    ADMITTED --> EXITED: guard records exit
    ADMITTED --> EXPIRED: no recorded exit after 24 hours
```

`INVITED`, pass links and revocation are reserved for SOC-123, and staff-passcode issuance stays
with SOC-125. The physical-tablet run is required before deployment to a real society.

## Visitor data retention

| Data | Rule |
| --- | --- |
| Visitor names on the server and encrypted tablet | Blank after the society's retention window, up to 30 days after recorded exit, denial, expiry or revocation. If no end was recorded within 24 hours, count from arrival. A pull filters expired names even before maintenance runs. |
| Waiting check-ins that expire offline | Keep the operation and upload with `personalDataExpired: true`, omitting the name. Keep the visit/unit/device identity, HLC, category and original attribution. |
| Rejected check-ins that expire offline | Keep the original and queue a redacted replacement once. No host approval is requested. |
| Unit, timings, category, entry point, actor and operation IDs | Kept as operational history. |

A redacted check-in still needs a unit in the verified society. Stale routing and a future HLC
do not block retention-only history. A named check-in older than the retention window is
accepted as redacted history. The server acknowledges a redacted replay without duplicating the row.
If the server retention deadline has passed, the replay clears the stored name. An early redacted
replay leaves the server deadline in effect. PostgreSQL allows only clearing a stored name at the
deadline and sets the erasure timestamp. Later replays and pulls cannot restore a cleared name.
Retention can be shortened. The tablet uses its device clock and last observed server time. The
server audits deletion runs and counts early redacted check-ins without visitor identifiers.

Phone, photo, vehicle number and free-text notes are outside this check-in contract. Legal holds
and restore-time replay of deletion records remain part of SOC-141.

## Sync and conflict handling

```mermaid
sequenceDiagram
    participant T as Tablet
    participant G as Gate API
    participant D as PostgreSQL
    participant H as Occupants
    T->>G: Start shift and bind device to entry point
    T->>G: Pull flat directory pages and routing versions
    Note over T: Save operations offline with device counter and HLC
    T->>G: Push pending operations with the device key
    G->>D: Verify binding and compare operation IDs and routing versions
    G-->>T: Accepted and rejected IDs
    opt Live first check-in
        G->>H: Transactional outbox requests occupant decision
        H->>G: Submit first decision
    end
    opt Stale routing
        T->>G: Refresh directory and send a confirmed linked replacement
    end
    T->>G: Pull cursor-ordered operations
    G-->>T: Return next page without expired names
```

The conflict below is the SOC-123 pass scenario. The design retains both scans for review, even
though only one counts against the pass allowance.

```mermaid
sequenceDiagram
    participant A as Entry point A
    participant B as Entry point B
    participant G as Gate API
    participant C as Committee
    A->>A: Cache one-use pass and scan while offline
    B->>B: Scan the same pass while offline
    A->>G: Sync the first observed scan
    B->>G: Sync the other scan
    G->>G: Reconcile by observed HLC and device identity
    G-->>C: Keep both scans and flag the excess entry
```
