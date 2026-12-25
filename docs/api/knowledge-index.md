# Knowledge index API

SOC-180 enables pgvector and builds the index the copilot searches (AI-01, AI-05 in
[the M3 design](../delivery/tasks/M3-ai-copilot-design.md)). It holds two kinds of rows:

- **HELP**: short how-to articles written by Societix. They are platform rows with `tenant_id` NULL,
  shared by every society, and written only by platform migrations (V50 adds the first four).
- **Society sources**: one society's records cut into chunks, visible only to that society.

The endpoint needs a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md), SOC-13). Errors use
`application/problem+json`.

| Method | Path | Role | Result |
|---|---|---|---|
| `GET` | `/api/v1/copilot/knowledge/search?q=&limit=5` | any approved member: `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT`, `GUARD` or `AUDITOR` | `200`, `{items}`, most similar first |

- `q` is required, 2 to 500 characters after trimming. `limit` is 1 to 20, default 5. Anything else is
  `400` with code `SOC-400-VALIDATION-KNOWLEDGE`.
- A question made only of stop words ("how do I") has no embedding and returns no items.
- Results come only from the source kinds the caller's roles may read (see "Readers" in the corpus
  table): a `TENANT` or `GUARD` gets HELP chunks and never a LEDGER chunk. The kind filter runs in
  the query before ordering and `limit`, so the limit fills from the kinds the caller may read.
- Results are the caller's society's chunks plus HELP chunks. Deleted and superseded sources, and
  chunks cut from an older text of a source, are never returned.

```json
{
  "items": [
    {
      "sourceKind": "HELP",
      "sourceId": "6b0c3f1e-5a8d-4e27-9a51-180000000001",
      "sourceRef": "help/approve-a-member",
      "title": "How to approve a new member",
      "version": 1,
      "effectiveFrom": "2026-12-25",
      "excerpt": "When a resident asks to join your society, the request waits in the membership queue. ...",
      "score": 0.4123
    }
  ]
}
```

`score` is the cosine similarity between the question and the chunk (1 is identical), rounded to four
places. It ranks results; it is not a confidence and must not be shown as one.

## Tables (V50)

| Table | Holds |
|---|---|
| `knowledge_source` | One version of one source: `source_kind`, `source_ref` (the owning record's handle), `title`, `body`, `body_sha256` (set by a trigger), `version`, `effective_from`, `superseded_at`, `deleted_at` |
| `knowledge_chunk` | One chunk of one source version: `source_sha256` (the text it was cut from), `ordinal`, `content`, `embedding vector(1024)`; HNSW index with `vector_cosine_ops` |

Row-level security is forced on both tables:

- **Read**: `tenant_id IS NULL OR tenant_id = app.tenant_id`, so every society reads HELP and its own
  rows, and a request with no or a malformed society reads only HELP.
- **Insert, update, delete** by the runtime role: only `tenant_id = app.tenant_id`. A NULL row never
  passes, so the runtime role cannot add, change or remove a HELP article or chunk.
- The runtime role may update only `superseded_at`, `deleted_at` and `body` on `knowledge_source`, and
  cannot delete or truncate a source.
- A society chunk's key `(tenant_id, source_id)` references its source's `(tenant_id, id)`, so a chunk
  can never point at another society's source or at a HELP source.

## Corpus kinds

| Kind | Owning record | Version or effective date | Re-index trigger | Indexed | Readers |
|---|---|---|---|---|---|
| `HELP` | `knowledge_source` rows from platform migrations (`source_ref` `help/<slug>`) | `version` = article revision | Application start-up (`KnowledgeHelpIndexer`) after a migration adds or supersedes an article | Yes | Every approved member |
| `LEDGER` | Ledger transactions and entries (SOC-100); invoices later (SOC-101) | `effective_from` = period end; `version` per summary | `KnowledgeIndexService.indexSocietySource` (no ledger summary job yet; SOC-181 adds one) | Yes, through the service | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` (the financial statement readers) |
| `BYLAW` | Document repository, kind `BYLAW` (SOC-165) | `version`, `effective_from` | Outbox event on publish or supersede (SOC-24), when SOC-165 exists | No: waits on SOC-165 | None until its store wires its authorization |
| `NOTICE` | `notice` (SOC-166); meeting notices (SOC-160) | `revision`, publish time | Outbox event on publish, when SOC-166 exists | No: waits on SOC-166 | None until its store wires its authorization |
| `MOM` | `minutes` (SOC-168) | `revision`, confirmed at | Outbox event on confirmation, when SOC-168 exists | No: waits on SOC-168 | None until its store wires its authorization |
| `QUOTE` | Quotations (SOC-115) | Quotation revision | Outbox event on a new revision, when SOC-115 exists | No: waits on SOC-115 | None until its store wires its authorization |

The service refuses to index `HELP` (platform migrations only) and the four kinds that have no store
yet. Each owning ticket adds its trigger and calls the service; the schema needs no change.
`KnowledgeSourceKind` holds each kind's readers; a kind with no store has none, so its owning ticket
sets them with its authorization. `ACCOUNTANT` is not admitted to the endpoint today, so the LEDGER
readers who reach search are `TREASURER`, `SECRETARY` and `AUDITOR`.

## Embeddings and the 1024 dimension

`KnowledgeEmbedder` turns text into a unit-length `float[1024]`. The default is
`HashingKnowledgeEmbedder`: it folds accents, lower-cases, drops stop words and a plural `s`, and hashes
each word and each word pair into one of 1024 signed buckets, then normalises the vector. It is
deterministic, makes no network call and needs no API key, so tests and local development index and
search the same way everywhere. It matches words, not meaning.

The column is `vector(1024)`, the size `dd-04` proposed, which settles the open item in
[the archive notes](../archive/README.md). The real provider is chosen later by the product owner.
Switching provider means:

1. a new `KnowledgeEmbedder` bean,
2. a re-index of every chunk (vectors from two models cannot be compared): delete the chunks and let
   the start-up indexer and the society re-index triggers rebuild them,
3. and, only if the new model's size is not 1024, a new migration that changes the column and rebuilds
   the HNSW index.

No society text leaves the database today. A provider that runs outside Societix is a data processor
for society records and needs the privacy review (DNC-07) before it is enabled.

## How HELP chunks are written

HELP articles are inserted by a migration, as the migration owner, without embeddings: the embedder
runs in the application. At start-up, `KnowledgeHelpIndexer`:

1. calls `knowledge_prune_help_chunks()`, which deletes HELP chunks whose source is deleted,
   superseded or whose text changed (their `source_sha256` no longer matches);
2. for each current HELP source without chunks for its present text, cuts it into sentence chunks,
   embeds them and calls `knowledge_store_help_chunk(source_id, source_sha256, ordinal, content,
   embedding)` once per chunk, all in one transaction per source.

Both functions are `SECURITY DEFINER`, owned by the migration owner, and the only path from the
application to NULL-tenant rows: a `knowledge_platform_help` policy lets only that owner write rows with
`tenant_id IS NULL`. `knowledge_store_help_chunk` stores a chunk only when the source is a current HELP
source, the caller names its exact text hash, and the chunk is a verbatim part of the source text. So
the runtime role can (re)compute embeddings, which only changes ranking, but cannot add, change or
remove HELP text. `KnowledgeIndexIT.theRuntimeRoleCannotWriteHelpRows` checks this.

This was chosen over a separate writer role used with `SET LOCAL ROLE` because it needs no new
cluster role to provision in every environment and keeps the allowed write in one checked function.

To publish a new revision of an article, a later platform migration inserts a row with the same
`source_ref` and `version + 1` and sets `superseded_at` on the old row. The next start-up removes the
old chunks and indexes the new text. Running the indexer twice, or on two instances, is harmless.

## Removal and the 24-hour rule

- **Deleting** a society source (`deleteSocietySource`) sets `deleted_at`, clears `body` and deletes its
  chunks in one transaction. A DPDP erasure (SOC-143) calls the same method for every source that holds
  the erased person's data, so the cascade reaches the embeddings at once.
- **Superseding** a society source (`supersedeSocietySource`, or indexing a new version of the same
  `source_ref`) sets `superseded_at` on the old version and deletes its chunks in the same transaction.
- Search also excludes deleted and superseded sources and stale chunks, as a second guard.

Removal is immediate for society sources, which meets the rule that a deleted, erased or superseded
source leaves the index within 24 hours. A superseded or deleted HELP article is excluded from search
as soon as its migration runs, and its chunks are deleted on the next start-up.

## Limits

- No outbox re-index events yet: `BYLAW`, `NOTICE`, `MOM` and `QUOTE` triggers arrive with their
  stores. SOC-24 registers the event types then.
- Search is filtered by society and by source kind for the caller's roles. Unit scope and finer role
  scope inside a kind (AI-04) are SOC-181's.
- The extension `vector` is not a trusted extension: only a superuser can create it. Local and test
  databases create it in `infra/postgres/initdb/20-create-vector-extension.sh`; in other environments
  an administrator runs `CREATE EXTENSION vector` before V50, which then does nothing. A
  non-superuser deploy role runs V50 fine once the extension exists (`LedgerMigrationRoleIT`,
  `VendorMigrationIT`, `AccountingPeriodMigrationRoleIT`).
