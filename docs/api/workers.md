# Workers API

SOC-125 records the people who work in a society without being members: society staff, household
help and vendor staff. A worker is assigned to the units they serve, carries a gate passcode, and
is let in at the gate without anyone being asked. Review item: GATE-05.

## Rules

- **Residents add their own help; the committee approves.** A resident adds household help for a
  unit they live in, and the worker waits as `PENDING_APPROVAL`. The committee adds any kind of
  worker, active at once.
- **Assignments are per unit and dated.** Removing one leaves the worker's other assignments alone.
  Nothing is deleted: an assignment is ended, and a worker is made inactive.
- **A passcode entry admits and informs.** It creates one admitted `DAILY_HELP` visit for each unit
  the worker is assigned to today, and tells those residents the worker has arrived. It never asks
  for approval.
- **Attendance comes from the gate.** It is the list of a worker's entries and exits. There is no
  attendance table, and no photo, fingerprint or other biometric field (DNC-08).
- **Phone numbers are encrypted and stay in their society.** A person who works in two societies is
  two separate worker records, each visible only inside its own society.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's worker answers `404`.

## Who sees what

| Caller | Workers they see | Phone number |
|---|---|---|
| Committee (`SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`) | All | Full |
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
| `POST` | `/api/v1/workers/{workerId}/decision` | Committee | The worker, approved or rejected |
| `POST` | `/api/v1/workers/{workerId}/deactivate` | Committee | The worker, now `INACTIVE` |
| `POST` | `/api/v1/workers/{workerId}/assignments` | Resident (own unit), committee | `200` and the assignment |
| `DELETE` | `/api/v1/workers/{workerId}/assignments/{assignmentId}` | Resident (own unit), committee | `204` |
| `POST` | `/api/v1/workers/{workerId}/passcode` | Committee | A new passcode, shown once |
| `GET` | `/api/v1/workers/{workerId}/entries?from&to` | Committee, Auditor | `{items}`: up to 500 entries, newest first |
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
- The response never carries the full number, because it is kept for replay under the
  `Idempotency-Key`. Read it with `GET /api/v1/workers/{workerId}` as the committee.
- Two residents who employ the same person each add them, which creates two workers. The committee
  can instead assign the first worker to the second unit. Workers are not matched by phone number.

### Decide

`{ "decision": "APPROVED" }` or `{ "decision": "REJECTED" }`. Repeating the same decision changes
nothing; the opposite decision answers `409`.

### Assign and remove

`POST .../assignments` with `{ "unitId": "…" }` assigns the worker from today. If the assignment
already holds, it is returned unchanged. `DELETE` ends it today, and repeating it changes nothing.
A resident may assign or remove only for a unit they live in. After an assignment is removed, the
same worker and unit can be assigned again from the next day.

### Passcode

`POST .../passcode` answers `{ "workerId", "passcode", "validUntil" }` with a six-digit passcode
valid for one year. It is shown only in this answer and cannot be read back. Calling it again
issues a new passcode and the old one stops working. Only an active worker can have one.

The passcode is stored as an HMAC under `SOCIETIX_GATE_PASSCODE_KEY`, salted with the society, so
it cannot be recovered from the database and means nothing in another society.

### Passcode entry at the gate

`PUT /api/v1/gate/worker-entries/{entryId}` with an entry id the tablet chooses:

```json
{ "deviceId": "…", "deviceKey": "…64 hex…", "passcode": "482913" }
```

```json
{
  "entry": { "id": "…", "workerId": "…", "entryPointId": "…", "arrivedAt": "2026-12-25T03:10:00Z", "exitedAt": null },
  "kind": "DAILY_HELP",
  "displayName": "Sunita",
  "visits": [ { "visitId": "…", "unitId": "…", "unitLabel": "B-1204" } ]
}
```

- Each visit is `ADMITTED` with entry mode `STAFF_PASSCODE` and category `DAILY_HELP`. Residents see
  it in `GET /api/v1/me/visits`.
- Repeating the request with the same `entryId` returns the same entry. A worker who is already
  inside gets their open entry back, whatever `entryId` is sent.
- A wrong, expired or withdrawn passcode answers `404`, with one message for all three.
- Household help with no unit assignment today answers `409`. Society and vendor staff enter with
  no visit: the entry alone records their attendance.
- The device is checked as for a visitor sync, and the entry is recorded at that device's entry
  point.

`POST .../exit` records the worker leaving and moves that entry's admitted visits to `EXITED`.
Repeating it changes nothing.

## Not built yet

- **Offline passcodes.** The passcode is checked by the server. The gate design lets a tablet decide
  a staff passcode while offline; that needs a tablet change and is not part of this task.
- **A limit on wrong passcodes.** A guard's tablet can try any number of passcodes.
- **Attendance reports** (GATE-06, parked). The entries endpoint is the raw record.
- **Worker photo and ID verification.** The starting design had a photo reference; it is left out
  until the file service (SOC-52) is merged and the rule for ID outcomes is decided.
- **Editing a worker's name or phone number.**
