# Directory and privacy choices

SOC-142 (RES-07). Members choose who sees their phone number. The Secretary's list masks phones, and
a full number is revealed only for a stated purpose, which the [access log](access-log.md) records.
These choices change only what other members see: notifications, WhatsApp and the gate still reach
a resident on their verified number, and their own access is unchanged.

## Privacy choices

| Method | Path | Who | Result |
|---|---|---|---|
| `GET` | `/api/v1/me/privacy` | the member, in the request society | `{"directoryPhone": "HIDDEN", "history": [...]}` |
| `PUT` | `/api/v1/me/privacy` with `{"directoryPhone": "HIDDEN" or "MEMBERS"}` | the member | the choices after the change |

- `directoryPhone` is `HIDDEN` until the member chooses `MEMBERS`.
- Each change is a row in `member_consent_event`, which is never changed or removed (V35); the newest
  row is the choice in force. `history` lists the changes newest first, with their times. Choosing the
  value already in force adds no row.

## Resident directory

`GET /api/v1/directory?text=&limit=50&cursor=` lists the society's approved residents, as
`{items, nextCursor}`:

```json
{"membershipId": "uuid", "displayName": "Asha Rao", "unitLabels": ["B-202"], "roles": ["TENANT"], "phoneNumber": null}
```

- Only an approved resident member may read it; a guard or other member gets `403`.
- `phoneNumber` is present only for a resident who chose `MEMBERS`.
- `displayName` is the name the member gave with their request (SOC-16).
- `unitLabels` lists the units the member lives in or looks after now and the units they own today
  (SOC-17), so an owner who lives elsewhere is listed with their flat. `text` matches any of them.
- Each read writes a `DIRECTORY_SEARCH` row to the access log. The search text is not stored.

## Secretary's member list and phone reveal

- `GET /api/v1/memberships` returns `phoneMasked` (the plus sign and the last four digits) and never the
  full number. It pages with `limit` and `cursor` and filters by `status`, `role`, `unitId` and `text`
  (unit label). `unitLabels`, `unitId` and `text` cover both the units a member lives in and the units
  they own today. See [membership onboarding](membership-onboarding.md).
- `POST /api/v1/memberships/{id}/phone-reveal` with `{"purpose": "Courier at the gate"}` (1 to 200
  characters, `SECRETARY` only) returns `{membershipId, phoneNumber}` and writes a `PHONE_REVEAL` row
  naming the member, the purpose and the Secretary. A member of another society is not found.

## Not built

- **Export with a watermark.** The acceptance criteria ask for a member-data export that needs its own
  permission and carries a watermark naming the requester and the time. It waits for the private file
  service (SOC-52), which exports will be stored through, and for a decision on how the export
  permission is granted.
- **Search by name.** `text` matches unit labels; names arrive with SOC-16 (#54).
