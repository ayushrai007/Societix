# SOC-8 — Current diagrams and a Flyway-generated ERD

Merge state: **Open**, not merged. Review item PLT-12
([review register](../reviews/nobrokerhood-comparison-changes.md)).

## What was built

- [`docs/diagrams/`](../diagrams/README.md): a context and container view (no broker; Firebase,
  WhatsApp, Redis and the planned payment aggregator shown as external), and four sequences:
  onboarding, approval and claims sync; payout maker-checker and execution; outbox dispatch and
  retry; audit chain verification. Each names the shipped endpoints and tables.
- `docs/diagrams/erd/`: one Mermaid ERD per module, generated from the Flyway migrations by
  `backend/src/test/java/com/societix/ErdDiagramIT.java`. The test runs every migration on an empty
  PostgreSQL, reads tables, columns and keys from the catalog, and fails when the committed files
  differ or a table has no module. `SOCIETIX_ERD_WRITE=true` regenerates the files.
- Every Mermaid diagram under `docs/archive/` (47 blocks) now carries a "Historical diagram" label,
  and the archive README and `03-data-model.md` point to the current set.
- The PDFs in `docs/artifacts/pdf/` and `render-pdfs.py` are removed: their HTML sources were never
  committed, so they could not be regenerated. They remain in the git history (commit `73e4715`).

## Acceptance criteria

| Criterion | How it is met |
|---|---|
| `docs/diagrams/` holds the context/container view and the four sequences, each naming the shipped tables and endpoints | The five diagram pages listed in `docs/diagrams/README.md`. All 12 Mermaid blocks in `docs/diagrams/` parse with Mermaid 11. |
| An ERD is generated from the migrations by a committed script and regenerating it on master gives no diff | `ErdDiagramIT` (runs in `./mvnw verify`): generating twice on master gives the same files, and the test compares them with the committed ones. |
| Every archive diagram is labelled historical, and the rendered PDFs can be regenerated from committed sources or are removed | Labels on all 47 archive diagrams; PDFs removed. |

## Known limits

- The ERD shows only tables on `master`. A PR that adds a table must add it to
  `ErdDiagramIT.MODULES` and regenerate the files, or the test fails. The open PRs (#43, #32, #38,
  #39, #44, #48) will each need that once this merges.
- Module state diagrams (GATE-14, HD-06, AMN-06, PRK-05, VEN-04, GOV-09) come with their modules and
  are linked from the diagrams README when they land.
- The sequences are drawn by hand; a behaviour change must update them in the same PR.
