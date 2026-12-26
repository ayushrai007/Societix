# Approvals API

SOC-114 replaces per-workflow approval rules with one engine. A society keeps versioned approval
policies per subject type. Each approval round pins the policy version it opened under. Committee
members see everything waiting for them in one inbox. Payouts (SOC-106) are the first subject type:
`PAYOUT`. Accepting a mismatched import verification run (SOC-202) is the second:
`IMPORT_VERIFICATION_ACCEPTANCE` ([imports](imports.md#sign-off-on-an-acceptance-decided-2026-12-26)).

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md)). A round from another
society returns `404`. Errors use `application/problem+json`.

| Method | Path | Role | Result |
|---|---|---|---|
| `GET` | `/api/v1/approvals/inbox?cursor=&size=` | `COMMITTEE_MEMBER`, `SECRETARY`, `TREASURER` | `200`, `{items, nextCursor}`, oldest first |
| `GET` | `/api/v1/approvals/{roundId}` | as the inbox, and `AUDITOR` | `200`, the round |
| `POST` | `/api/v1/approvals/{roundId}/decisions` with `Idempotency-Key` | `COMMITTEE_MEMBER`, `SECRETARY`, `TREASURER`, not the maker | `200`, the round after the decision |
| `GET` | `/api/v1/approvals/policies/{subjectType}` | as the round | `200`, the current policy version |
| `PUT` | `/api/v1/approvals/policies/{subjectType}` | `SECRETARY` | `200`, a new policy version |

## Policies, levels and thresholds

A policy version has 1 to 10 levels, in order. Level 1 applies to every amount and has no
threshold. A later level either applies to every amount too (no threshold) or only to amounts
strictly above its `thresholdMinor` (paise). Levels without a threshold come first, and thresholds
may not decrease from one level to the next. Each level needs 1 to 20 approvals.

A level may also limit who approves at it (V65):

- `approverRole`: only members holding that committee role (`SECRETARY`, `TREASURER` or
  `COMMITTEE_MEMBER`) decide at this level.
- `approverUserId`: only that person decides at this level. They must be an approved member of the
  society with a committee role, and the level needs exactly one approval.

A level names at most one of them. With neither, any of the deciding roles may decide, as before, so
existing policies are unchanged. The limit applies to both approvals and rejections, and is checked
against the decider's current membership. The maker still never decides, and a person still decides
once per round, so someone holding two roles cannot sign off two levels.

**A policy that no one could complete is refused.** Since a person decides once per round and the
maker never decides, a round that breaks these rules would stay `PENDING` for good, holding its subject
(an acceptance's round holds a period close). So:

- **At definition** (`PUT`, `400`): one `approverUserId` at two or more levels, whatever their
  thresholds, since the later level could never be completed; and, as above, a named-person level that
  needs more than one approval.
- **Before a round opens** (`409`, and no round opens): only when an applicable level limits who
  approves. A level whose `approverUserId` is the request's maker is refused. Otherwise the engine checks
  that the society's current committee, the maker left out, has enough distinct people to fill every
  applicable level's approvals, each at a level they may decide (a named person only at their level, a
  role only by its holders, an unlimited level by any committee member). The refusal names the level
  that cannot be filled; the subject is left as it was (a superseded round rolls back with it), and the
  request can be made again once the policy or the committee changes. A policy whose levels limit no
  one opens its round as before and waits for a decider, so existing payout policies are unchanged.
- **At each approval** (`409`, nothing recorded): only when an applicable level limits who approves.
  An approval is accepted only if, after it, the people still free to decide (the current committee
  without the maker and without everyone who has already decided in the round, the approver included)
  can still fill the rest of the current level and every later applicable level, under the same rules
  as at opening. Otherwise it is refused, naming the level it would strand, and the round stays at the
  same version so someone else can approve the current level first. For example, with an unlimited
  level 1 and a level 2 for Alex by name, Alex may not approve level 1, since Alex could then never
  decide level 2; Bea approves level 1 and Alex level 2. The same holds for roles: with level 2 needing
  two secretaries and the society having two, a secretary who is also a committee member may not
  approve a committee-member level 1. Rejections are never refused. A round that the committee can no
  longer complete at all (it changed after the round opened) loses nothing by an approval, so that is
  not refused either; it can be rejected, or closed by its subject.

```json
{"levels": [{"thresholdMinor": null, "requiredApprovals": 1, "approverRole": "TREASURER"},
            {"thresholdMinor": 5000000, "requiredApprovals": 2, "approverRole": "COMMITTEE_MEMBER"}]}
```

A subject type without an amount (`IMPORT_VERIFICATION_ACCEPTANCE`) takes no thresholds: every
level applies. A subject type whose default policy has no levels may be given an empty policy
(`{"levels": []}`), which means the maker's own request is enough; no other may.

A `PUT` stores a new version (`version` 1, 2, ...). Versions and levels are never changed. A round
that is already open keeps the version it pinned. A subject type with no policy gets the **default
policy** as version 1 on first use: one level, every amount, one approval. This is the SOC-106
maker-checker rule. `IMPORT_VERIFICATION_ACCEPTANCE` defaults to no levels instead: the requesting
treasurer accepts alone, as before.

## Rounds

A round belongs to one subject (`subjectType`, `subjectId`). It records a digest of the subject's
approvable fields, the amount, the maker and the pinned policy. `finalLevel` is the last level that
applies to the amount. A subject has at most one `PENDING` round.

| Status | Meaning |
|---|---|
| `PENDING` | Waiting at `currentLevel` for `requiredApprovals`; `approvalsAtLevel` counts them so far |
| `APPROVED` | The last applicable level got its approvals |
| `REJECTED` | Someone other than the maker rejected it with a reason |
| `SUPERSEDED` | The subject changed, so a new round replaced this one and approval starts again |
| `CLOSED` | The subject ended outside the engine, for example a cancelled payout |

The round's `version` goes up with every decision.

## Decisions

```json
{"decision": "APPROVE", "expectedVersion": 3, "reason": null}
```

- `decision` is `APPROVE` or `REJECT`. A rejection needs a `reason` (at most 500 characters).
- An `expectedVersion` that is not the round's current version returns `409 SOC-409-STALE-VERSION`.
- The maker never decides on their own round: `409`. The database enforces this too:
  `approval_decision` carries the round's maker and checks that the decider is someone else.
- A person decides once per round, whatever the level. A round that is no longer `PENDING` returns
  `409`.
- A decision keeps the `Idempotency-Key` it was made under (`approval_decision.idempotency_key`). A
  retry with the same key finds that decision and replays it; nothing new is recorded.
- Enough approvals at a level move the round to the next applicable level. At the last level they
  approve it. A rejection closes it.

A subject type can register a handler, so a decision runs through its owning module. For `PAYOUT`
an approval runs the payout's approve (bank-account snapshot, `APPROVED` history, outbox event) and a
rejection runs the payout's reject (SOC-111). When the decision completes the round, the payout is
`APPROVED` as if `POST /api/v1/payouts/{id}/approve` had been called.

## Inbox

The inbox lists `PENDING` rounds of every subject type in the society where the caller is not the
maker, has not decided yet, and may decide at the current level (its `approverRole`, if any, is one
of theirs, and its `approverUserId`, if any, is them). A round whose approval by the caller would be
refused because it strands a later level (see above) is left out until the current level moves on, so
the person a later level needs is not offered the earlier one; they can still reject it by its id. It is oldest first, at most `size` (1 to 100, default 50) items, with
an opaque `nextCursor`. Each item is a round:

```json
{"id": "...", "subjectType": "PAYOUT", "subjectId": "...", "amountMinor": 116000, "makerId": "...",
 "policyId": "...", "policyVersion": 1, "status": "PENDING", "currentLevel": 1, "finalLevel": 1,
 "requiredApprovals": 1, "approvalsAtLevel": 0, "approverRole": null, "approverUserId": null,
 "version": 1, "openedAt": "..."}
```

`approverRole` and `approverUserId` are the current level's limits. A decision from someone the
current level does not allow is `403`.

## Payouts on the engine

- `POST /api/v1/payouts` opens the payout's round. The amount is the net amount paid to the vendor.
  The subject digest covers the payout's request fields and the vendor's current approved bank
  account revision (SOC-112), so a round is pinned to one bank account.
- `POST /api/v1/payouts/{id}/approve` records an approval on the round, with its `Idempotency-Key`.
  Under the default policy that completes the round and the payout is `APPROVED`, as before. Under a
  policy with more levels or approvals the payout stays `REQUESTED` until the last level is approved.
  A retry of such a partial approval with the same key returns the same `200` and records no second
  decision.
- `reject` records a rejection and closes the round; `cancel` closes it.
- Approving a bank-account change (SOC-112) restarts approval of every `REQUESTED` payout of the
  vendor: a pending round opened for the earlier account is `SUPERSEDED` and a new round for the new
  account opens, needing every level again. A payout the change sent back from `APPROVED` keeps its
  old round `APPROVED` and gets a new round too. Approvals given for the earlier account never count
  towards the new one, and their keys return `409 SOC-409-IDEMPOTENCY-CONFLICT`; approve again with
  a new key. An approve that meets a round for an account that is no longer current supersedes it
  the same way.
- A payout requested before V51 gets its round on its first approve or reject.
