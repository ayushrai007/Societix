# Workers API

SOC-125 records the people who work in a society without being members: society staff, household
help and vendor staff. A worker is assigned to the units they serve, carries a gate passcode, and
is let in at the gate without anyone being asked. Review item: GATE-05.

**This is the backend only.** The gate tablet has no passcode screen, worker visits do not reach
the tablet sync feed, and a passcode cannot be accepted offline. That work is SOC-128, and GATE-05
is complete only when it is done. See [Not built yet](#not-built-yet).

## Rules

- **Residents add their own help; the committee approves.** A resident adds household help for a
  unit they live in, and the worker waits as `PENDING_APPROVAL`. The committee adds any kind of
  worker, active at once.
- **Assignments are per unit and dated.** Residents can add only household help they already employ
  to another unit they live in. Only the committee can assign society staff, vendor staff or another
  household's worker. Removing one leaves other assignments alone; nothing is deleted.
- **A passcode entry admits and informs.** It creates one admitted `DAILY_HELP` visit for each unit
  the worker is assigned to today, and tells those residents the worker has arrived. It never asks
  for approval.
- **Attendance comes from the gate.** It is the list of a worker's entries and exits. There is no
  attendance table, and no photo, fingerprint or other biometric field (DNC-08).
- **Phone numbers are encrypted and stay in their society.** A person who works in two societies is
  two separate worker records, each visible only inside its own society. Every reader sees only the
  last four digits; the Secretary reads the full number through a reveal that is recorded.
- **Wrong passcodes are limited** for the guard, the tablet and the society.
- **A missed checkout expires.** An entry with no recorded exit closes after 24 hours as expired,
  not as exited, so the worker's next arrival is recorded.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's worker answers `404`.

## Who sees what

| Caller | Workers they see | Phone number |
|---|---|---|
| `SECRETARY` | All | Last four digits; the full number through [a recorded reveal](#reveal-a-phone-number) |
| Other committee (`TREASURER`, `COMMITTEE_MEMBER`) | All | Last four digits |
| `AUDITOR` | All | Last four digits |
| Resident (`OWNER`, `TENANT`) | Those assigned today to a unit they live in, with only those assignments | Last four digits |
| `GUARD` | Only the name and kind, in the answer to a passcode entry | None |

Names, phone numbers and passcodes are never logged. The arrival notice names nobody: "Your
household help has arrived at the gate and been let in."

## Worker states

```mermaid
stateDiagram-v2
    [*] --> PENDING_APPROVAL: resident adds help
    [*] --> ACTIVE: committee adds a worker
    PENDING_APPROVAL --> ACTIVE: committee approves
    PENDING_APPROVAL --> REJECTED: committee rejects
    ACTIVE --> INACTIVE: committee deactivates
    REJECTED --> [*]
    INACTIVE --> [*]
```

Rejecting or deactivating a worker ends all their assignments; deactivating also ends their
passcode. To bring someone back, add them again.

## Endpoints

Errors use `application/problem+json`. "Committee" is `SECRETARY`, `TREASURER` or
`COMMITTEE_MEMBER`; "resident" is `OWNER` or `TENANT`.

| Method | Path | Who | Result |
|---|---|---|---|
| `POST` | `/api/v1/workers` | Resident, committee | `201` and the worker. Needs `Idempotency-Key` |
| `GET` | `/api/v1/workers` | Committee, Auditor | `{items}`: every worker |
| `GET` | `/api/v1/workers/{workerId}` | Committee, Auditor, or a resident the worker is assigned to | One worker |
| `GET` | `/api/v1/me/workers` | Resident, committee | `{items}`: workers assigned today to the caller's units |
| `POST` | `/api/v1/workers/{workerId}/phone-reveal` | Secretary | `{workerId, phoneNumber}`, recorded in the access log |
| `POST` | `/api/v1/workers/{workerId}/decision` | Committee | The worker, approved or rejected |
| `POST` | `/api/v1/workers/{workerId}/deactivate` | Committee | The worker, now `INACTIVE` |
| `POST` | `/api/v1/workers/{workerId}/assignments` | Resident (own unit), committee | `200` and the assignment |
| `DELETE` | `/api/v1/workers/{workerId}/assignments/{assignmentId}` | Resident (own unit), committee | `204` |
| `POST` | `/api/v1/workers/{workerId}/passcode` | Committee | A new passcode, shown once |
| `GET` | `/api/v1/workers/{workerId}/entries?from&to&limit&cursor` | Committee, Auditor | {items, nextCursor}: newest first |
| `PUT` | `/api/v1/gate/worker-entries/{entryId}` | Guard | The entry and the visits it created |
| `POST` | `/api/v1/gate/worker-entries/{entryId}/exit` | Guard | The entry with its exit time |

### Add a worker

```json
{ "kind": "DAILY_HELP", "displayName": "Sunita", "phone": "+919876543210", "unitId": "…" }
```

- `kind` is `SOCIETY_STAFF`, `DAILY_HELP` or `VENDOR_STAFF`.
- A resident may add only `DAILY_HELP`, and must give a `unitId` they live in. The assignment
  records them as the employer.
- The committee may leave `unitId` out, for example for a gardener.
- `phone` is optional. It must be an Indian mobile number in the form `+91` and ten digits.
- No worker response carries the full number, only `phoneLast4`.
- Two residents who employ the same person each add them, which creates two workers. Workers are
  not matched by phone number. The committee can assign any worker to a unit; a resident can only
  add another unit assignment for household help whose existing assignment names them as employer.

### Reveal a phone number

`POST /api/v1/workers/{workerId}/phone-reveal` with `{ "purpose": "Calling about a missed shift" }`
answers `{ "workerId": "…", "phoneNumber": "+919876543210" }`. Only the Secretary may call it, as
for a member's number. The purpose is required, up to 200 characters. Each call writes a
`PHONE_REVEAL` row to the [access log](access-log.md) with subject type `worker`, in the same
transaction, so a reveal that cannot be recorded fails. A worker with no number answers `404`.

### Decide

`{ "decision": "APPROVED" }` or `{ "decision": "REJECTED" }`. Repeating the same decision changes
nothing; the opposite decision answers `409`.

### Assign and remove

`POST .../assignments` with `{ "unitId": "…" }` assigns the worker from today. If the assignment
already holds, it is returned unchanged. `DELETE` ends it today, and repeating it changes nothing.
A resident may add an assignment only for DAILY_HELP they already employ and a unit they live in.
The committee may assign any active or pending worker. A resident may remove an assignment only for
a unit they live in. After removal, the worker and unit can be assigned again from the next day.

### Passcode

`POST .../passcode` answers `{ "workerId", "passcode", "validUntil" }` with a six-digit passcode
valid for one year. It is shown only in this answer and cannot be read back. Calling it again
issues a new passcode and the old one stops working. Only an active worker can have one.

The passcode is stored as an HMAC under `SOCIETIX_GATE_PASSCODE_KEY`, salted with the society, so
it cannot be recovered from the database and means nothing in another society.

### Passcode entry at the gate

`PUT /api/v1/gate/worker-entries/{entryId}` with a new id the tablet chooses for each scan:

```json
{ "deviceId": "…", "deviceKey": "…64 hex…", "passcode": "482913" }
```

```json
{
  "entry": { "id": "…", "workerId": "…", "entryPointId": "…", "arrivedAt": "2026-12-25T03:10:00Z", "exitedAt": null, "expiredAt": null },
  "kind": "DAILY_HELP",
  "displayName": "Sunita",
  "visits": [ { "visitId": "…", "unitId": "…", "unitLabel": "B-1204" } ]
}
```

- Each visit is `ADMITTED` with entry mode `STAFF_PASSCODE` and category `DAILY_HELP`. Residents see
  it in `GET /api/v1/me/visits`.
- A worker who is already inside gets their open entry back, so `entry.id` can differ from the
  `entryId` sent.
- **Retries.** The outcome of every accepted request is kept under its `entryId`. Repeating the
  request returns the entry it was first answered with, even after that entry closed, so a retry
  never becomes a second arrival or a second notice. An `entryId` is bound to its first passcode
  and tablet: reusing it with another passcode or from another tablet answers `409`.
- A wrong, replaced, expired or withdrawn passcode answers `404`, with one message for all of them.
- **Deactivation and a new passcode take effect at once.** An entry waits for either one that is
  under way, checks the passcode again and admits in the same transaction.
- Household help with no unit assignment today answers `409`. Society and vendor staff enter with
  no visit: the entry alone records their attendance.
- The device is checked as for a visitor sync, and the entry is recorded at that device's entry
  point.

`POST .../exit` records the worker leaving and moves that entry's admitted visits to `EXITED`.
Repeating it changes nothing.

### Limit on wrong passcodes

A passcode has six digits, so wrong ones are limited. Failed attempts are counted in Redis over a
15-minute window, and the check runs before any gate work starts.

| Counted for | Default limit | Setting |
|---|---|---|
| The signed-in guard | 5 | `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_GUARD` |
| The tablet (`deviceId`) | 10 | `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_DEVICE` |
| The society | 50 | `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_SOCIETY` |

- A failed attempt is a wrong passcode, a different passcode under an `entryId` already used, or a
  wrong device key. Correct entries and their retries use up nothing.
- At a limit, every passcode entry it covers answers `429` (`SOC-429-RATE-LIMITED`) with a
  `Retry-After` header, the right passcode included, until the window ends.
- At the society limit nobody in the society enters by passcode until the window ends. A guard at
  their own limit stops counting towards it.
- If Redis cannot be reached, passcode entry answers `503` and no passcode is checked.

### Entries list

GET /api/v1/workers/{workerId}/entries accepts optional from and to instants and the shared
limit and opaque cursor parameters. The response is {items, nextCursor}; nextCursor is null on
the last page. An invalid cursor answers 400 SOC-400-VALIDATION.

### Missed checkout

An entry with no exit recorded within 24 hours is closed as expired: `expiredAt` is set and
`exitedAt` stays empty, because nobody saw the worker leave. Its admitted visits become `EXPIRED`.
This happens in the gate maintenance job and before a worker exit or next passcode entry, so a late
checkout cannot be recorded as a physical exit and the next arrival gets its own entry, visits and
notices. An expired entry cannot be given an exit afterwards; `POST .../exit` on it answers `409`. Attendance shows three cases: a recorded
exit, an expiry, or still inside.

## Not built yet

- **The tablet side (SOC-128).** The server checks passcodes online. Worker check-in, exit and
  expiry stay outside the tablet sync feed until the tablet can handle all three. Use the worker
  entry endpoint for checkout. The generic visitor exit endpoint cannot close a worker visit.
- **Attendance reports** (GATE-06, parked). The entries endpoint is the raw record.
- **Worker photo and ID verification.** The starting design had a photo reference; it is left out
  until the rule for ID outcomes is decided.
- **Editing a worker's name or phone number.**
