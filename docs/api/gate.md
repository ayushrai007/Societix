# Gate API

All routes use a society-scoped Firebase bearer token. This draft routes a visit to an approved
resident identity and is blocked for approval until SOC-14 provides flat routing.

| Method and route | Caller | Request and result |
| --- | --- | --- |
| POST `/api/v1/gate/sync` | Guard | Send `deviceId`, `deviceKey`, and 1–100 `operations`. The result contains `accepted` and `rejected` arrays of operation IDs. |
| GET `/api/v1/gate/sync?after=0` | Guard | Get up to 100 operations sorted by cursor. Pass the last cursor of the previous page, as a decimal string, to continue. |
| GET `/api/v1/gate/visits` | Resident | Get up to 100 pending visits addressed to the authenticated resident. |
| PUT `/api/v1/gate/visits/{visitId}/decision` | Addressed resident | Send `{"decision":"APPROVED"}` or `{"decision":"DENIED"}`. The result is the decision operation. Repeating the same decision succeeds. |

A check-in supplies UUIDs `visitId`, `residentId` and `capturedBy`, a `visitorName` of at most
120 characters, an `operationId` formed by the device UUID and a colon plus a 12-digit
counter, and an `hlc` formatted as 13-digit epoch milliseconds, a colon, and a 12-digit logical
counter. Each tablet generates a 32-byte random `deviceKey` encoded as lowercase hex. The first
authenticated push binds the device ID to the key hash. Later pushes require the same key.
Keep the key in device storage and send it only over HTTPS. The server records the authenticated
uploading guard and receipt time independently of the device's asserted capturing guard and HLC.

Exact replays are accepted without another event. Changed replays, wrong operation prefixes,
unknown resident targets and new check-ins more than five minutes ahead of server time are
rejected individually. Malformed request bodies fail validation before dispatch. An invalid
device credential denies the whole push. The app retains rejected local records for inspection.

Responses use `cursor`, `operationId`, `visitId`, `residentId`, `kind`, `visitorName` and `hlc`.
Decision operations have null `visitorName` and `hlc`. A missing or unaddressed visit returns
404 `SOC-404-GATE-VISIT`. An attempt to reverse a decision returns 409 `SOC-409-GATE-DECISION`.
Both decision errors use `application/problem+json`.
