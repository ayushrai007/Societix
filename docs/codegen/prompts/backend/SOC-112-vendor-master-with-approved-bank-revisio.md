# SOC-112 — Vendor master with approved bank revisions

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-112** · component **Treasury** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items VEN-01, VEN-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Payouts identify a vendor by free text, and PR #39 adds contracts keyed by the same free text. Changing a vendor's bank account is the classic payment-fraud vector. Add vendor (legal name, GSTIN, encrypted PAN, default TDS section, status, payable account) and vendor_bank_revision with maker-checker, and move payouts and contracts to vendor_id plus a bank-revision snapshot at approval. If PR #39 merges first, this ticket also moves vendor_contract to vendor_id and a stored-file id.

## Preconditions (must already exist)
SOC-106.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-14:** One vendor master with roles; never a second, unrelated vendor list.
- **DNC-10:** Only the committee sends notices. Vendors never message residents through Societix.

## Data model and contract (from the comparison review)
Restored from review item VEN-01, VEN-05. Field and state names are the starting design; a change needs a reason in the review register.
- `vendor(tenant_id, id, legal_name, display_name, gstin NULL, pan_enc NULL, tds_section_default NULL, msme_udyam NULL, category, status ∈ {ACTIVE, INACTIVE}, payable_account_id)`.
- `vendor_bank_revision(tenant_id, id, vendor_id, account_last4, account_enc, ifsc, beneficiary_name, proposed_by, approved_by CHECK (approved_by <> proposed_by), valid_during)`.
- API: `POST /api/v1/vendors/{id}/bank-revisions` and `POST /api/v1/vendors/{id}/bank-revisions/{rid}/approve`.
- `vendor_contract` (PR #39) gains `vendor_id`, `document_file_id` (SOC-52) in place of `document_reference`, and `renewal_reminder_on`, driven by the job framework (SOC-23).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET/POST /api/v1/vendors, PATCH /api/v1/vendors/{id} (expectedVersion) and POST /api/v1/vendors/{id}/deactivate work and are tenant-isolated
- a bank revision needs approval by a different user; a payout approved before a bank change must be re-approved
- vendor_payout (and vendor_contract, if PR #39 has merged) carry vendor_id and vendor_bank_revision_id; legacy vendor_reference is kept as a display column and backfilled
- contracts link to payouts by vendor_id and date range, not by string equality
- POST /api/v1/vendors/{id}/bank-revisions proposes a bank account and POST /api/v1/vendors/{id}/bank-revisions/{rid}/approve approves it (a different user); vendors store msme_udyam, GSTIN and an encrypted PAN
- if PR #39 has merged, vendor_contract gains renewal_reminder_on, and a job claims one renewal reminder per contract and date in job_run (VEN-05)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read or write society B.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
