# SOC-14 — Flat/unit and member master records

Prompt: [SOC-14](../codegen/prompts/backend/SOC-14-flat-unit-and-member-master-records.md).
Migration: `V13__create_units_and_occupancy.sql`.

## First slice: schema and tenant isolation

V13 creates the society-scoped unit master, membership unit application, and owner/tenant occupancy
history tables. Composite foreign keys prevent cross-society links; forced RLS applies to all three.
Unit labels are unique within a society, carpet area is optional positive `NUMERIC`, and unit state
is separate from SOC-101's vacant-unit billing policy.

Second slice integrates resident applications with approval; third adds Secretary unit listing and detail edits; fourth adds lifecycle transitions and paginated occupancy history while preserving ended records. Vacating a unit suspends each active occupant membership and queues claims synchronization so prior occupants lose access. Billing policy remains SOC-101.

Verification: `cd backend && ./mvnw verify` (Docker required for the PostgreSQL Testcontainers suite).
