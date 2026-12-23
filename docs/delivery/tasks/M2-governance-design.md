# M2 — Governance design (active)

**Status:** active design. It was moved here, unchanged in meaning, from the [archived M2 spec](../../archive/modules/module-2-governance-agm.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as GOV-06
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this page and the [archived M2 spec](../../archive/modules/module-2-governance-agm.md) disagree, this page wins. The current governance code is in
open PRs: #38 (SOC-160 meeting notices, V19) and #39 (SOC-164 committee handover, V20). Neither has
merged. Their `docs/api/meetings.md` and `docs/api/committee-handover.md` are where these diagrams
will finally live.

**Superseded in the archived spec** (section numbers refer to it):

| Archive text | Status | Replaced by |
|---|---|---|
| §3 class diagram | Historical | GOV-09 diagrams below, using the PR table names |
| §3 `Notice` as an AGM-only object | Superseded | GOV-01 general notice model |
| §3 `HandoverPackage.state` (`DRAFT\|ESCROWED\|ACCEPTED`) | Superseded | GOV-09 handover states |
| §4.1 "draft minutes for approval" as the end of the flow | Extended | GOV-07 minutes record |
| §4.2 note "weight = owner share" and §9 "eligibility: owner vs tenant vs proxy" via IAM roles | Superseded | GOV-06 electorate from ownership |
| §5 `/api/v1/handover/...` routes | Superseded | PR #39 `/api/v1/committee-handovers/...` |

### GOV-01 · One notice model

Planned (SOC-166). A general `notice` (`kind ∈ {CIRCULAR, MEETING_NOTICE, MINUTES, EMERGENCY}`,
`meeting_id`, `title`, `body_markdown`, `audience`, `attachments`, `status` in `DRAFT`, `SCHEDULED`,
`PUBLISHED`, `WITHDRAWN`, `SUPERSEDED`, `publish_at`, `expires_on`, `revision`, `supersedes_id`)
and `notice_recipient` (`notice_id`, `membership_id`, `unit_id`, `first_channel`, `event_id`,
`read_at`, `acknowledged_at`). Recipients are frozen when it is published. SOC-160's meeting notice
(`governance_meeting_notice` in PR #38) becomes the `MEETING_NOTICE` kind. It keeps its append-only
record, its proof of delivery and its notice-period check. The body is Markdown rendered through an
allow-list, not raw HTML. Two notice models would mean two inboxes.

### GOV-02 · "Read" is its own delivery state

Ticket: SOC-160 (PR #38) and SOC-33. **Proposed, not decided**: GOV-02 waits for a team decision, and
nothing here is built. If it is accepted, the state precedence below applies. `master` stores a WhatsApp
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

Planned (SOC-165). `document_folder` (`parent_id`, `name`, `visibility` in `ALL_MEMBERS`, `OWNERS`,
`COMMITTEE`, `AUDITOR`) and versioned `document` (`folder_id`, `kind` in `BYLAW`, `REGISTRATION`,
`AUDIT_REPORT`, `MINUTES`, `CONTRACT`, `POLICY`, `OTHER`, `title`, `file_id`, `effective_from`,
`superseded_by`, `uploaded_by`, `version`). Files go through the file service (SOC-52). Downloads
use a short-lived, logged grant. Bylaws carry `effective_from`, so the copilot can cite the version
in force. M3's bylaw advice (SOC-180) cannot start without it.

### GOV-05 · Polls are not elections

Planned (SOC-167). A poll is a quick, non-binding opinion check (gym timings, festival budget). It
has its own `poll` (`question`, `options`, `audience`, `one_response_per`, `opens_at`, `closes_at`,
`results_visibility`, `status`) and `poll_response` (`poll_id`, `respondent_key`, `option`,
`responded_at`, `UNIQUE(tenant_id, poll_id, respondent_key)`) tables. Every poll is labelled
"non-binding" in the API and the app. Polls never use the ballot, quorum or tally machinery in the
archived spec, so a poll cannot be mistaken for a resolution.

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

The meeting-notice diagrams, drawn from the shipped tables, are in
[`docs/api/meetings.md`](../../api/meetings.md#diagrams) (PR #38). The committee and handover diagrams are in
[`docs/api/committee-handover.md`](../../api/committee-handover.md#diagrams) (PR #39).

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
