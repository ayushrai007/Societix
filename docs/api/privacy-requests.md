# Privacy requests API

A member can ask the society about their personal data: to see it, correct it, erase it, raise a
grievance, or name a nominee. These are the data-principal rights of India's DPDP Act. The society's
grievance officer answers each request by a due date.

What data Societix holds, and what an erasure does to each column, is in the
[personal-data map](../privacy/data-map.md). General rules (errors, paging, `Idempotency-Key`,
versions) are in [conventions](conventions.md).

The due dates and the scope of erasure below are Societix's working positions. Counsel has not
confirmed them.

## Decisions (Shree, 27 Dec 2026)

| Question | Decision |
|---|---|
| Who is the grievance officer | The Secretary. The Auditor may read requests |
| By when a request is answered | Access and correction: 7 days. Erasure, grievance and nomination: 30 days |
| Erasure for someone who is still a member | Refused. Their data can be erased after they leave |
| Who starts an erasure | The officer approves it; a daily job then carries it out |

## Who can do what

| Action | Roles |
|---|---|
| Raise a request and read one's own requests; read the grievance contact | Every member of the society |
| Read all requests of the society | Secretary, Auditor |
| Answer a request | Secretary |
| Export and replay deletion records | Platform administrator (the Societix operator) |

## Endpoints

| Method and path | What it does |
|---|---|
| `POST /api/v1/me/privacy/requests` | Raises a request: `kind`, optional `details`. `201`. Needs `Idempotency-Key` |
| `GET /api/v1/me/privacy/requests` | The caller's own requests, newest first |
| `GET /api/v1/me/privacy/requests/{id}` | One of the caller's own requests |
| `GET /api/v1/privacy/grievance-contact` | Who answers requests, how to reach them and by when |
| `GET /api/v1/privacy/requests` | Every request of the society, the one due first at the top. `status`, `kind`, `cursor` and `limit` are optional |
| `GET /api/v1/privacy/requests/{id}` | One request |
| `POST /api/v1/privacy/requests/{id}/decision` | The officer's answer. Needs `expectedVersion` or `If-Match` |
| `GET /api/v1/platform/privacy/deletion-records` | Deletion records of every society, oldest first. `after` and `limit` are optional |
| `POST /api/v1/platform/privacy/deletion-records/replay` | Applies deletion records again after a restore |

## A request

```json
{
  "id": "…",
  "membershipId": "…",
  "memberName": "Asha Rao",
  "kind": "ACCESS",
  "details": "Please send what you hold about me",
  "status": "OPEN",
  "dueOn": "2027-01-03",
  "overdue": false,
  "handledBy": null,
  "handledAt": null,
  "outcome": null,
  "version": 0,
  "createdAt": "2026-12-27T05:10:00Z"
}
```

| `kind` | Answered within |
|---|---|
| `ACCESS` | 7 days |
| `CORRECTION` | 7 days |
| `ERASURE` | 30 days |
| `GRIEVANCE` | 30 days |
| `NOMINATION` | 30 days |

- `dueOn` is counted from the day the request is raised, in the society's time zone.
- `overdue` is true while the request is unanswered after `dueOn`.
- A member can have one unanswered erasure request at a time; a second answers `409`.

| `status` | Meaning |
|---|---|
| `OPEN` | Waiting for the officer |
| `APPROVED` | An erasure the officer approved, waiting for the job |
| `COMPLETED` | Done; `outcome` says what was done |
| `REJECTED` | Not done; `outcome` says why |

`COMPLETED` and `REJECTED` are final.

## Answering a request

```json
{ "expectedVersion": 0, "decision": "COMPLETE", "outcome": "Name corrected to Asha Rao" }
```

| Kind | Allowed decisions |
|---|---|
| Access, correction, grievance, nomination | `COMPLETE` or `REJECT`, each with an `outcome` |
| Erasure | `APPROVE` (outcome optional) or `REJECT` with an `outcome` |

Societix records the request and its answer. For access, correction and nomination the officer does
the work (sending the data, correcting the record, noting the nominee) and writes what was done in
`outcome`. Only erasure is carried out by Societix itself.

## Erasure

1. The member raises an `ERASURE` request while they can still sign in.
2. The officer approves it. Approval answers `409` while the person is still a member: the
   membership is approved or pending, or they still own or live in a flat.
3. The daily job `privacy.erasures` carries out each approved erasure and completes the request.

What is erased:

- the member's name, email and name verification in this society; the name becomes "Erased member";
- the files they uploaded as ticket photos and move documents, which the file retention job deletes
  on its next run;
- the phone number and sign-in id of their login account, if this was their last society. The
  login account is shared by all of a person's societies, so it is kept while another remains.

What is kept: books of account, votes, meeting and gate records, tickets and the audit log. They
still carry the membership's id, which now leads to a member with no name. The
[data map](../privacy/data-map.md) lists each column and the personal data an erasure does not
reach yet.

If the person becomes a member again between approval and the job, nothing is erased and the
request is rejected with that reason. Each erasure writes an audit entry (`DATA_DELETED`) and a
deletion record.

## Deletion records and restores

A deletion record holds ids and times only: the society, the membership, the login account, whether
the login was erased, and when. It exists because a database restored from an older backup would
bring erased data back. The operator exports the records, keeps the copy outside the database, and
replays it after any restore, before members are let back in. The steps are in the
[restore drill](../privacy/restore-drill.md).

- `GET .../deletion-records?after=120&limit=200` returns `{items, nextAfter}`. Pass `nextAfter` as
  `after` for the next page; it is `null` on the last page.
- `POST .../deletion-records/replay` takes `{ "records": [ … ] }` (up to 500, as exported) and
  returns `{applied, alreadyRecorded, membershipNotFound}`. Replaying a record twice changes
  nothing. A record whose membership the restored database does not have is counted and skipped.

## Grievance contact

```json
{
  "officerRole": "SECRETARY",
  "officers": ["Meera Iyer"],
  "contact": "Society office, 10am to 6pm, office@example.org",
  "answerWithinDays": { "ACCESS": 7, "CORRECTION": 7, "ERASURE": 30, "GRIEVANCE": 30, "NOMINATION": 30 }
}
```

`officers` are the names of the current Secretaries. `contact` is the society setting
`privacy.grievance_contact` (see [society settings](society-settings.md)), `null` until the
Secretary sets it.

## Errors

| Status | Code | When |
|---|---|---|
| 400 | `SOC-400-VALIDATION` | A field is missing, or the decision does not fit the kind of request |
| 403 | `SOC-403-…` | The caller's role may not do this |
| 404 | `SOC-404-…` | The request is not in this society, or is not the caller's own |
| 409 | `SOC-409-…` | The request is already answered, the member already has an open erasure request, or the person is still a member |
| 409 | `SOC-409-STALE-VERSION` | The request changed since the officer read it |
| 409 | `SOC-409-IDEMPOTENCY-CONFLICT` | The same `Idempotency-Key` was used with a different request |
