# Live quorum (SOC-161)

Live quorum tracks who is present at a meeting against the meeting's voter roll, so the committee
knows when the quorum is met. It follows the plan Kanha chose on 2026-12-25, from Shree's points:

- The Secretary picks the **voter pool** for each meeting.
- The Secretary sets the **vote weighting** once for the society: one vote per flat, or one vote per person.
- The **first owner recorded for a flat is its primary owner** and casts the flat's vote. The first owner
  starts with a 100% share (SOC-17). Owners added later get a share only when the Secretary records the
  split; the split does not change who casts the vote.
- **No proxy records.** Who may take part is decided by the pool, not by stored written consent.
- A **warning**, never a block, when a binding meeting's pool includes tenants and family.

All endpoints act on the society in the verified token ([request tenancy](request-tenancy.md)).

## Meeting types

A meeting is scheduled with `POST /api/v1/meetings` ([meetings](meetings.md)). `type` is `AGM`, `EGM`
or, since SOC-161, `COMMITTEE_ELECTION`. All three are binding. General polls are not meetings: they
are polls (SOC-167, #77), non-binding, with their own audience and no warning.

## Vote weighting

| Method | Path | Who | Notes |
|---|---|---|---|
| `GET` | `/api/v1/governance/voting-policy` | committee or `AUDITOR` | `PER_FLAT` with `version` 0 until set |
| `PUT` | `/api/v1/governance/voting-policy` | `SECRETARY` | `{"voteWeighting":"PER_RESIDENT","expectedVersion":0}` |

- `PER_FLAT` (the default): each flat on the roll has one vote, cast by one member.
- `PER_RESIDENT`: each person on the roll has one vote.
- A roll already frozen keeps the weighting it was frozen with.
- Writes are serialized per society, the first one included: of two writes with the same
  `expectedVersion`, the second returns `409 SOC-409-STALE-VERSION` with the current version.

## A meeting's voting set-up

| Method | Path | Who | Notes |
|---|---|---|---|
| `GET` | `/api/v1/meetings/{id}/voting` | committee or `AUDITOR` | `ALL_OWNERS` with `version` 0 until set |
| `PUT` | `/api/v1/meetings/{id}/voting` | `SECRETARY` | `{"voterPool":"ALL_OWNERS","quorumRequired":null,"expectedVersion":0}` |

`voterPool` is one of:

| Pool | Who is on the roll |
|---|---|
| `ALL_OWNERS` (default) | Approved resident members who own a flat on the record date. Ownership that V27 inferred from an old stay counts only once the Secretary confirms it (SOC-19). |
| `ALL_RESIDENTS` | Those owners, and approved resident members with a current stay: tenants, family and caretakers. |
| `COMMITTEE_MEMBERS` | Approved members holding `SECRETARY`, `TREASURER` or `COMMITTEE_MEMBER`. Always one vote per person. |

With `PER_FLAT`, an owned flat votes through its primary owner: the owner whose unbroken ownership
of the flat started first, then was recorded first. A share split ends the owners' rows and starts
new ones on the same day; those are followed back to the first row, so a split never changes the
primary owner. In the residents pool, a flat with no
owner on the app votes through its first resident. Co-owners other than the primary owner are not on
the roll.

Only approved members are counted. If the first owner's membership is suspended or not yet approved
on the record date, the next approved owner in the same order votes for the flat. This was the
product owner's decision on 2026-12-25.

`quorumRequired` is optional. Without it the roll uses the Maharashtra model bye-laws' general body
quorum: two thirds of the roll's total weight, rounded up, and never more than 20
(`quorumRule: MAHARASHTRA_DEFAULT`). With it, the Secretary's number applies (`SET_BY_SECRETARY`),
for example for a society under another state's rules or its own bye-laws.

The response carries `tenantsIncluded`, the label the app shows on the meeting and its results, and
`warnings`. For a binding meeting with `ALL_RESIDENTS` the warning is:

```json
{"code": "POOL_WIDER_THAN_MEMBERS", "message": "Tenants and family members are not members of the society under the Maharashtra Co-operative Societies Act, so counting them at a general meeting or committee election can be challenged."}
```

The Secretary may still go ahead. The set-up can change until the notice is issued; after that `PUT`
returns `409 SOC-409-GOVERNANCE`. Whether the notice is issued is read from the notice itself, not from
the roll, so this holds for a meeting noticed before live quorum too. An edit and the notice take the same per-meeting lock, so an edit
either commits first and is in the roll, or waits for the notice and is then refused.

## The voter roll

Issuing the meeting's notice (`POST /api/v1/meetings/{id}/notices`) freezes the voter roll in the same
transaction. The record date is the notice's date (Asia/Kolkata). The roll and its lines are
append-only in the database. Notices still go to every approved resident, whatever the pool.

### Meetings noticed before live quorum (V48)

A meeting whose notice was issued before V48 has a notice but no voting set-up and no roll. Its
set-up is the default (`ALL_OWNERS`, the society's weighting, the Maharashtra default quorum) and
cannot be edited (`409 SOC-409-GOVERNANCE`). No read freezes its roll: the society's weighting and who
is an approved member may have changed since the notice, and the database keeps no history of them,
so a roll built later and dated with the notice's date would misstate who counted on that date.

Until the Secretary freezes the roll, `GET /quorum`, `GET /voter-roll` and attendance return
`409 SOC-409-GOVERNANCE` with a `detail` saying that the Secretary must freeze the roll first, and
`GET /voting` returns `"rollFrozen": false, "rollFreezeRequired": true`.

| Method | Path | Who | Notes |
|---|---|---|---|
| `POST` | `/api/v1/meetings/{id}/voter-roll/freeze` | `SECRETARY` | no body; returns the live count |

The freeze builds the roll from the default set-up, the society's current weighting and the memberships
and ownership as they are at that moment. Its record date is the day it is frozen (the society's local
date), `frozenAt` is now, the caller is recorded as who froze it, and the roll is marked
`frozenAfterNotice: true` (the `GET /quorum` and attendance answers carry it). It takes the same
per-meeting lock as a notice, so two freezes give one roll; the second, and any freeze once a roll
exists, return `409`. A freeze before the notice is issued returns `409`. The freeze is not versioned,
because a meeting has no version and its roll is frozen once. A meeting noticed since V48 is frozen
when its notice is issued, as above, with `frozenAfterNotice: false`.

`GET /api/v1/meetings/{id}/voter-roll?limit=50&cursor=` (committee or `AUDITOR`) lists the roll as
`{items, nextCursor}`, each line `{membershipId, unitId, unitLabel, weight, present}`. `unitId` and
`unitLabel` are null for a vote per person.

## Attendance and the live count

| Method | Path | Who | Notes |
|---|---|---|---|
| `PUT` | `/api/v1/meetings/{id}/attendance/{membershipId}` | `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER` | marks present; again changes nothing |
| `DELETE` | `/api/v1/meetings/{id}/attendance/{membershipId}` | same | marks left; again changes nothing |
| `GET` | `/api/v1/meetings/{id}/quorum` | committee or `AUDITOR` | the live count |

Attendance is not versioned: marking a present member present, or a member who left as left, changes
nothing. A member not on the roll returns `409`. Before the notice is issued, and for a meeting noticed
before V48 until the Secretary freezes its roll, attendance and the quorum return `409`. Every check-in and check-out is kept, so the history shows who came and left.

Both attendance commands and the `GET` return:

```json
{"meetingId": "uuid", "voterPool": "ALL_OWNERS", "voteWeighting": "PER_FLAT", "tenantsIncluded": false,
 "recordDate": "2027-01-04", "frozenAfterNotice": false, "totalWeight": 120, "quorumRequired": 20, "quorumRule": "MAHARASHTRA_DEFAULT",
 "presentWeight": 21, "presentMembers": 21, "quorumMet": true, "warnings": []}
```

`quorumMet` is true when `presentWeight` reaches `quorumRequired` on a roll with at least one vote.
The app reads the count again after each check-in, or polls it during the meeting; nothing is pushed.

## Not done yet

- Ballots and the vote itself are SOC-162 ([e-voting](e-voting.md)), which checks eligibility against
  the frozen roll only.
- The resident app's AGM screens show sample data. They need the meeting type picker, the pool picker
  with its warning, and the "Tenants included" label once they call these endpoints.
- The record date follows Asia/Kolkata like the ownership dates. It moves to each society's calendar
  with SOC-23 (#52).
- An adjourned meeting reuses the same roll and attendance. The rule that an adjourned general meeting
  needs no quorum is not applied.
