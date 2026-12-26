# Secret, verifiable e-voting (SOC-162)

Resolutions (motions) are put to a meeting whose voter roll is frozen ([live quorum](live-quorum.md)).
Each line of the frozen roll casts one ballot per resolution: with one vote per flat that is one ballot
per flat, cast by its primary owner. The ballots are secret from members, the committee and auditors, and
verifiable (after the close anyone in the society can recompute the totals from the published ballots,
and each voter can prove their own ballot is counted). Polls ([polls](polls.md)) are separate and never
binding.

**Who a vote is secret from.** No table, log, event or API answer puts a choice next to its voter, so
members, the committee, auditors and other users of the API are never shown how someone voted (very small
or unanimous totals can still give it away). It is **not** secret from Societix's own operators: the server
sees the choice as it is cast, and someone with full database access can match a ballot to its voter. That
limit is accepted for this release; see [the trust model](#trust-model-and-limits). An app or notice that
calls the vote secret should say who it is secret from.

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

"Any member" is any authenticated user of the society (`isAuthenticated()`); casting is then decided by
the roll alone.

Create:

```json
{"title": "Repaint the building", "body": "Resolved that ...", "options": ["For", "Against", "Abstain"],
 "opensAt": "2027-01-04T04:30:00Z", "closesAt": "2027-01-04T12:30:00Z", "passRule": {"type": "SIMPLE_MAJORITY"}}
```

`opensAt` defaults to now. `closesAt` must be after `opensAt` and in the future. `passRule` is required.
The wording, options, window, pass rule and quorum never change. The answer carries `quorumRequired`, the
meeting's frozen quorum (below), and `beforePassRules`, which is `false` for every resolution put with a rule
(see [resolutions put before pass rules](#resolutions-put-before-pass-rules)).

### Pass rules

**[Decided 2026-12-26]** Kanha chose to support both a simple and a special majority.

**[Decided 2026-12-26]** Kanha: every binding resolution must have a pass rule. Every resolution is binding
(`binding: true`; polls are the non-binding kind), so `passRule` is **required**: a create without it is
`400 SOC-400-VALIDATION` naming the `passRule` field, and the database refuses a new resolution without a
complete rule. A resolution is therefore a motion,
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

### Resolutions put before pass rules

E-voting shipped (V56) before pass rules (V66), so a society may hold resolutions, open or closed, that were
put without a rule. The upgrade invents nothing for them: no rule, no quorum and no outcome.

| Field | A resolution put before pass rules | Every other resolution |
|---|---|---|
| `beforePassRules` | `true` | `false` |
| `passRule`, `quorumRequired` | `null`: none was set when it was put | always present |
| tally `result` (with its `outcome`) | `null`: the vote has totals, and nothing in Societix says whether it passed | always present |
| tally `verification.outcomeMatches` | `null`: there is no outcome to check | `true` or `false` |

`null` here never means "failed" or "not yet known". A client shows the totals and says that the resolution was
put before pass rules; what the totals decided is for the society's own minutes.

- They keep their 2 to 10 options, wording, window, ballots, totals, tally digest and audit entries unchanged.
- An open one still takes ballots and is closed as usual. Its tally gives the totals only, even when it is shaped
  like a motion.
- `GET /tally` re-checks them like any other: commitments, totals, Merkle root, digest and audit entry.
  `verified` is `true` when all of those hold.
- A close answered before the upgrade still replays under its `Idempotency-Key`, with `result` and
  `outcomeMatches` `null`.
- `beforePassRules` is set by the migration alone. No request can set it, and the database refuses a new
  resolution that carries it and any change to it, so a new resolution can never leave its rule out.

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
`result` and `outcomeMatches` are `null` only for a resolution
[put before pass rules](#resolutions-put-before-pass-rules).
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

### Errors

| Code | When |
|---|---|
| `400 SOC-400-VALIDATION` | no `passRule` (or another malformed body, such as a `numerator` or `denominator` too large for a 32-bit integer): request validation |
| `400 SOC-400-VALIDATION-RESOLUTION` | bad options or window; a pass rule that is malformed (a fraction not above one half or above one, a numerator below 1, a denominator outside 1 to 100, a fraction with only one part, a simple majority with a fraction or another base); not 2 or 3 options; option out of range; nonce or commitment not 32 bytes; the commitment does not open; `unitId` missing for a voter with several flats |
| `403 SOC-403-FORBIDDEN-BALLOT` | not an approved member (checked again under a lock when the ballot is written, so a suspension that commits during the cast counts), or not on the frozen roll (for that unit). Logged. |
| `409 SOC-409-CONFLICT-BALLOT` | the roll line already voted (logged), or the commitment is already in the box (reuse of a nonce) |
| `409 SOC-409-INVALID-TRANSITION-BALLOT` | before the window opens, after it ends, or once closed, by the server's clock or, when the ballot is written, the database's. Logged. |
| `409 SOC-409-INVALID-TRANSITION-RESOLUTION` | a resolution on a meeting whose roll is not frozen; a close before the window ends and before everyone voted; a tally or ballots before the close |
| `409 SOC-409-STALE-VERSION` | the close's `If-Match` is not the resolution's version |
| `404 SOC-404-NOT-FOUND-RESOLUTION` | no such resolution or meeting in the caller's society |

## What the database guarantees

- **Forced RLS** on all five tables; the runtime role has no `DELETE` on any of them.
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
  the frozen roll's weight and the outcome its pass rule and quorum give (V66), or no outcome for a resolution
  put before pass rules; never changed.
- **Resolutions** exist only for a frozen roll (foreign key) and change only to close, once; every one has
  a pass rule, and the rule and the meeting's quorum are frozen with them (V66). The only ones without are those
  that existed when V66 ran, marked `before_pass_rules`: a trigger refuses the mark on every insert and any
  change to it, even by the owner.

## Trust model and limits

Secrecy here means that nothing shown to a reader of the API (members, the committee, auditors), and no
query by the application's own database role, puts a choice next to its voter.

**[Decided 2026-12-27]** Kanha: for this release the vote is secret from members, the committee and
auditors, not from someone with full database access, who can match a ballot to its voter. The server
seeing the choice at cast time was accepted on 2026-12-26. The first two limits below are those two.

- **The server sees the choice at cast time** (**[Decided 2026-12-26]** Kanha: enough for now, since no
  table stores it with the voter). The request carries the option and the nonce so the
  database can check the commitment and count without a reveal phase. Someone who can watch the running
  application or its request bodies at that moment can see who chose what. The application logs no request
  bodies today, and the body of `POST /resolutions/{id}/ballots` must never be logged. The commitment is computed on the voter's device
  and the server never makes one, so moving to a scheme where the server sees only the commitment (below)
  does not change the API's shape.
- **Someone with full database access can match a ballot to its voter** (accepted for this release). The
  participation and the ballot are written in the same transaction, so someone with superuser access to the
  live database, its WAL or its backups can match transaction ids. The application's own role cannot.
  Mixing ballots in batches, or a reveal phase, would remove this.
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
- Capex resolutions with live fund balances (SOC-163).
