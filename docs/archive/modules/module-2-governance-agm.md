# M2 — Statutory Governance & e-AGMs

**Document:** SOC-DOC-M2 · **BRD FRs:** FR-2.1 … FR-2.4

> Anchors: [Architecture](../01-architecture.md) · [Glossary](../glossary.md) ·
> [Data model](../03-data-model.md) · [API spec](../04-api-specification.md) ·
> Deep dive: [dd-03 Cryptographic e-Voting](../deep-dives/dd-03-crypto-evoting.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as GOV-06
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this section and the text below disagree, this section wins. The current governance code is in
open PRs: #38 (SOC-160 meeting notices, V19) and #39 (SOC-164 committee handover, V20). Neither has
merged. Their `docs/api/meetings.md` and `docs/api/committee-handover.md` are where these diagrams
will finally live.

**Superseded below:**

| Archive text | Status | Replaced by |
|---|---|---|
| §3 class diagram | Historical | GOV-09 diagrams below, using the PR table names |
| §3 `Notice` as an AGM-only object | Superseded | GOV-01 general notice model |
| §3 `HandoverPackage.state` (`DRAFT\|ESCROWED\|ACCEPTED`) | Superseded | GOV-09 handover states |
| §4.1 "draft minutes for approval" as the end of the flow | Extended | GOV-07 minutes record |
| §4.2 note "weight = owner share" and §9 "eligibility: owner vs tenant vs proxy" via IAM roles | Superseded | GOV-06 electorate from ownership |
| §5 `/api/v1/handover/...` routes | Superseded | PR #39 `/api/v1/committee-handovers/...` |

### GOV-01 · One notice model

Planned (SOC-166). A general `notice` with `kind ∈ {CIRCULAR, MEETING_NOTICE, MINUTES, EMERGENCY}`,
audience (all, blocks, roles or units), attachments, status (`DRAFT`, `SCHEDULED`, `PUBLISHED`,
`WITHDRAWN`, `SUPERSEDED`), expiry, revision and corrections. Recipients are frozen when it is
published. SOC-160's meeting notice (`governance_meeting_notice` in PR #38) becomes the
`MEETING_NOTICE` kind. It keeps its append-only record, its proof of delivery and its notice-period
check. The body is Markdown rendered through an allow-list, not raw HTML. Two notice models would mean
two inboxes.

### GOV-02 · "Read" is its own delivery state

Ticket: SOC-160 (PR #38) and SOC-33. Planned, not built. `master` stores a WhatsApp
"read" callback as `DELIVERED` in `notification_delivery_attempt`, which PR #38 reads. PR #41 (SOC-31)
does the same for Twilio. Evidence stored that way cannot be split again.
- Add `READ` as a distinct state. State precedence is
  `READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN`. A `failed` callback after `SENT` or
  `ACCEPTED` is applied and still starts the channel fallback. It never replaces `DELIVERED` or `READ`.
- Add `read_at` to notice recipients and to `resident_notification`. V10 is merged, so the
  `resident_notification` column needs a new migration (V23 or later).
- The proof endpoint reports, per recipient, `delivered_at`, `read_at` and the channel.
- Legal proof is delivery to the member's registered channel, not reading it (inferred; confirm with
  counsel). `read_at` is supporting evidence only.

The archive `DeliveryReceipt.status` already had `READ`; `notification_delivery_attempt` (V14)
does not have it.

### GOV-03 · Committee posts, delegation and a public roster

Planned (SOC-169). PR #39's `committee_term_seat.role` is the access role (`SECRETARY`, `TREASURER`,
`COMMITTEE_MEMBER`). Add a free-text `post_title` (for example "Chairman" or "Joint Secretary") that
grants nothing. Add a `CHAIRMAN` role only if it needs its own permissions. Add `delegation(tenant_id,
from_membership_id, to_membership_id, role, valid_during, reason)` for leave cover. Publish the current
seats to all members through `GET /api/v1/committee`.

### GOV-04 · Society document repository

Planned (SOC-165). Folders with visibility (`ALL_MEMBERS`, `OWNERS`, `COMMITTEE`, `AUDITOR`) and
versioned documents (`BYLAW`, `REGISTRATION`, `AUDIT_REPORT`, `MINUTES`, `CONTRACT`, `POLICY`,
`OTHER`). Files go through the file service (SOC-52). Downloads use a short-lived, logged grant.
Bylaws carry `effective_from`, so the copilot can cite the version in force. M3's bylaw advice
(SOC-180) cannot start without it.

### GOV-05 · Polls are not elections

Planned (SOC-167). A poll is a quick, non-binding opinion check (gym timings, festival budget). It
has its own `poll` and `poll_response` tables, one response per member or per unit, and a results
visibility setting. Every poll is labelled "non-binding" in the API and the app. Polls never use the
ballot, quorum or tally machinery below, so a poll cannot be mistaken for a resolution.

### GOV-06 · The electorate comes from ownership, not roles

Ticket: SOC-161 / SOC-162, both depending on SOC-17. Today `OWNER` is a role and `unit_occupancy`
mixes owning with living in a unit. A vote counted from roles cannot be defended (inferred).
- The electorate is the unit ownership rows (SOC-17) valid on a record date.
- Co-owners share one vote per unit. Where the bylaw says so, the first-named owner votes instead.
- `voter_roll(tenant_id, meeting_id, unit_id, eligible_membership_ids, weight, frozen_at)` is frozen
  when the notice is issued.
- `proxy_authorisation(tenant_id, meeting_id, unit_id, grantor, proxy_membership_id, document_id,
  validated_by)` records each proxy.

### GOV-07 · Minutes as a versioned record

Planned (SOC-168). `minutes(tenant_id, id, meeting_id, revision, body_markdown, status ∈ {DRAFT,
CIRCULATED, CONFIRMED}, confirmed_at_meeting_id, document_id)`. The AI draft (SOC-183) lands here as
`DRAFT`. Minutes circulate as a `MINUTES` notice (GOV-01). Confirmation at the next meeting freezes
them and files a copy in the document repository (GOV-04).

### GOV-09 · Current diagrams

Table names follow PRs #38 and #39. Planned tables are marked.

```mermaid
classDiagram
    class governance_meeting {
      +uuid id
      +text meeting_type
      +int required_notice_days
    }
    class governance_meeting_notice {
      +uuid id
      +uuid meeting_id
      +int recipient_count
    }
    class governance_notice_recipient {
      +uuid notice_id
      +uuid resident_id
      +text first_channel
      +timestamptz read_at_planned
    }
    class committee_term {
      +uuid id
      +text status
    }
    class committee_term_seat {
      +uuid membership_id
      +text role
      +text post_title_planned
    }
    class committee_handover {
      +uuid id
      +text status
    }
    class committee_handover_pack {
      +int version
      +text content_sha256
    }
    governance_meeting "1" --> "0..1" governance_meeting_notice
    governance_meeting_notice "1" --> "*" governance_notice_recipient
    committee_term "1" --> "*" committee_term_seat
    committee_handover "*" --> "1" committee_term : outgoing term
    committee_handover "*" --> "1" committee_term : incoming term
    committee_handover "1" --> "*" committee_handover_pack
```

Handover states (PR #39, `committee_handover.status`):

```mermaid
stateDiagram-v2
    [*] --> DRAFT: outgoing secretary starts a handover
    DRAFT --> TRANSFERRED: outgoing secretary transfers
    DRAFT --> CANCELLED: outgoing secretary cancels
    TRANSFERRED --> ACKNOWLEDGED: incoming committee acknowledges
    ACKNOWLEDGED --> [*]
    CANCELLED --> [*]
```

Committee term states (PR #39, `committee_term.status`):

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: sitting committee recorded once
    [*] --> PROPOSED: incoming committee named in a handover
    PROPOSED --> ACTIVE: handover transferred
    PROPOSED --> WITHDRAWN: handover cancelled
    ACTIVE --> ENDED: handover transferred to the next term
    ENDED --> [*]
    WITHDRAWN --> [*]
```

## Do-not-copy rules

- **DNC-10:** only the committee sends notices. Vendors never message residents through Societix.
- **DNC-16:** shared records come first. Voting waits for the ownership electorate (SOC-17), and
  governance breadth (polls, events) never runs ahead of the identity and money core.

## 1. Purpose & scope

M2 makes a society's statutory governance defensible in court. It issues legally compliant AGM/EGM
notices with verifiable **proof-of-delivery**, runs a **real-time quorum engine** that weighs live
attendees against statutory thresholds, conducts **cryptographic secret ballots** with an immutable
audit trail (elections and capex resolutions), and manages the **committee handover escrow** that
transfers contracts, bank signatory resolutions, and open tickets between outgoing and incoming
committees.

**Out of scope:** drafting bylaws (M3 advises on conflicts), legal filing of returns, and dispute
adjudication. M2 produces evidence; it does not render legal judgement.

## 2. Functional requirements (traceability)

| FR-id | Requirement | Notes |
|---|---|---|
| FR-2.1 | Digital Notice Registry | statutory AGM notices; verifiable proof-of-delivery via WhatsApp + email; **14/21-day** notice periods enforced |
| FR-2.2 | Real-time Quorum Engine | dynamic active-attendee voting weight; owners vs validated proxies; vs statutory thresholds |
| FR-2.3 | Cryptographic Secret Balloting | tamper-proof, immutable crypto audit trail — elections & capex — see [dd-03](../deep-dives/dd-03-crypto-evoting.md) |
| FR-2.4 | Committee Handover Escrow | transfer vendor contracts, bank signatory resolutions, pending tickets between committees |

## 3. Domain model

Key aggregates: **Meeting** (AGM/EGM with its notice window), **Notice** + **DeliveryReceipt**
(proof-of-delivery), **Resolution** (motion, with type election/capex/ordinary), **Ballot** (sealed
cryptographic vote), **AttendeeSession** (live quorum weight), and **HandoverPackage**.

> **Historical.** The class diagram below predates PRs #38 and #39. See GOV-09 in
> [Review deltas](#review-deltas-nobrokerhood-comparison-2026-12) for the current names.

```mermaid
classDiagram
    class Meeting {
      +uuid id
      +enum type // AGM|EGM
      +datetime scheduledAt
      +int noticeDays // 14 or 21
    }
    class Notice {
      +uuid id
      +date issuedOn
      +enum channel // WHATSAPP|EMAIL
    }
    class DeliveryReceipt {
      +string recipient
      +enum status // SENT|DELIVERED|READ|FAILED
      +datetime at
    }
    class Resolution {
      +uuid id
      +enum kind // ELECTION|CAPEX|ORDINARY
      +decimal passThreshold
    }
    class AttendeeSession {
      +uuid ownerId
      +decimal votingWeight
      +bool isProxy
      +bool validated
    }
    class Ballot {
      +bytes sealedVote
      +string nullifier
    }
    class HandoverPackage {
      +enum state // DRAFT|ESCROWED|ACCEPTED
    }
    Meeting "1" --> "*" Notice
    Notice "1" --> "*" DeliveryReceipt
    Meeting "1" --> "*" Resolution
    Resolution "1" --> "*" Ballot
    Meeting "1" --> "*" AttendeeSession
    Meeting "1" --> "0..1" HandoverPackage
```

Full schema in [`../03-data-model.md`](../03-data-model.md); the ballot sealing/tally scheme is in
[dd-03](../deep-dives/dd-03-crypto-evoting.md).

## 4. Key workflows

### 4.1 AGM lifecycle — notice → quorum → ballot → tally → MoM

```mermaid
sequenceDiagram
    participant SEC as Secretary
    participant M2 as Governance (M2)
    participant NOTIF as Notification
    participant OWN as Owners / Proxies
    participant M3 as AI Copilot
    SEC->>M2: schedule AGM (set 14/21-day notice)
    M2->>M2: validate notice window vs statutory minimum
    M2->>NOTIF: issue notices (WhatsApp + email)
    NOTIF-->>M2: delivery receipts (proof-of-delivery)
    Note over M2: meeting opens
    OWN->>M2: join (owner) / present validated proxy
    M2->>M2: quorum engine recomputes live weight
    alt quorum met vs threshold
        M2->>OWN: open secret ballot per resolution
        OWN->>M2: cast sealed ballot (emit agm.vote.cast)
        M2->>M2: tally (crypto-verifiable) when voting closes
        M2->>M3: send transcript/notes for draft MoM
        M3-->>SEC: draft minutes for approval
    else quorum not met
        M2->>SEC: adjourn / reconvene per bylaw
    end
```

### 4.2 Quorum / voting-weight logic (FR-2.2)

```mermaid
stateDiagram-v2
    [*] --> Collecting
    Collecting --> QuorumMet: Σ(validated attendee weight) ≥ statutory threshold
    Collecting --> QuorumShort: below threshold at scheduled time
    QuorumMet --> Collecting: attendee leaves → weight drops below
    QuorumShort --> Adjourned: grace window elapses
    QuorumMet --> VotingOpen: Secretary opens resolution
    VotingOpen --> Tallying: voting window closes
    Tallying --> [*]
    note right of Collecting: weight = owner share;\nproxies counted only if validated\nand within per-proxy cap
```

Voting weight follows the state act (e.g. Karnataka KAOA weightages); proxies count only when
validated and within statutory per-proxy caps; quorum is recomputed on every join/leave event.

## 5. APIs

Full conventions in [`../04-api-specification.md`](../04-api-specification.md).

| Method | Path | Purpose | Roles |
|---|---|---|---|
| POST | `/api/v1/meetings` | Schedule an AGM/EGM | Secretary |
| POST | `/api/v1/meetings/{id}/notices` | Issue statutory notices | Secretary |
| GET | `/api/v1/meetings/{id}/notices/proof` | Proof-of-delivery report | Secretary, Auditor |
| GET | `/api/v1/meetings/{id}/quorum` | Live quorum/weight snapshot | Secretary, Committee |
| POST | `/api/v1/meetings/{id}/attendance` | Join / register validated proxy | Owner, Proxy |
| POST | `/api/v1/resolutions/{id}/ballots` | Cast a sealed secret ballot | Owner (eligible) |
| GET | `/api/v1/resolutions/{id}/result` | Verifiable tally after close | All members |
| POST | `/api/v1/handover/{meetingId}` | Create committee handover escrow | Secretary (outgoing) |
| POST | `/api/v1/handover/{id}/accept` | Accept handover | Secretary (incoming) |

## 6. Events

From the [topic catalogue](../01-architecture.md#5-event-driven-topology):

**Produces:** `agm.vote.cast` (→ Tally + Audit), `audit.action.recorded` (notices, quorum changes,
handover transitions).
**Consumes:** notification delivery receipts (proof-of-delivery); reads M1 fund balances for capex
resolutions.

## 7. Acceptance criteria

- **FR-2.1 / 14-21 day notice** — *Given* an AGM scheduled with fewer than the statutory minimum
  (14 or 21 days per resolution type), *When* the Secretary tries to issue notices, *Then* the system
  blocks it; *and* for a valid notice, every recipient yields a stored proof-of-delivery record.
- **FR-2.2** — *Given* a live meeting, *When* an owner/validated proxy joins or leaves, *Then* quorum
  weight recomputes within the same session and the pass/short status flips deterministically against
  the statutory threshold; unvalidated proxies contribute zero weight.
- **FR-2.3** — *Given* a closed election, *When* the tally is produced, *Then* it is reproducible from
  the immutable ballot log, no ballot links to a voter identity, and double-voting is prevented via
  per-voter nullifiers (see [dd-03](../deep-dives/dd-03-crypto-evoting.md)).
- **FR-2.4** — *Given* an accepted handover, *When* complete, *Then* all vendor contracts, bank
  signatory resolutions, and open tickets transfer atomically to the incoming committee with an audit
  record; a partial accept is impossible.

## 8. Edge cases & failure modes

- **Quorum lost mid-vote:** voting on open resolutions is suspended if weight drops below threshold;
  bylaw-driven adjournment rules apply.
- **Proxy cap breach:** a proxy exceeding the statutory per-holder cap is rejected at validation.
- **Duplicate ballot / double vote:** nullifier uniqueness rejects the second attempt; `agm.vote.cast`
  consumers are idempotent.
- **Notice delivery failure:** failed WhatsApp/email falls back per the notification cascade; the
  failure itself is recorded (absence of delivery is evidence too).
- **Clock skew on voting windows:** server-authoritative open/close timestamps, not client clocks.
- **Handover disputes:** escrow stays in `ESCROWED` until incoming committee accepts; nothing is
  silently dropped.

## 9. Dependencies

- **Internal:** M1 (fund balances for capex resolutions), M3 (draft MoM from meeting notes),
  Notification (notice fan-out + receipts), Audit (immutable governance trail), IAM (eligibility:
  owner vs tenant vs proxy).
- **External:** WhatsApp + email providers (proof-of-delivery); state cooperative act parameters
  (notice periods, quorum, proxy caps).

## 10. Open questions

- Which states' quorum/weight/notice tables are in v1, and config vs code for updates?
- Proxy validation: digital signature, OTP, or committee manual approval — what is legally sufficient?
- e-voting key custody and the verifiability guarantees — finalized in [dd-03](../deep-dives/dd-03-crypto-evoting.md)?
- Hybrid (in-person + online) meetings: how is physical attendance folded into the live quorum weight?
