# Polls API (SOC-167)

Polls are quick, **non-binding** opinion checks for the committee. Every poll in every response
carries `"label": "non-binding"` and `"binding": false`, and the app shows the same label. A poll
never uses the ballot, quorum or tally of resolutions (SOC-162) and can never become one: `binding`
can only be false in the database, and no resolution table may reference a poll.

All endpoints need a verified token for an approved member of the society. The society is always the
token's verified society (SOC-13); a poll from another society returns `404`. Commands need an
`Idempotency-Key` of 1 to 200 characters.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/polls` | `SECRETARY`, `COMMITTEE_MEMBER` | `201`, the poll |
| `GET` | `/api/v1/polls?page=&size=` | any member role (`OWNER`, `TENANT`, committee, `AUDITOR`) | `200`, newest first |
| `GET` | `/api/v1/polls/{id}` | as the list | `200` |
| `POST` | `/api/v1/polls/{id}/responses` | as the list, if in the poll's audience | `201`, `Location` is the caller's own response |
| `GET` | `/api/v1/polls/{id}/responses/mine?unitId=` | as the list | `200`, the caller's response (or the unit's) |
| `GET` | `/api/v1/polls/{id}/results` | as the list, under the visibility rule | `200`, counts per option |
| `POST` | `/api/v1/polls/{id}/close` with `If-Match` | `SECRETARY`, `COMMITTEE_MEMBER` | `200`, status `CLOSED` |

## Creating a poll

```json
{
  "question": "Should we repaint the lobby in March?",
  "options": ["Yes", "No", "Later"],
  "audience": "MEMBERS | OWNERS | RESIDENTS",
  "oneResponsePer": "MEMBER | UNIT",
  "opensAt": "2026-12-24T03:30:00Z (optional, now by default)",
  "closesAt": "2026-12-31T12:30:00Z",
  "resultsVisibility": "LIVE | AFTER_CLOSE | COMMITTEE_ONLY"
}
```

- 2 to 10 distinct options of up to 100 characters. `closesAt` must be after `opensAt` and in the
  future. Nothing about a poll changes after it is created, except that the committee can close it
  early, once, even before it opens. Closing keeps `opensAt` and `closesAt` as scheduled and sets
  `closedAt` to the time it closed. A poll is never deleted.
- `audience`: `MEMBERS` is any approved member; `OWNERS` is members who own a unit today
  ([unit ownership](units.md), SOC-17); `RESIDENTS` is members who live in a unit (owner-residents,
  tenants and family, not caretakers).
- `tenantsIncluded`, on the poll and its results, is true when tenants and family can answer (`MEMBERS`
  or `RESIDENTS`). The app shows it as a "Tenants included" label. Polls are general and non-binding,
  so any audience may be picked and no warning is given (SOC-161).

## Responding

`{"option": 0}` names an option by its position, counting from 0. A `UNIT` poll also needs
`"unitId"`: the member must own that unit (`OWNERS`), live in it (`RESIDENTS`), or either
(`MEMBERS`), and the unit answers once for all its people. A `MEMBER` poll takes one response per
member.

- A second response by the same member, or for the same unit, returns `409 SOC-409-CONFLICT`.
- Outside the open window, or after the poll closes, `409 SOC-409-INVALID-TRANSITION-POLL`.
- Not in the audience: `403 SOC-403-FORBIDDEN`. A bad option: `400 SOC-400-VALIDATION-POLL`.
- Responses cannot be changed or withdrawn.

The response is stored as the respondent key (`MEMBER:<membership>` or `UNIT:<unit>`) with the
option. Results show only counts; no endpoint lists who chose what.

## Results

```json
{
  "pollId": "uuid",
  "label": "non-binding",
  "binding": false,
  "closed": false,
  "options": [{"option": 0, "label": "Yes", "responses": 12}],
  "totalResponses": 20
}
```

`resultsVisibility` decides who can read them: `LIVE` is every member at any time; `AFTER_CLOSE` is
every member once the poll has closed, the committee included; `COMMITTEE_ONLY` is the Secretary,
Treasurer and committee members only. Anyone else gets `403 SOC-403-FORBIDDEN`.
