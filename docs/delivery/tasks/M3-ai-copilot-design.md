# M3 — AI copilot design (active)

**Status:** active design. It was moved here, unchanged in meaning, from the [archived M3 spec](../../archive/modules/module-3-ai-copilot.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as AI-04
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this page and the [archived M3 spec](../../archive/modules/module-3-ai-copilot.md) disagree, this page wins. The first built piece is the model
provider layer (SOC-181 part 1, [`../../api/copilot-models.md`](../../api/copilot-models.md)): Amazon Bedrock in India
(Mumbai and Hyderabad, through `in.` inference profiles), with Claude Haiku 5.5 as the default pending the product
owner's choice and OpenAI GPT-5.6 Luna as the fallback, set by configuration. A startup guard refuses models or
regions that may process outside India, and a context guard allows only `HELP` context. The user's own question text
goes to the model (in India) only masked for personal data ([Decided 2026-12-26], SOC-181 part 2b). An earlier Gemini adapter is kept on branch
`fm/soc-181-gemini-adapter`. SOC-181 part 2 adds `POST /api/v1/copilot/answers`
([`../../api/copilot-answers.md`](../../api/copilot-answers.md)): one synchronous question, retrieval from
the knowledge index scoped to the caller's readable kinds, at most one SOC-182 template picked by fixed
word rules, HELP-only context to the model, citations, and a fallback of the passages within a 2.5 s
deadline. SOC-181 part 3 adds the AI-02 conversation routes and the AI-03 ticket drafts
([`../../api/copilot-conversations.md`](../../api/copilot-conversations.md)); each turn is answered by the
`/answers` engine, asynchronously.

**Superseded in the archived spec** (section numbers refer to it):

| Archive text | Status | Replaced by |
|---|---|---|
| §1 and §2: financial Q&A as the first deliverable | Re-sequenced | AI-01: a help corpus comes first |
| §3 `DocumentChunk.source` (`LEDGER\|BYLAW\|NOTICE\|MOM\|QUOTE`) | Extended | AI-05 corpus table (adds `HELP`) |
| §3 `CopilotQuery` / `GroundedAnswer` with chunk-id citations | Superseded | AI-02 conversation and message model |
| §5 `POST /api/v1/copilot/query` and `GET /api/v1/copilot/queries/{id}` | Superseded | AI-02 routes |
| §5 roles (Committee, Treasurer only) | Superseded | AI-04 role and unit scope |
| Embedding size (1536 in the archived M3 spec and in the data model, 1024 in dd-04) | Open | It is decided in SOC-180; see the [archive README](../../archive/README.md) |

### AI-01 · Start with product help

Planned (SOC-180, SOC-181). The first index is a `HELP` corpus: how-to articles written by Societix,
with no tenant data. SOC-181's first slice answers "how do I do X" questions and links to the right
screen. Financial Q&A follows once billing data exists (SOC-101 onward). A ledger with no invoices has
nothing to answer from. The help slice also builds the evaluation harness before money data is touched.

### AI-02 · Conversations with citations and abstention

Built in SOC-181 part 3 (V71). Messages store the text encrypted, and a reply's citations as `/answers`
returns them; retention is 30 days after the last message.
- `copilot_conversation(tenant_id, id, membership_id, started_at)`.
- `copilot_message(tenant_id, conversation_id, seq, author ∈ {USER, ASSISTANT}, body,
  client_message_id, status, citations, abstained)`.
- Each citation is `{sourceKind, sourceId, version, effectiveFrom, excerptHash}`.
- API: `POST /api/v1/copilot/conversations`, then `POST /api/v1/copilot/conversations/{id}/messages`
  with `{text, clientMessageId}`. A turn is asynchronous and returns 202. Read replies with
  `GET /api/v1/copilot/conversations/{id}/messages?after`.
- A retry with the same `clientMessageId` does not create a second turn.
- With no supporting source, the reply has `abstained = true` and offers an "ask the committee"
  handoff instead of an answer.
- Conversations are kept for a set number of days by policy (PLT-13).

### AI-03 · Handoff by a confirmed ticket draft

Built in SOC-181 part 3 for the society helpdesk destination; the platform support destination waits for
a support desk. The draft is suggested by fixed rules from the member's question, not by the model. The assistant may return a ticket draft (summary and category). Only an explicit
`POST /api/v1/copilot/ticket-drafts/{id}/confirm` creates a ticket. There are two destinations:

| Who asks | Destination |
|---|---|
| Society admin with a product problem | Platform support ticket to the Societix team |
| Resident with a society problem | Society helpdesk ticket (SOC-220, SOC-221) |

The conversation is stored separately with its own access control. It is never pasted into the ticket.

### AI-04 · Read-only and role-scoped, in writing

Ticket: SOC-181 / SOC-182.
1. Retrieval filters by the caller's role and unit scope (SOC-19). A resident sees only their own
   unit's dues and documents open to all members.
2. No tool can write. Every SOC-182 query template is a SELECT-only view run under the runtime role,
   with RLS in force.
3. Answers redact other members' names and phone numbers unless the caller holds a committee role.
4. Every turn writes one `access_log` row (SOC-144), and only one however often the turn is tried (V71).
5. A test downgrades the caller's role mid-conversation and checks the next answer narrows at once.

### AI-05 · Corpus sources must exist, be versioned and honour deletion

Ticket: SOC-180. Each corpus kind has an owning table, a version or effective date, and a re-index
trigger. The trigger is an outbox event on publish or supersede, registered in SOC-24.

| Kind | Owning record | Version / effective date | Status |
|---|---|---|---|
| `HELP` | Societix-authored help articles in the repo | Article revision | Planned (SOC-180) |
| `LEDGER` | Ledger transactions and entries (SOC-100), invoices later (SOC-101) | Posting date, accounting period | Ledger built; invoices planned |
| `BYLAW` | Document repository, kind `BYLAW` (SOC-165) | `version`, `effective_from` | Planned (SOC-165) |
| `NOTICE` | `notice` (SOC-166); meeting notices from SOC-160 | `revision`, publish time | Planned (SOC-166); SOC-160 in PR #38 |
| `MOM` | `minutes` (SOC-168) | `revision`, confirmed at | Planned (SOC-168) |
| `QUOTE` | Quotations (SOC-115) | Quotation revision | Planned (SOC-115) |

- A deleted source, or one covered by a DPDP erasure, removes its chunks within 24 hours. A
  superseded source removes them or flags them as superseded within 24 hours.
- A DPDP erasure (SOC-143) cascades to embeddings.
- SOC-180 is blocked on SOC-165 for `BYLAW`.

## Do-not-copy rules

- **DNC-07:** tenant data does not go to third-party dashboards or arbitrary email addresses.
  Copilot exports, if any, are links to role-checked downloads.
- **DNC-13:** the assistant never raises a ticket by itself and never embeds the conversation in it.
  The user confirms a draft; the conversation stays separate.
- **DNC-16:** society Q&A waits for the records it answers from. Help comes first; money, bylaw and
  minutes answers follow their source tables.
