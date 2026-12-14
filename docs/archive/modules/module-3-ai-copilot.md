# M3 — AI Committee Copilot

**Document:** SOC-DOC-M3 · **BRD FRs:** FR-3.1 … FR-3.4

> Anchors: [Architecture](../01-architecture.md) · [Glossary](../glossary.md) ·
> [Data model](../03-data-model.md) · [API spec](../04-api-specification.md) ·
> Deep dive: [dd-04 AI Copilot / RAG](../deep-dives/dd-04-ai-copilot-rag.md).

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (December 2026) changed parts of this design. Item ids such as AI-04
point to the register in [`../../reviews/nobrokerhood-comparison-changes.md`](../../reviews/nobrokerhood-comparison-changes.md).
Where this section and the text below disagree, this section wins. Nothing here is built yet: the
`copilot` package is empty.

**Superseded below:**

| Archive text | Status | Replaced by |
|---|---|---|
| §1 and §2: financial Q&A as the first deliverable | Re-sequenced | AI-01: a help corpus comes first |
| §3 `DocumentChunk.source` (`LEDGER\|BYLAW\|NOTICE\|MOM\|QUOTE`) | Extended | AI-05 corpus table (adds `HELP`) |
| §3 `CopilotQuery` / `GroundedAnswer` with chunk-id citations | Superseded | AI-02 conversation and message model |
| §5 `POST /api/v1/copilot/query` and `GET /api/v1/copilot/queries/{id}` | Superseded | AI-02 routes |
| §5 roles (Committee, Treasurer only) | Superseded | AI-04 role and unit scope |
| Embedding size (1536 here and in the data model, 1024 in dd-04) | Resolved elsewhere | The contradictions table in [archive README](../README.md) |

### AI-01 · Start with product help

Planned (SOC-180, SOC-181). The first index is a `HELP` corpus: how-to articles written by Societix,
with no tenant data. SOC-181's first slice answers "how do I do X" questions and links to the right
screen. Financial Q&A follows once billing data exists (SOC-101 onward). A ledger with no invoices has
nothing to answer from. The help slice also builds the evaluation harness before money data is touched.

### AI-02 · Conversations with citations and abstention

Planned (SOC-181).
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

Planned (SOC-181). The assistant may return a ticket draft (summary and category). Only an explicit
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
4. Every turn writes an `access_log` row (SOC-144).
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

- A superseded or deleted source removes or flags its chunks within 24 hours.
- A DPDP erasure (SOC-143) cascades to embeddings.
- SOC-180 is blocked on SOC-165 for `BYLAW`.

## Do-not-copy rules

- **DNC-07:** tenant data does not go to third-party dashboards or arbitrary email addresses.
  Copilot exports, if any, are links to role-checked downloads.
- **DNC-13:** the assistant never raises a ticket by itself and never embeds the conversation in it.
  The user confirms a draft; the conversation stays separate.
- **DNC-16:** society Q&A waits for the records it answers from. Help comes first; money, bylaw and
  minutes answers follow their source tables.

## 1. Purpose & scope

M3 is a **grounded** retrieval-augmented assistant for committee officers. It answers
natural-language questions over the society's own financials and documents, synthesizes draft
**Minutes of Meeting** from notes, flags **state-bylaw conflicts**, and turns a pile of vendor quote
PDFs into a comparable **tender matrix**. Every answer is grounded in retrieved context
(ledger rows, bylaws, notices, MoM, quotes) via **pgvector** — M3 does not free-associate.

**Guardrails.** M3 is **read-mostly**: it produces *drafts and analyses for human approval*, never
posts to the ledger or finalizes a resolution. Retrieval is strictly tenant-scoped (RLS) and respects
M5 masking — the copilot cannot surface PII a resident has masked. The LLM provider is abstracted
(`claude-sonnet-5-5` default per the canonical stack); no resident data is used to train models.

**Out of scope:** autonomous financial actions, legal advice (it *advises on conflicts*, flags for
human review), and anything requiring data outside the tenant's own corpus.

## 2. Functional requirements (traceability)

| FR-id | Requirement | Notes |
|---|---|---|
| FR-3.1 | Natural-Language Analytics | e.g. "compare generator diesel expenses Q2 2025 vs Q2 2026", "list units over 60 days overdue" — grounded in the M1 ledger |
| FR-3.2 | Automated MoM | synthesize voice/bulleted notes → legally compliant AGM/EGM draft minutes (feeds M2) |
| FR-3.3 | State Bylaw Conflict Advisor | pet policies, EV charger rights, tenant move-in caps vs state act |
| FR-3.4 | Tender Comparison Matrix | ingest unstructured vendor PDF quotes → comparative cost/scope/SLA table |

## 3. Domain model

M3 owns little durable state of its own — mainly **embeddings** and **query/draft artifacts**. Its
source-of-truth corpora live in M1/M2 and the bylaw library. See
[dd-04](../deep-dives/dd-04-ai-copilot-rag.md) for the chunking/embedding pipeline and
[`../03-data-model.md`](../03-data-model.md) for the pgvector schema.

```mermaid
classDiagram
    class DocumentChunk {
      +uuid id
      +enum source // LEDGER|BYLAW|NOTICE|MOM|QUOTE
      +text content
      +vector embedding  // pgvector
    }
    class CopilotQuery {
      +uuid id
      +text question
      +enum kind // ANALYTICS|MOM|BYLAW|TENDER
    }
    class GroundedAnswer {
      +text answer
      +uuid[] citations // chunk ids
      +float confidence
    }
    class MoMDraft {
      +uuid meetingId
      +enum status // DRAFT|APPROVED
    }
    class TenderMatrix {
      +uuid tenderId
      +json rows // vendor x {cost,scope,sla}
    }
    CopilotQuery "1" --> "1" GroundedAnswer
    GroundedAnswer "*" --> "*" DocumentChunk : cites
    CopilotQuery ..> MoMDraft : kind=MOM
    CopilotQuery ..> TenderMatrix : kind=TENDER
```

## 4. Key workflows

### 4.1 RAG query flow (FR-3.1 / FR-3.3)

```mermaid
sequenceDiagram
    participant U as Committee Officer
    participant M3 as AI Copilot (M3)
    participant RC as Redis cache
    participant PG as pgvector (RLS)
    participant LLM as LLM Provider
    U->>M3: NL question ("diesel Q2'25 vs Q2'26")
    M3->>RC: check result cache (tenant-scoped key)
    alt cache hit
        RC-->>U: cached grounded answer
    else miss
        M3->>M3: embed question
        M3->>PG: vector search (SET app.tenant_id) over ledger/bylaw chunks
        PG-->>M3: top-k chunks (tenant-only, M5-masked)
        M3->>LLM: prompt = question + retrieved context + citation instruction
        LLM-->>M3: grounded answer + citations
        M3->>M3: verify every claim maps to a chunk; else "insufficient data"
        M3->>RC: cache (TTL)
        M3-->>U: answer with citations
    end
```

Target end-to-end latency **< 2.5 s** (BRD NFR) via pre-computed embeddings + Redis result cache; see
[Architecture §7](../01-architecture.md#7-nfr--design-mapping-brd-10) and
[dd-04](../deep-dives/dd-04-ai-copilot-rag.md).

### 4.2 Draft MoM / tender matrix (FR-3.2 / FR-3.4)

```mermaid
stateDiagram-v2
    [*] --> Ingested: notes / voice OR vendor PDFs uploaded
    Ingested --> Structured: transcribe + chunk + extract
    Structured --> Drafted: LLM synthesizes MoM / tender matrix
    Drafted --> HumanReview: officer edits
    HumanReview --> Approved: Secretary approves
    HumanReview --> Drafted: request changes
    Approved --> [*]: MoM → M2 record / matrix attached to tender
```

## 5. APIs

Full conventions in [`../04-api-specification.md`](../04-api-specification.md).

| Method | Path | Purpose | Roles |
|---|---|---|---|
| POST | `/api/v1/copilot/query` | Ask an NL analytics/bylaw question | Committee, Treasurer |
| POST | `/api/v1/copilot/mom` | Synthesize draft MoM from notes/voice | Secretary |
| POST | `/api/v1/copilot/tenders/{id}/matrix` | Build tender comparison matrix from quote PDFs | Committee |
| GET | `/api/v1/copilot/queries/{id}` | Retrieve a grounded answer + citations | requester |
| POST | `/api/v1/copilot/reindex` | Rebuild embeddings for a corpus | Platform admin |

## 6. Events

M3 is primarily a **consumer** that keeps its index fresh and an on-demand query service.

**Consumes:** `billing.invoice.raised`, `payment.settled` (re-embed affected ledger slices), M2 MoM
and notice updates (re-index), plus tender-upload signals.
**Produces:** `audit.action.recorded` (every query, draft, and reindex is auditable — who asked what).

## 7. Acceptance criteria

- **FR-3.1** — *Given* "list units over 60 days overdue", *When* asked, *Then* the answer matches the
  M1 defaulter data exactly, cites the ledger rows, and returns in < 2.5 s (cached or warm index).
- **Grounding** — *Given* a question with no supporting context in the tenant corpus, *When* asked,
  *Then* M3 answers "insufficient data" rather than hallucinating, and never cites another tenant.
- **FR-3.2** — *Given* bulleted/voice AGM notes, *When* MoM is generated, *Then* the draft follows the
  statutory MoM structure and remains in `DRAFT` until a human approves (never auto-finalized into M2).
- **FR-3.3** — *Given* a proposed pet/EV/tenant-cap policy, *When* checked, *Then* M3 flags any clause
  conflicting with the applicable state act and cites the bylaw/act passage.
- **FR-3.4** — *Given* 3 unstructured vendor quote PDFs, *When* a matrix is requested, *Then* M3
  produces a cost/scope/SLA table with one row per vendor and notes any missing fields.

## 8. Edge cases & failure modes

- **Stale index:** a query after a ledger change but before re-embedding must not silently use stale
  data for financial figures — financial answers read authoritative M1 numbers, with embeddings used
  for retrieval/navigation.
- **LLM provider outage/timeout:** degrade gracefully (return retrieved context + "AI summary
  unavailable"); never block an officer's read of raw data.
- **Prompt injection via uploaded PDFs/notes:** treat ingested content as untrusted data, not
  instructions; sanitize and sandbox extraction.
- **Cross-tenant leakage:** retrieval runs under RLS with `app.tenant_id`; a bug here is a Sev-1.
- **Masked PII:** M5-masked fields must not appear in retrieved chunks or answers.

## 9. Dependencies

- **Internal:** M1 (ledger corpus + authoritative figures), M2 (notices/MoM corpus, MoM sink),
  M5 (masking rules on retrieval), Audit (query trail), IAM (officer scoping).
- **External:** LLM provider (abstracted), pgvector (PostgreSQL extension), object storage (quote PDFs).

## 10. Open questions

- Voice transcription: provider choice and Indian-language coverage for MoM intake?
- Confidence threshold below which M3 refuses to answer vs returns caveated output?
- Bylaw corpus provenance and update cadence (who curates per-state acts)?
- Retention/audit policy for copilot queries that contain sensitive financial detail.
