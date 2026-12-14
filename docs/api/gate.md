# Gate API

All routes use a society-scoped Firebase bearer token. Gate routing uses approved SOC-14
occupancy. A visit belongs to one unit and has one shared decision.

| Method and route | Caller | Request and result |
| --- | --- | --- |
| GET `/api/v1/gate/units?after={unitId}` | Guard | Get up to 100 active, occupied flats ordered by unit UUID. Omit `after` for the first page, then pass the last unit UUID. Each row has `unitId`, `label`, `wing`, `floor` and an opaque `routingVersion`. No resident identities are returned. |
| POST `/api/v1/gate/sync` | Guard | Send `deviceId`, `deviceKey`, and 1–100 `operations`. The result contains `accepted` and `rejected` arrays of operation IDs. |
| GET `/api/v1/gate/sync?after=0` | Guard | Get up to 100 operations sorted by cursor. Pass the last cursor of the previous page as a decimal string. |
| GET `/api/v1/gate/visits` | Resident | Get up to 100 pending visits for which the caller was an approved occupant at acceptance and remains in that occupancy. |
| PUT `/api/v1/gate/visits/{visitId}/decision` | Addressed resident | Send `{"decision":"APPROVED"}` or `{"decision":"DENIED"}`. Repeating the same decision returns the existing operation. |

A check-in supplies UUIDs `visitId`, `unitId` and `capturedBy`, the flat's cached 64-character
hex `routingVersion`, and a `visitorName` of at most 120 characters. A guard-confirmed retry includes `retryOf`, the
original operation ID on the same device, and keeps the visit ID and captured-by guard. It also supplies
`operationId` (device UUID, colon, 12-digit counter) and `hlc` (13-digit epoch milliseconds,
colon, 12-digit logical counter). The server stores the authenticated uploading guard and receipt
time separately from the device's stated guard and HLC.

A tablet generates a 32-byte random `deviceKey` encoded as lowercase hex. The first
authenticated push binds the device ID to the key hash. Later pushes require the same key.
Keep the key in device storage and send it only over HTTPS.

Exact replays are accepted without another event. Changed replays, wrong device prefixes,
unknown or stale flats, and new operations more than five minutes ahead of server time are
rejected individually. When an occupancy changes, its routing version changes. A stale
check-in remains on the tablet for review. **Review and retry** refreshes the directory and asks
the guard to confirm that the visitor is expected by the current occupants. It queues a linked
replacement without requiring the guard to retype the visit. A clock rejection can be retried the
same way after correcting the tablet time. If the flat is no longer available, the original stays visible.
Malformed requests fail validation, and an invalid device credential denies the whole push.

Responses use `cursor`, `operationId`, `visitId`, `unitId`, `kind`, `visitorName` and `hlc`.
Decision operations have null `visitorName` and `hlc`. Missing or unaddressed visits return
404 `SOC-404-GATE-VISIT`. Reversing an existing decision returns 409 `SOC-409-GATE-DECISION`.
Both use `application/problem+json`.
