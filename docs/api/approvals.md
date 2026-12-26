# Approvals API

SOC-114 replaces per-workflow approval rules with one engine. A society keeps versioned approval
policies per subject type. Each approval round pins the policy version it opened under. Committee
members see everything waiting for them in one inbox. Payouts (SOC-106) are the first subject type:
`PAYOUT`. Purchase requests (SOC-115) are the second: `PURCHASE_REQUEST`, opened when a request is
submitted, with the selected quotation's total as the amount ([procurement](procurement.md)).
Purchase orders add `PURCHASE_ORDER`, opened when an order or an amendment is submitted, with the
order's total including GST as the amount, and `GOODS_RECEIPT`, opened when a receipt goes beyond what
remains on an order line, with the value of the excess as the amount.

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
threshold. Each later level applies only to amounts strictly above its `thresholdMinor` (paise).
Thresholds may not decrease from one level to the next. Each level needs 1 to 20 approvals.

```json
{"levels": [{"thresholdMinor": null, "requiredApprovals": 1},
            {"thresholdMinor": 5000000, "requiredApprovals": 2}]}
```

A `PUT` stores a new version (`version` 1, 2, ...). Versions and levels are never changed. A round
that is already open keeps the version it pinned. A subject type with no policy gets the **default
policy** as version 1 on first use: one level, every amount, one approval. This is the SOC-106
maker-checker rule.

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
maker and has not decided yet. It is oldest first, at most `size` (1 to 100, default 50) items, with
an opaque `nextCursor`. Each item is a round:

```json
{"id": "...", "subjectType": "PAYOUT", "subjectId": "...", "amountMinor": 116000, "makerId": "...",
 "policyId": "...", "policyVersion": 1, "status": "PENDING", "currentLevel": 1, "finalLevel": 1,
 "requiredApprovals": 1, "approvalsAtLevel": 0, "version": 1, "openedAt": "..."}
```

The inbox does not yet filter by role per level: every listed role sees every pending round it can
decide on.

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
