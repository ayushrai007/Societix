# Copilot answers (SOC-181 part 2)

A member asks a plain-English question and gets an answer grounded in sources they may read, with
citations, or the passages themselves when the model cannot be used. It builds on the
[model layer](copilot-models.md) (part 1), the [knowledge index](knowledge-index.md) (SOC-180) and the
[safe query layer](copilot-queries.md) (SOC-182).

The endpoint needs a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md)). Errors use
`application/problem+json`.

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/copilot/answers` | the knowledge search readers: `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER`, `OWNER`, `TENANT`, `GUARD`, `AUDITOR` | `200` with an answer, see below |

`FACILITY_MANAGER`, `ACCOUNTANT` (who cannot search the index today) and `PLATFORM_ADMIN` (no
society) get `403`. What each caller's answer can draw on still depends on their roles: a source kind
reaches them only if their roles may read it, and figures only if their roles may run the template.

## Request

```json
{"question": "How do I approve a new member?"}
```

`question` is 2 to 500 characters after trimming, otherwise `400 SOC-400-VALIDATION-COPILOT-ANSWER`.
Any other field is `400 SOC-400-VALIDATION`. More than 20 questions a minute from one person get
`429 SOC-429-RATE-LIMITED` (a Redis counter, as for onboarding); if Redis cannot be reached the
endpoint answers `503` rather than skip the limit.

If the question's access-log row cannot be written within the deadline, the question is not answered:

```http
HTTP/1.1 503 Service Unavailable
Retry-After: 1
Content-Type: application/problem+json

{"type": "https://errors.societix.dev/service-unavailable", "title": "Copilot audit unavailable",
 "status": 503, "code": "SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT",
 "detail": "The question could not be recorded in time, so it was not answered. Please try again.",
 "instance": "/api/v1/copilot/answers", "traceId": "...", "errors": []}
```

Nothing was retrieved, queried or sent to the model, and no row stands; the client may ask again after
`Retry-After` seconds. The usual cause is a short lock on `access_log`, such as the daily seal.

## Response

```json
{
  "id": "5d0c3f1e-0000-4000-8000-000000000181",
  "status": "ANSWERED",
  "answer": "Open Members, then Pending requests, and approve the request if the details match [1].",
  "message": null,
  "reason": null,
  "handoff": null,
  "citations": [
    {
      "index": 1,
      "sourceKind": "HELP",
      "sourceId": "6b0c3f1e-5a8d-4e27-9a51-180000000001",
      "sourceRef": "help/approve-a-member",
      "title": "How to approve a new member",
      "version": 1,
      "effectiveFrom": "2026-12-25",
      "chunkOrdinal": 0,
      "excerpt": "When a resident asks to join your society, ...",
      "excerptSha256": "64 hex characters",
      "template": null,
      "parameters": null
    }
  ],
  "figures": null,
  "timing": {"deadlineMillis": 2500, "elapsedMillis": 412}
}
```

| `status` | Means | `answer` | `citations` |
|---|---|---|---|
| `ANSWERED` | The model answered from the sources it was given | model text, with `[n]` markers | the sources the text cites (all sources sent, if it cites none) |
| `FIGURES` | A safe query answered, and no source the model may see does | `null` | the query |
| `ABSTAINED` | Nothing the caller may read answers it; `handoff` is `ASK_THE_COMMITTEE` | `null` | the passages found, if any |
| `FALLBACK` | The model could not be used; `message` says "the assistant is unavailable" | `null` | every passage found, and the query if one ran (never with `DEADLINE`) |

`reason` (fixed names, also the metric tag) is `null` for `ANSWERED`, otherwise one of: `NO_SOURCES`,
`NOT_IN_SOURCES` (the model replied that the sources do not answer), `NO_ALLOWED_CONTEXT` (passages
matched, but none of a kind the guard lets reach the model), `DEADLINE` (retrieval, the safe query or
the safe query's `copilot_query_log` row was cut off by the deadline, or too little time was left to
call the model; the answer then has no figures), `MODEL_TIMEOUT`,
`MODEL_BUSY`, `MODEL_UNAVAILABLE`, `MODEL_DISABLED`, `MODEL_BAD_RESPONSE` (including a `[n]` marker that names no source), `CONTEXT_REFUSED`,
`UNGROUNDED_NUMBERS`, and `MASKING_UNAVAILABLE` (the question could not be masked for personal data, so
it was not sent to the model; see [Personal data in the question](#personal-data-in-the-question)).

A citation is either a knowledge chunk (`sourceKind` `HELP` or `LEDGER`, with source id, reference,
title, version, effective date, the chunk's ordinal within that version, its text and the text's
SHA-256) or a safe query (`sourceKind` `QUERY`, with `template` and `parameters` and no chunk fields).
`index` matches the `[n]` markers in `answer`.

`figures`, when present, is a safe query's result exactly as [`POST /api/v1/copilot/queries`](copilot-queries.md)
returns it, plus the parameters used: `{template, parameters, columns, rows, truncated}`. Amounts are
whole paise.

## How an answer is made

1. **Rate limit**, then **one access-log row** (`COPILOT_QUERY`, subject `copilot_answer` and the
   answer's `id`, purpose `Copilot answer`), written in its own transaction before anything is read, so
   a question whose row cannot be written fails: with `503 SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT`
   when the deadline cut it off, see [Request](#request).
2. **Retrieval:** the knowledge search of SOC-180 with the caller's roles, so only the caller's society
   and the source kinds their roles may read, filtered in SQL. Up to 4 chunks; a chunk less similar
   than 0.1 is dropped, because search always returns its nearest chunks however far they are.
3. **Figures (optional):** if the caller's roles may run any template, fixed word rules
   (`QuestionTemplateSelector`) pick at most one template and its typed parameters. "Balance" picks
   `ACCOUNT_BALANCES_AS_OF` (as of the date named, else today; an account type only when exactly one
   is named); income or expense words pick `MONTHLY_INCOME_AND_EXPENSE`, and "totals" with an account
   word picks `ACCOUNT_TOTALS`. The period is the dates in the question (`YYYY-MM-DD`), a financial year
   (`FY 2025-26`, "last financial year"), a month (`March 2026`, "last month", "this month"), or this
   financial year so far (1 April to today, in the society's time zone). No model takes part in the
   choice and no SQL is produced: the template name and string parameters go through
   `CopilotQueryService`, which validates them again, runs the read-only template and logs it in
   `copilot_query_log` like any other query. Figures are shown only once that row is written.
4. **Context guard:** only chunks of a kind in `societix.copilot.models.allowed-context-kinds` are
   numbered and sent to the model; that is `HELP` only by default. The figures are sent (as a `LEDGER`
   chunk) only when `LEDGER` is allowed. With nothing left to send, the model is not called at all.
5. **Masking:** the question is masked for personal data, with the society's own directory read under
   its tenant and the deadline, see [Personal data in the question](#personal-data-in-the-question). A
   question that cannot be masked is not sent.
6. **Model:** one call through the `answers` use case with a fixed instruction (answer only from the
   numbered sources, cite them as `[n]`, write no number that is not in them, reply `NO_ANSWER` when
   they do not answer, keep placeholders as written) and the masked question as the user text. The call gets what is left of the deadline,
   minus 100 ms to build the response, and the answer service stops waiting when that runs out.
7. **Checks on the model's text:** `NO_ANSWER` becomes `ABSTAINED`; a marker naming no source becomes
   `FALLBACK` with `MODEL_BAD_RESPONSE`; a number that is in none of the sources sent (list markers at a line
   start, `[n]` markers and placeholders such as `[PHONE_1]` aside) becomes `FALLBACK` with `UNGROUNDED_NUMBERS`. A number in the question
   does not count as a source: the member's own figure is a claim, not something to repeat as fact.
8. **The member's own words back** (**[Decided 2026-12-26]**): in an answer that passed every check, each
   placeholder from this member's question is replaced by what they typed; any other bracketed text
   stays as written (see [Personal data in the question](#personal-data-in-the-question)).

**Figures never come from model text.** Figures shown are always the safe query's rows. Model text is
shown only if every number in it is written in what the model was given; with the default guard the
model never sees the figures, so a model sentence that states an amount is never shown. The only
digits put into model text afterwards are the member's own, back where the model kept their placeholder.

## The 2.5-second deadline: what is measured

`societix.copilot.qa.deadline` (default `PT2.5S`) is measured in the server, from the moment the
request reaches the answer service (after authentication and the membership check) until its response
is built. Retrieval, the safe query and the model share it. It does not include network time to the
client, TLS, the security filters or JSON writing. `timing.elapsedMillis` in each response, and the
`societix.copilot.answer` timer, report this measured time. When the model is late, the answer falls
back with the passages before the deadline instead of waiting (`CopilotAnswerIT` checks a model that
never answers).

Every stage before the model is held to the same deadline, minus the 100 ms response reserve, and is
cut off when it passes rather than merely followed by a skipped model call. The deadline starts before
the access-log row is written:

- **The embedding** of the question runs on its own virtual thread and is waited for only until then (at
  most 32 embeddings at once, counting any still running after their caller stopped waiting).
- **Every database statement** (the access-log row, the knowledge search, the society's date for the
  period words, the safe query's template and its `copilot_query_log` row, and the directory read that
  masks the question) runs in a transaction that
  sets PostgreSQL's `statement_timeout` to what is left, in whole milliseconds, before its first
  statement, with `set_config(..., true)`: it lasts only for that transaction, so pooled connections keep
  the server default, and it changes no other setting, so `app.tenant_id` and RLS work as before. The
  server cancels a statement still running, or still waiting for a lock, at that moment, so no separate
  `lock_timeout` is set: a lock wait (a table lock, or the access-log sealer's advisory lock) is part of
  the statement and is cut off with it. A stage with less than 10 ms left is not started.

What a stage cut off this way does depends on what it was:

- **The access-log row** (written before anything is read): the question fails with
  `503 SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT` and `Retry-After: 1`; nothing is retrieved, queried or
  answered, and no row stands. There is no answer without its audit row.
- **Retrieval or the safe query**: `FALLBACK` with reason `DEADLINE`, the passages already found (none,
  if retrieval itself was cut off), no figures and no model call. A safe query cut off is not logged in
  `copilot_query_log` (it neither answered nor was refused); the access-log row stands.
- **The safe query's `copilot_query_log` row**, after the query itself read its rows: the same
  `FALLBACK` with `DEADLINE` and the passages only. The rows read are dropped, never shown or cited, so
  no figures reach a member without their query-log row.
- **The directory read that masks the question**: the same `FALLBACK` with `DEADLINE`, the passages only,
  no figures and no model call. The directory is read only when the model would be called.

`CopilotAnswerIT` holds the knowledge, ledger, `access_log` or `copilot_query_log` table locked (and,
for the access log, the sealer's advisory lock instead), and makes the embedder hang, and checks each
answer, or the `503`, comes back within the deadline with nothing left waiting in the database, no model
call, and the pooled connections' `statement_timeout` back at the server default. The lock holders end
themselves after 6 s idle, so a stage that ignored the deadline fails the test rather than hanging it.
The rate-limit check (Redis) counts towards the deadline but is not cut off by it; when it is slow, the
stages get less time.

The model use case's own deadline (`societix.copilot.models.use-cases.answers.deadline`, `PT8S`) still
caps a single call; the answer endpoint always asks for less. Answers are not cached: each question is
retrieved and answered afresh, so a repeated question is bound by the same deadline, and nothing about a
question is kept that a cache would need.

## Data-residency guard and the LEDGER setting

The guard stays `HELP` only. Sending a society's own data (LEDGER chunks or figures) to the model needs
`SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS=HELP,LEDGER`. That is the **product owner's call**, with
the data-protection owner's agreement, recorded in the PR that changes it; it is off by default and in
every environment file. Until then a finance question shows the figures as data (`FIGURES`) and, if a
HELP article matches, a how-to answer next to them. The model router refuses non-HELP context on its own
too, as a second line.

## Personal data in the question

**[Decided 2026-12-26]** by the product owner: the question does not go to the model as typed. It is
masked for personal data first, and a question that cannot be masked is not sent at all. This replaces
the earlier "the question goes to the model as written" (open since part 1).

**What is masked.** `PersonalDataMasker` replaces each value it finds with a typed placeholder,
`[KIND_n]`, numbered per kind in order of first appearance; the same value in one question keeps one
placeholder (`B-1204` and `B wing 1204`, or `Rohit Sharma` and a later `Sharma`, are one each):

| Placeholder | Found by |
|---|---|
| `[PERSON_n]` | the society's members' names (`society_membership.display_name`), its workers' names (`worker.display_name`, SOC-125) and its recent visitors' names (`gate_operation.visitor_name`), whole or one name of 3 letters or more that is not a common word (`Sharma`, `Sharmaji`, `Iyer aunty`), in any script; any name after a title (`Mr`, `Mrs`, `Smt`, `Shri`, `Dr`, `Kumari`) or before or on an address form (`ji`, `bhai`, `didi`, `aunty`, `uncle`; `Mehtaji`, `Rameshbhai`) |
| `[UNIT_n]` | `B-1204`, `B/302`, `B1204`; `flat 302`, `Flat No. 12`, `house #7`; `wing A 12`, `A wing 1204`, `tower 3 flat 1204`; and the society's own unit labels with their block or wing (`Tower B 1204`, `G-2`) |
| `[PHONE_n]` | Indian mobiles (6–9 and nine more digits, with `+91`, `91`, `0091`, `(+91)` or `0`, any spaces or dashes) and landlines (`0` or `+91` and an STD code, ten digits) |
| `[EMAIL_n]`, `[UPI_n]` | e-mail addresses; UPI IDs (`name@okaxis`, `98…@ybl`) |
| `[PAN_n]` | PAN (five letters with a holder type in the fourth, four digits, a letter), any case |
| `[AADHAAR_n]` | twelve digits, first 2–9, grouped 4-4-4 or not, **with a valid Verhoeff check digit** |
| `[VEHICLE_n]` | plates with an Indian state or territory code (`MH 12 AB 1234`, `dl3cab1234`), Bharat series (`22 BH 1234 AA`), and the society's own registered vehicles in any spacing |
| `[NUMBER_n]` | any other run of 9 or more digits, or 4-4-4(-4) groups: account numbers, an Aadhaar with a wrong check digit, a virtual ID |

Dates, financial years, amounts with separators and short numbers are left as they are, so the model can
still read the question. The safe-query word rules and the knowledge search, which run in the server,
read the question as typed; only the model call gets the masked text. A knowledge embedder that calls out
of the process (none does today; the embedder is the local hashing one) must take the masked text too.

**Where the directory comes from.** One statement, as the runtime role under RLS and filtered by the
society: members' names (not the `Name not given` placeholder), workers' and recent visitors' names (see
below), unit labels with their block name and legacy wing, and vehicle registrations, retired ones
included. It runs in a read-only transaction with
the answer's `statement_timeout`, only when the model would be called. Phone numbers and e-mails are not
read (they are stored encrypted, and the patterns find every Indian number and address without
decrypting the directory). What is read is used for that one question: it is not cached, logged or kept.

**[Decided 2026-12-26] Visitors' and staff names are masked too**, by the product owner. The same
statement reads, under the same tenant, RLS and deadline:

- **Workers** (`worker`, SOC-125): every worker's `display_name`, whatever its status, since a rejected or
  inactive worker is still a person. Their phone numbers are encrypted and not read.
- **Recent visitors** (`gate_operation.visitor_name` on `CHECK_IN` rows): the names guards recorded on
  the 500 newest check-ins received in the last 30 days, the longest a society may keep a visitor's name.
  A name already erased by retention is not there to read. The read walks the society's operations
  newest first on the `(tenant_id, cursor)` key and stops at 500; a society with few recent check-ins
  and a long history makes it scan further, still inside the answer's `statement_timeout`.

All are masked as `[PERSON_n]`, by the same rules as members' names. Services, trades and the delivery
and cab brands guards type in place of a name (`delivery`, `courier`, `plumber`, `Swiggy`, `Amazon`, `Uber`,
...) are common words: masked only as the whole recorded name, never alone. Nothing read is cached or
stored.

**Failure means no model call.** A directory read cut off by the deadline is `FALLBACK` with `DEADLINE`
and no figures; any other failure (the directory cannot be read, the masker throws) is `FALLBACK` with
`MASKING_UNAVAILABLE`, with the passages and any figures, as for a model outage. Either way the question
is not sent. There is no setting to switch masking off.

**[Decided 2026-12-26] The member sees their own words in the answer**, by the product owner. This
replaces the earlier choice in this part to leave placeholders in the answer.

- **The mapping stays in memory, for one request.** The masker's result holds, for each placeholder it
  wrote, the member's words it replaced (the first spelling they typed: `B-1204` for both `B-1204` and
  `B wing 1204`). It has no accessor and is left out of the result's `toString`; only the masked text and
  the counts per kind can be read. It is never sent to the model (the request carries the masked text
  only), logged, stored, cached or put in a metric, and is dropped with the request.
- **Checks first, words back last.** `NO_ANSWER`, the `[n]` markers and the grounding check all read the
  model's raw reply, placeholders and all; a placeholder is not counted as a number. Only an answer that
  passed them gets the member's words put back, so a phone number the member typed never trips the
  grounding check and is never taken for a number the model wrote.
- **Only this question's placeholders.** A placeholder is replaced only when this member's question
  produced it. Anything else in brackets stays as written: a placeholder the model invented (`[PERSON_3]`
  when the question named two people), a wrong case (`[person_1]`), a citation marker. A placeholder the
  member typed (`[PERSON_1]`) is changed to `(PERSON_1)` before masking, so it is never one of theirs and
  every placeholder the model sees is the masker's.
- Fallbacks and abstentions carry no model text, so nothing is put back there.

**Why in-process rules, not Presidio or spaCy.** Both are Python. Using them would add a sidecar: a new
deploy unit, and a network hop carrying the unmasked question that would need its own authentication,
TLS, timeouts inside the 2.5 s deadline and failure handling, in front of the one call it exists to
protect. Their stock English models are also weak on Indian names, flats, Aadhaar and UPI IDs without
custom recognisers, which is what is written here. The society's own directory finds its members'
names, which a general model would guess at. Java NER was considered: Apache OpenNLP's maintained name
models are trained on English news and miss most Indian names, and Stanford CoreNLP is GPL. So no model
is used; this can be revisited behind the same `MASKING_UNAVAILABLE` rule.

**What it does not find:** a name that is not a member's and has no title or address form next to it
(`my neighbour Priya`), in Latin script; a name in Devanagari or another script that is not in the
directory in that script; a flat number with no word or block next to it (`302 is leaking`); a visitor
whose check-in is older than 30 days or beyond the newest 500, or whose name the guard did not record.
These reach the model as typed.

## What is recorded

- `access_log`: one `COPILOT_QUERY` row per question, as above. The question is not stored.
- `copilot_query_log`: one row per safe query run, as for `POST /api/v1/copilot/queries`.
- Metric `societix.copilot.answer` (timer), tagged `status`, `reason` and `figures` (`true`/`false`), plus
  the model layer's own metrics. A question refused because its access-log row was cut off is tagged
  `status=unavailable`, `reason=audit_deadline`. No question, prompt, context or model text is logged, stored or put in
  a metric (`CopilotAnswerIT.noQuestionOrModelTextReachesLogsMetricsOrTheAccessLog`).

## Settings

| Property | Default | Effect |
|---|---|---|
| `societix.copilot.qa.deadline` | `PT2.5S` | The deadline above |
| `societix.copilot.qa.response-reserve` | `PT0.1S` | Time kept back from the model |
| `societix.copilot.qa.min-model-time` | `PT0.2S` | With less time left, the model is not called (`DEADLINE`) |
| `societix.copilot.qa.retrieval-limit` | `4` | Chunks retrieved per question |
| `societix.copilot.qa.min-score` | `0.1` | Least similarity to use a chunk; set for the local hashing embedder, a real embedder needs its own |
| `societix.copilot.qa.requests-per-user-per-minute` | `20` | Rate limit |

Environment variables are in [configuration.md](../standards/configuration.md#copilot-answers).

## Not yet covered

- Conversations (AI-02): `copilot_conversation` and `copilot_message`, asynchronous turns with `202`,
  deduplication by `clientMessageId`, retention. This endpoint answers one question synchronously and
  stores nothing; the conversation routes can call the same service per turn.
- Ticket drafts and their confirmation (AI-03).
- Unit scope and redaction of other members' names and phones in answers (AI-04 items 1 and 3): today's
  sources are HELP articles and society-level ledger summaries, and the three templates return society
  totals with no personal data. A unit-level template or source must add the caller's unit scope first.
  The question itself is masked (above).
- Links to screens in HELP answers: the HELP articles name the screens in words; screen links need a
  field in the HELP corpus.
- A constrained model choice of template: only the word rules pick one today.
- Not tried against live Bedrock.
