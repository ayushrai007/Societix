# SOC-14 — Flat/unit and member master records

Prompt: [SOC-14](../codegen/prompts/backend/SOC-14-flat-unit-and-member-master-records.md).
Migration: `V16__create_units_and_occupancy.sql`.

## First slice: schema and tenant isolation

V16 creates the society-scoped unit master, membership unit application, and owner/tenant occupancy
history tables. Composite foreign keys prevent cross-society links; forced RLS applies to all three.
Unit labels are unique within a society, carpet area is optional positive `NUMERIC`, and unit state
is separate from SOC-101's vacant-unit billing policy.

Second slice integrates resident applications with approval; third adds Secretary unit listing and detail edits; fourth adds lifecycle transitions and paginated occupancy history while preserving ended records. Vacating a unit suspends each active occupant membership and queues claims synchronization so prior occupants lose access. Billing policy remains SOC-101.

## Acceptance criteria and verification

- AC1 (request selects an existing active/vacant unit or proposes one):
  `MembershipServiceIT.residentAndGuardRequestShapesAreValidatedAsProblemDetails`,
  `MembershipServiceIT.approvingProposedUnitCreatesItsDetailsAndOwnerOccupancy`,
  `MembershipServiceIT.pendingMembershipListIncludesAssociatedUnitApplication`,
  `MembershipServiceIT.crossTenantUnitRequestReturnsNotFoundAndPendingListIsTenantScoped`.
- AC2 (approval creates proposed unit and occupancy atomically; rejection creates neither):
  `MembershipServiceIT.approvingProposedUnitCreatesItsDetailsAndOwnerOccupancy`,
  `MembershipServiceIT.rejectedResidentRequestCreatesNoUnitOrOccupancy`,
  `MembershipServiceIT.failedApprovalRollsBackProposedUnitAndLeavesMembershipPending`.
- AC3 (Secretary unit directory and lifecycle/history):
  `UnitAdministrationIT` covers the directory, lifecycle, occupancy history, and cross-society writes
  in the stacked SOC-14 slices.
- AC4 (within-society label uniqueness and positive optional numeric area):
  `UnitSchemaRlsIT.unitLabelsAreUniqueWithinSocietyAndReusableAcrossSocieties`,
  `UnitSchemaRlsIT.unitAndProposedCarpetAreasMustBePositiveWhenProvided`, and
  `UnitSchemaRlsIT.carpetAreaConstraintsRejectNaNValues`.
- AC5 (forced fail-closed RLS and tenant isolation): `UnitSchemaRlsIT`.

## Rollout note

Resident requests that were pending before V16 have no `unit_application` row and cannot be approved
by the new flow. Before production rollout, reject and resubmit them with unit details or resolve
them before enabling resident approvals.

Verification: `cd backend && ./mvnw verify` (Docker required for the PostgreSQL Testcontainers suite).
