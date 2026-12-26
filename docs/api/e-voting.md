# Secret, verifiable e-voting (SOC-162)

Resolutions (motions) are put to a meeting whose voter roll is frozen ([live quorum](live-quorum.md)).
Each line of the frozen roll casts one ballot per resolution: with one vote per flat that is one ballot
per flat, cast by its primary owner. The ballots are secret (nothing stored links a voter to a choice)
and verifiable (after the close anyone in the society can recompute the totals from the published
ballots, and each voter can prove their own ballot is counted). Polls ([polls](polls.md)) are separate
and never binding.

All endpoints act on the society in the verified token ([request tenancy](request-tenancy.md)).

## How it works

1. The Secretary puts a resolution (a motion: for, against and optionally abstain), its pass rule and a
   voting window to a meeting. This needs the meeting's roll to be frozen (its notice issued); before that
   the answer is `409`. The meeting's quorum is frozen with the resolution.
2. The voter's device draws a random 32-byte **nonce**, computes the **commitment** (below) for the chosen
   option, keeps both as its **receipt**, and sends the option, the nonce and the commitment.
3. The server checks the commitment, then checks the caller against the frozen roll only (never their
   roles), and writes, in one transaction, two rows that share nothing:
   - a **participation** (who voted): the roll line, the member, the unit, the weight and the time;
   - a **ballot** (what was voted): the option, the weight, the nonce and the commitment. No member, unit,
     time or sequence, and its key is the commitment.
   The audit chain gets `VOTE_RECORDED` for the participation, never anything of the ballot.
4. A refused cast (not on the roll, a second vote, outside the window) is logged in its own transaction
   with who tried and why, never the choice, and gets a `VOTE_REJECTED` audit entry.
   - **Membership at the moment of the ballot.** Just before it writes the participation, the cast locks
     the society row (`FOR KEY SHARE`) and the caller's membership (`FOR SHARE`), the order a suspension
     takes them in, and checks again that the membership is `APPROVED`. A suspension already in flight
     commits first and the cast is refused `403` (`NOT_A_MEMBER`, logged); one that starts later waits
     until the cast commits. No ballot is ever admitted for a membership that is no longer approved.
   - **The window on the database's clock.** The database checks the window again when it writes the
     participation and the ballot. If the window ends after the server's own check, the database's
     refusal is answered exactly like it: `409 SOC-409-INVALID-TRANSITION-BALLOT`, logged as
     `VOTING_NOT_OPEN` with a `VOTE_REJECTED` entry. It never escapes as a database error.
5. The Secretary closes the resolution. In the same transaction the server reads the ballots, re-checks
   every commitment, adds up the weights, builds a **Merkle tree** of the ballots, and stores the tally.
   The database checks that the stored totals match the ballots. The **tally digest**, which covers the
   Merkle root and every total, is pinned into the audit chain as the `RESOLUTION_TALLIED` entry.
6. After the close every ballot is published (commitment, option, weight, nonce, in commitment order).
   Anyone in the society can recompute each commitment, the totals, the Merkle root and the digest. A
   voter looks up their commitment and gets a Merkle inclusion proof.

## Hashes

All SHA-256, all integers 4-byte big-endian, UUIDs as their 16 bytes (most significant first), hex in
JSON in lower case. `BallotCrypto` implements them and `BallotCryptoTest` pins them.

| Value | Bytes hashed |
|---|---|
| commitment | `"societix:ballot:v1"` `0x00` resolution id, option, nonce (32 bytes). The database checks the same formula on every ballot (`governance_ballot_commitment`). |
| leaf | `0x00` commitment, option, weight |
| node | `0x01` left, right |
| Merkle root | Leaves in ascending unsigned byte order of their commitments; pairs are hashed level by level and a last odd node is carried up unchanged. No ballots: SHA-256 of nothing. |
| tally digest | `"societix:tally:v1"` `0x00` resolution id, Merkle root, roll weight, ballot count, ballot weight, participation count, participation weight, option count, then for each option its weight and ballot count |
| audit operation id | the tally digest's first 16 bytes read as a UUID |

## Endpoints

| Method | Path | Who | Notes |
|---|---|---|---|
| `POST` | `/api/v1/meetings/{id}/resolutions` | `SECRETARY` | `Idempotency-Key`; body below; `201` with `Location` |
| `GET` | `/api/v1/meetings/{id}/resolutions?limit=&cursor=` | any member | `{items, nextCursor}` in the order they were put |
| `GET` | `/api/v1/resolutions/{id}` | any member | includes `version`, `binding: true`, `acceptingBallots` |
| `POST` | `/api/v1/resolutions/{id}/ballots` | anyone on the frozen roll | `Idempotency-Key`; body below; no role is checked |
| `GET` | `/api/v1/resolutions/{id}/participation/mine` | any member | the caller's roll lines and whether each voted |
| `GET` | `/api/v1/resolutions/{id}/participation?limit=&cursor=` | committee or `AUDITOR` | who voted, never how |
| `GET` | `/api/v1/resolutions/{id}/rejections?limit=&cursor=` | committee or `AUDITOR` | refused casts: who, which unit was named, why |
| `POST` | `/api/v1/resolutions/{id}/close` | `SECRETARY` | `Idempotency-Key` and `If-Match` (the resolution's `version`); returns the tally |
| `GET` | `/api/v1/resolutions/{id}/tally` | any member | `409` until closed; re-checked on every read |
| `GET` | `/api/v1/resolutions/{id}/ballots?limit=&cursor=` | any member | `409` until closed; every ballot in commitment order |
| `GET` | `/api/v1/resolutions/{id}/receipts/{commitment}` | any member | one ballot by its commitment; the proof once tallied |
| `GET` | `/api/v1/resolutions/{id}/funds` | anyone on the frozen roll, committee or `AUDITOR` | a capex resolution's fund balances, frozen at opening and live ([below](#spending-from-a-fund-soc-163)) |

"Any member" is any authenticated user of the society (`isAuthenticated()`); casting is then decided by
the roll alone.

Create:

```json
{"title": "Repaint the building", "body": "Resolved that ...", "options": ["For", "Against", "Abstain"],
 "opensAt": "2027-01-04T04:30:00Z", "closesAt": "2027-01-04T12:30:00Z", "passRule": {"type": "SIMPLE_MAJORITY"}}
```

`opensAt` defaults to now. `closesAt` must be after `opensAt` and in the future. `passRule` is required.
The wording, options, window, pass rule and quorum never change. The answer carries `quorumRequired`, the
meeting's frozen quorum (below).

### Pass rules

**[Decided 2026-12-26]** Kanha chose to support both a simple and a special majority.

**[Decided 2026-12-26]** Kanha: every binding resolution must have a pass rule. Every resolution is binding
(`binding: true`; polls are the non-binding kind), so `passRule` is **required**: a create without it is
`400 SOC-400-VALIDATION` naming the `passRule` field, and the database has `pass_rule` and `pass_base`
`NOT NULL`. A resolution is therefore a motion,
whose options are, in order, for (0), against (1) and optionally abstain (2), so it has 2 or 3 options.

```json
{"title": "Amend bye-law 5", "options": ["For", "Against", "Abstain"], "closesAt": "2027-01-04T12:30:00Z",
 "passRule": {"type": "SPECIAL_MAJORITY", "numerator": 2, "denominator": 3, "base": "VOTES_CAST"}}
```

| `type` | The rule holds when | Fields |
|---|---|---|
| `SIMPLE_MAJORITY` | `FOR > AGAINST` | `base` is always `VOTES_CAST`; no fraction |
| `SPECIAL_MAJORITY` | `base > 0` and `FOR × denominator ≥ numerator × base` | `numerator`/`denominator` default to 2/3 when both are left out (one without the other is refused); integers with `1 ≤ denominator ≤ 100`, `1 ≤ numerator ≤ denominator` and `2 × numerator > denominator`, so above 1/2 and at most 1; `base` defaults to `VOTES_CAST` |

- `VOTES_CAST` = `FOR + AGAINST` (the members present and voting); `ROLL_WEIGHT` = the frozen roll's whole
  weight. The base is stored with the rule.
- All weights are the roll lines' weights. Abstentions are never votes cast: with `VOTES_CAST` they count
  only toward turnout; with `ROLL_WEIGHT` they, like not voting, fall short of the fraction.
- **A tie fails**, under either rule, and so does a resolution with no for or against votes. The chair's
  casting vote is not modelled in a secret ballot.
- Exactly the fraction passes ("not less than two thirds"). The comparison is in integers.
- The API and the database accept exactly the same stored rules. `PassRule` checks the bounds before any
  arithmetic and compares in 64-bit integers, so no value wraps; V66's `governance_resolution_pass_rule_shape`
  names every field each rule needs (`IS NOT NULL`) and requires the whole expression to be true, so a
  partial rule (a `SPECIAL_MAJORITY` with a `NULL` numerator, say) is refused rather than passed as UNKNOWN.

The rule is frozen with the resolution: the guard trigger refuses any change to it, and the runtime role
has no `UPDATE` on its columns. The resolution's answer carries `passRule` (`type`, `base`, `numerator`,
`denominator`, and `formula`, the rule's test in words).

### Quorum

**[Decided 2026-12-26]** Kanha: a resolution must also meet quorum to pass. A resolution passes only when
its rule holds **and** quorum is met:

```
turnout    = FOR + AGAINST + ABSTAIN            (the weight of every ballot cast; = participationWeight)
quorumMet  = rollWeight > 0 AND turnout ≥ quorumRequired
outcome    = PASSED if (rule holds AND quorumMet) else FAILED
```

- `quorumRequired` is the meeting's quorum from live quorum ([SOC-161](live-quorum.md)): the frozen roll's
  `quorumRequired`, the Maharashtra default (two thirds of the roll's weight, rounded up, at most 20) or
  the Secretary's number. It is in the roll's weight units and is copied onto the resolution when it is put,
  so it is frozen with it; the database refuses an insert whose quorum is not the roll's, and any change.
- **Abstentions count toward turnout** (they are not votes cast for the rule's test). Not voting does not.
  Attendance check-ins play no part: the ballot is the presence.
- Exactly at quorum is met. With a roll of weight 4 the default quorum is 3: two for and none against
  fails for want of quorum; two for and one abstention passes.

The database's tally trigger applies the same formula, so a stored outcome that ignores quorum is refused.

Cast:

```json
{"unitId": "uuid or omitted", "option": 0, "nonce": "64 hex characters", "commitment": "64 hex characters"}
```

`unitId` names the flat when the caller votes for more than one; with one roll line it may be left out.
The answer is `201` with `Location: /api/v1/resolutions/{id}/participation/mine` and
`{"resolutionId", "unitId", "unitLabel", "weight", "castAt"}`. It never repeats the option, the nonce
or the commitment, because it is stored for idempotency.

Idempotency: a retry with the same key, caller, resolution and unit replays the first answer with
`Idempotent-Replayed: true`. The fingerprint deliberately leaves the ballot out, so the stored record
cannot be matched against published ballots; a retry with the same key and a different ballot gets the
first answer and changes nothing. Clients should use random keys, never ones derived from the choice.

The tally:

```json
{"resolutionId": "uuid", "status": "CLOSED", "rollWeight": 4, "ballotCount": 4, "ballotWeight": 4,
 "participationCount": 4, "participationWeight": 4,
 "options": [{"option": 0, "label": "For", "weight": 3, "ballots": 3}, ...],
 "result": {"passRule": {"type": "SIMPLE_MAJORITY", "base": "VOTES_CAST", "numerator": null,
                         "denominator": null, "formula": "FOR > AGAINST; abstentions are not counted; a tie fails"},
            "forWeight": 3, "againstWeight": 1, "abstainWeight": 0, "baseWeight": 4, "ruleMet": true,
            "turnoutWeight": 4, "quorumRequired": 3, "quorumMet": true, "outcome": "PASSED"},
 "merkleRoot": "hex", "tallyDigest": "hex", "auditOperationId": "uuid", "auditChainPosition": 57,
 "verification": {"ballotsMatchCommitments": true, "totalsMatch": true, "merkleRootMatches": true,
                  "digestMatches": true, "outcomeMatches": true, "inAuditChain": true, "verified": true}}
```

The outcome is applied at the close and stored; the database refuses a tally whose outcome is not what
the frozen rule and quorum give for its totals, or whose roll weight is not the frozen roll's. Every read
applies the rule and quorum again to the totals recomputed from the published ballots (`outcomeMatches`).
The outcome is not hashed into the tally digest: anyone recomputes it from the digest's totals, the rule
and the quorum shown with the resolution.

**Who sees results. [Decided 2026-12-26]** Kanha: any signed-in member of the society, tenants included,
sees the tally, its rule and outcome, the published ballots and receipts. This is `isAuthenticated()`
within the token's society; another society gets `404`.

Close rules: once the window has ended, or earlier once every roll line has voted; otherwise `409`.
Closing a closed resolution returns its tally.

A receipt answer is `{resolutionId, commitment, option, label, weight, leaf, tallied, merkleRoot,
proof: [{side: LEFT|RIGHT, hash}]}`. Fold the leaf with each step (`node(hash, value)` for `LEFT`,
`node(value, hash)` for `RIGHT`) and compare with `merkleRoot`. A commitment not in the box is
`404 SOC-404-NOT-FOUND-BALLOT`.

### Spending from a fund (SOC-163)

A resolution may propose spending from the society's funds: ledger accounts marked as funds, such as `3100`
Sinking Fund or `3200` Repair & Maintenance Fund. The Secretary names each fund by its account code and the
amount from it, in paise:

```json
{"title": "Replace the lifts", "options": ["For", "Against", "Abstain"], "closesAt": "2027-01-04T12:30:00Z",
 "passRule": {"type": "SPECIAL_MAJORITY"},
 "spending": {"funds": [{"accountCode": "3100", "amountMinor": 1500000}, {"accountCode": "3200", "amountMinor": 250000}]}}
```

- 1 to 10 funds, each named once, each an **active fund account**, each amount above zero. Left out, the
  resolution spends nothing and is as before.
- **Each fund must cover its own amount when the resolution is put.** The service reads each balance from
  the treasury ledger and refuses the resolution with `409 SOC-409-CONFLICT-RESOLUTION` when an amount is
  more than its fund holds; nothing is put. A fund's balance is the credits less the debits of every posted
  entry on that account (funds are credit-normal equity), from the database function `ledger_fund_balance`.
  Only the account itself counts, not accounts below it. Other open or passed resolutions on the same fund
  are not subtracted (no earmarking yet).
- **Frozen at opening.** The database writes the lines in the statement that reads the balances, copying
  each account's code and name and storing its balance and the time it was read; it refuses a line over the
  balance again there, so a posting that lands between the service's check and the write is still caught
  (`409 SOC-409-CONFLICT-RESOLUTION`, nothing put). The lines add up to the resolution's `spend_minor`, are
  written only in the transaction that puts it, and never change. The `RESOLUTION_SPENDING_FROZEN` audit
  entry's operation id is the first 16 bytes of SHA-256(`"societix:resolution-spending:v1"` 0x00 ||
  resolution id || total || for each line in account id order: account id, amount, opening balance, read
  time in epoch microseconds; every number 8 bytes big-endian), so the chain pins the opening balances.
- **Every reader sees what is proposed**: the resolution's answer carries
  `spending: {totalAmountMinor, funds: [{accountCode, accountName, amountMinor}]}` (`null` when it spends
  nothing), never a balance.
- **Voters see the live balance.** `GET /resolutions/{id}/funds` is for those on the meeting's frozen roll,
  the committee (`SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`) and `AUDITOR`. It reads each fund's balance
  from the treasury ledger for that answer (through treasury's `FundBalances` interface, never a copy) and
  shows it beside the frozen one:

```json
{"resolutionId": "…", "status": "OPEN", "totalAmountMinor": 60000,
 "atOpening": {"asOf": "2027-01-02T10:00:00.123456Z", "covered": true,
               "funds": [{"accountCode": "3100", "accountName": "Sinking Fund", "amountMinor": 60000,
                          "balanceMinor": 100000, "covered": true, "shortfallMinor": 0}]},
 "live": {"asOf": "2027-01-03T08:15:00.654321Z", "covered": false,
          "funds": [{"accountCode": "3100", "accountName": "Sinking Fund", "amountMinor": 60000,
                     "balanceMinor": 50000, "covered": false, "shortfallMinor": 10000}]},
 "auditOperationId": "…", "auditChainPosition": 12, "inAuditChain": true}
```

  A fund drawn down after opening shows `live.covered: false` and its shortfall; the vote goes on (the
  members decide with the real number). The live balances are still read after the close.
- **Recorded and audited.** The tally and its `RESOLUTION_TALLIED` entry are as for any resolution. The
  outbox records `governance.resolution.spending-proposed` when it is put and
  `governance.resolution.spending-decided` (with the outcome) when it is tallied, both audit-only
  ([events](events.md)). A `PASSED` capex resolution approves the spending; it moves no money. A payout
  still goes through the maker-checker payout and approval chain.

### Errors

| Code | When |
|---|---|
| `400 SOC-400-VALIDATION` | no `passRule` (or another malformed body, such as a `numerator` or `denominator` too large for a 32-bit integer): request validation |
| `400 SOC-400-VALIDATION-RESOLUTION` | a `spending` fund that is not an active fund account, named twice, or amounts that add up past what can be recorded; bad options or window; a pass rule that is malformed (a fraction not above one half or above one, a numerator below 1, a denominator outside 1 to 100, a fraction with only one part, a simple majority with a fraction or another base); not 2 or 3 options; option out of range; nonce or commitment not 32 bytes; the commitment does not open; `unitId` missing for a voter with several flats |
| `403 SOC-403-FORBIDDEN-BALLOT` | not an approved member (checked again under a lock when the ballot is written, so a suspension that commits during the cast counts), or not on the frozen roll (for that unit). Logged. |
| `409 SOC-409-CONFLICT-BALLOT` | the roll line already voted (logged), or the commitment is already in the box (reuse of a nonce) |
| `409 SOC-409-INVALID-TRANSITION-BALLOT` | before the window opens, after it ends, or once closed, by the server's clock or, when the ballot is written, the database's. Logged. |
| `409 SOC-409-INVALID-TRANSITION-RESOLUTION` | a resolution on a meeting whose roll is not frozen; a close before the window ends and before everyone voted; a tally or ballots before the close |
| `409 SOC-409-CONFLICT-RESOLUTION` | a fund's balance does not cover the amount proposed from it (when the resolution is put); nothing is put |
| `403 SOC-403-FORBIDDEN-RESOLUTION` | `/funds` for someone neither on the frozen roll nor on the committee or an auditor |
| `409 SOC-409-STALE-VERSION` | the close's `If-Match` is not the resolution's version |
| `404 SOC-404-NOT-FOUND-RESOLUTION` | no such resolution or meeting in the caller's society; `/funds` for a resolution that spends nothing |

## What the database guarantees

- **Forced RLS** on all six tables (with SOC-163's `governance_resolution_spend`); the runtime role has no `DELETE` on any of them.
- **No link in storage.** `governance_ballot` has only `tenant_id`, `resolution_id`, `commitment`,
  `option_index`, `weight` and `nonce`. No foreign key or view leads from it to a voter. The runtime role
  may `INSERT` into it but not `SELECT`, so it cannot read its rows' system columns (transaction ids, heap
  order) either. It is read only through `governance_published_ballots` (a closed resolution's ballots)
  and `governance_ballot_receipt` (one ballot by its commitment), which filter on the transaction's
  society.
- **One vote per roll line and per unit.** `UNIQUE (tenant_id, resolution_id, roll_entry_id)` and a
  partial unique index on the unit. Casts and the close of a resolution take one advisory lock, scoped by
  society and resolution, so a second cast waits and is refused, and nothing commits after the close.
- **A participation matches its roll line** (meeting, member, unit, weight), is written only inside
  the window, and only for a membership that is `APPROVED`, read `FOR SHARE`; the database's clock sets
  `cast_at`. The two refusals the service can meet after its own checks have their own SQLSTATE so it
  answers them as the documented refusals: `23V01` for the window (participation and ballot guards) and
  `23V02` for a membership no longer approved. Every other guard raises `23514`.
- **Ballots are append-only and honest.** No update or delete, even for the owner (trigger), and a check
  constraint refuses a ballot whose commitment does not open to its option.
- **Balanced box.** A deferred constraint trigger checks at every commit that a resolution has as many
  ballots as participations, with the same total weight.
- **Frozen tally.** Written once, only for a closed resolution, only with the totals its ballots give,
  the frozen roll's weight and the outcome its pass rule and quorum give (V66); never changed.
- **Resolutions** exist only for a frozen roll (foreign key) and change only to close, once; every one has
  a pass rule, and the rule and the meeting's quorum are frozen with them (V66).

## Trust model and limits

Secrecy here means: no one can learn how a member voted from anything the system stores or shows, and
no reader of the API (members, the committee, auditors) can. It does not mean the server never sees the
choice.

- **The server sees the choice at cast time** (**[Decided 2026-12-26]** Kanha: enough for now, since it
  is never stored with the voter). The request carries the option and the nonce so the
  database can check the commitment and count without a reveal phase. Someone who can watch the running
  application or its request bodies at that moment can see who chose what. The application logs no request
  bodies today, and the body of `POST /resolutions/{id}/ballots` must never be logged. The commitment is computed on the voter's device
  and the server never makes one, so moving to a scheme where the server sees only the commitment (below)
  does not change the API's shape.
- **A database superuser can correlate.** The participation and the ballot are written in the same
  transaction, so someone with superuser access to the live database, its WAL or its backups can match
  transaction ids. The application's own role cannot. Mixing ballots in batches, or a reveal phase, would
  remove this.
- **Before the close**, a superuser could read the ballot box and see running totals; the API does not
  show them.
- **Who voted is not secret.** The committee and auditors see the participation list (turnout).
- **Small numbers reveal votes.** A unanimous result, or a roll of one or two, shows how people voted
  from the totals alone. Weights are 1 today; if weights ever differ (share-based voting), a unique
  weight would identify a ballot, so such ballots should be split into weight-1 ballots.
- **Coercion and vote-buying are out of scope.** The receipt lets a voter prove their choice to someone
  else.
- **Tampering by a superuser** (disabling triggers) is detectable rather than impossible: published
  ballots, voters checking their receipts, and audit-chain checkpoints exported outside the database
  ([audit log](audit-log.md)) make a changed or dropped ballot visible.

Stronger options, for later: a two-phase commit-reveal (the server stores only the commitment and the
voter reveals the option and nonce after the close, at the cost of unrevealed ballots), threshold-
encrypted ballots as in the archived deep-dive (dd-03), or blind-signed voting credentials with an
anonymous cast.

## Not done yet

- The resident app's voting screens, including computing the commitment on the device.
- An event to tell members the result; cancelling or amending a resolution; adjourned meetings.
- Earmarking: a capex resolution does not reserve its amount, so two open or passed resolutions can each be
  covered by the same balance (SOC-163 decision). Quotations (SOC-115) as attachments to a capex resolution.
- Linking a passed capex resolution to the payouts that spend it.
