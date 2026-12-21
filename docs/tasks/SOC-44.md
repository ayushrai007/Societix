# SOC-44 — Tenant-qualified foreign-key check

Merge state: **Open**, not merged.

## What was built

`backend/src/test/java/com/societix/TenantForeignKeyTest.java` reads every foreign key from
`pg_constraint` after all migrations. For each key whose source table has row-level security and whose
two tables both hold a `tenant_id` column, it requires `tenant_id` in the key on both sides, in the same
position. A key that points at a global table is allowed without it.

The allow-list holds only global tables, each with its reason:

| Table | Why it is global |
|---|---|
| `identity_account` | One person's sign-in identity, shared by all their memberships. It has no `tenant_id`. |
| `society` | The tenant itself. Tenant tables point at it through their own `tenant_id`. |

## Existing violations on master

None. At `master` `185e831` every foreign key between tenant tables already includes `tenant_id`
(V14, V15 and V16 use composite keys; V9 to V12 point only at global tables). The open PRs were checked
too: PR #39's V20 was changed to composite keys on 2026-12-20, and V17, V18, V19 and V22 will be checked
by this test in CI once their PRs are rebased on it.

## Acceptance criteria

| Criterion | Test |
|---|---|
| A test fails when a tenant table references another tenant table without `tenant_id` in the key | `everyForeignKeyBetweenTenantTablesIncludesTenantId`, and `theCheckCatchesASingleColumnKey`, which creates a wrong pair of tables in a rolled-back transaction and shows the query finds it |
| The allow-list names only global tables | `theAllowListNamesOnlyGlobalTables` |
| Existing violations on master are listed and fixed or allow-listed with a reason | The first test passes on master with no exception besides the two global tables above |

No migration: nothing on master needed fixing.
