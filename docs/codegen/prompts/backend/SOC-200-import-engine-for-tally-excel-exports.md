# SOC-200 — Import engine for Tally / Excel exports

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-200** · component **Migration** · suggested sprint **W5** ·
size **3 point(s)** · priority **Medium**.

## Goal
Build the importer that reads a society's old accounting data (Tally XML / Excel) and loads it into our ledger and member records. Produce a mapping report. See docs/04-the-6-modules.md#m6.

## Preconditions (must already exist)
SOC-10, SOC-14, SOC-100 including part 2 (nothing can post before periods exist).
Also required after the 2026-12 review: SOC-18 (blocks, so imported labels reconcile), SOC-52 (private
storage for the original export), SOC-144 (access log for retained data).
If a precondition is missing, **stop and tell me** instead of building around it.

> **Spec:** [`SOC-200-history-import.md`](../../../delivery/tasks/SOC-200-history-import.md). It records
> the decision of 2026-12-15: import the **full transaction history** and **keep every other piece of
> source data**. Treat it as the spec for this task. It also lists open questions, including how long
> source data is kept. Do not invent a retention period; stop and ask if it is still unanswered.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-01, FIN-16, RES-10.

- RES-10 and FIN-16: an unmapped ledger silently drops a balance; explicit mapping is what makes Smart-Switch credible.
- FIN-01 Delta 3 (decided 2026-12-15): create earlier financial years' periods through a dedicated import path in the society's mode; post one balanced starting journal, then the vouchers as ordinary entries; verify (SOC-202); close with maker-checker.
- Tag entries with the existing V11 columns: `source_type` (system), `source_ref` (source key) and `idempotency_key` (both).
- Mapping contract (`FIN-16`): `external_account_map(tenant_id, system ∈ {TALLY, EXCEL, MYGATE}, external_code, external_name, account_id NULL, bill_head_id NULL, unit_id NULL, valid_during)` and `PUT /api/v1/imports/mappings/{system}`.
- Retained source data is a separate store. It is never part of the books and never a way to skip an unmapped balance.

### Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation. Drop such fields instead of retaining them.

## Open questions (decide before building; do not guess)
- Who creates the ledger accounts that a Tally mapping needs when the society's chart has none yet.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a Tally/Excel export is parsed and loaded
- records map to our ledger and member master
- a mapping/summary report is produced
- POST /api/v1/imports returns 202 and a job; GET /api/v1/imports/{id} previews rows and errors; POST /api/v1/imports/{id}/commit needs expectedVersion and, for financial kinds, a second reviewer
- re-running the same file posts nothing twice because every entry carries the import source and a stable source key; a known key with different content is reported as a conflict, never overwritten
- commit is refused while any source ledger that has a non-zero balance, or is used by a voucher being posted, is unmapped (external_account_map, PUT /api/v1/imports/mappings/{system}); retaining the ledger as source data does not satisfy this
- the full transaction history is posted on its original dates, into earlier financial years' periods created through the import path in the society's mode, without gaps or overlaps
- the export's starting balances are posted as one balanced journal on its first date; if they do not balance, commit is refused
- the import sends no resident messages and creates no bills, reminders, late fees or payouts
- the original export file is kept in private storage (SOC-52) with its checksum, and every unmapped record or field is kept per society, keyed by source key, queryable and re-processable by a later importer version
- retained source data never appears in ledgers, statements, reports, search or copilot answers
- retained source data has tenant RLS with a cross-tenant test, restricted and logged access, a stated purpose and a retention rule, and is covered by SOC-143 access and erasure requests; the retention period is an open question that must be answered before a real export is imported

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: society A cannot read society B's import jobs, mappings, retained records or files.
- MANDATORY idempotency test: committing the same export twice leaves the ledger unchanged.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
