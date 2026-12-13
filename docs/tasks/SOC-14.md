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
  `UnitAdministrationIT.secretaryCanListAndEditUnitDetails`,
  `UnitAdministrationIT.secretaryCanVacateDeactivateAndReactivateWhilePreservingOccupancyHistory`,
  `UnitAdministrationIT.vacatingUnitEndsOccupancyForMembershipAlreadySuspended`,
  `UnitAdministrationIT.unitListingIsIsolatedToSecretaryTenant`,
  `UnitAdministrationIT.secretaryCannotUpdateUnitInAnotherSociety`, and
  `UnitAdministrationIT.cannotVacateTheOnlySecretaryUnitAndRollsBackTheChange` cover directory
  operations, lifecycle rules, history, tenant isolation, rollback, and claims-sync outbox events.
- AC4 (within-society label uniqueness and positive optional numeric area):
  `UnitSchemaRlsIT.unitLabelsAreUniqueWithinSocietyAndReusableAcrossSocieties`,
  `UnitSchemaRlsIT.unitAndProposedCarpetAreasMustBePositiveWhenProvided`, and
  `UnitSchemaRlsIT.carpetAreaConstraintsRejectNaNValues`.
- AC5 (forced fail-closed RLS and tenant isolation): `UnitSchemaRlsIT`.

## Rollout note

Resident requests that were pending before V16 have no `unit_application` row and cannot be approved
by the new flow. Before production rollout, reject and resubmit them with unit details or resolve
them before enabling resident approvals.

The full Maven verification requires Java 25 and Docker for the PostgreSQL Testcontainers suite.

## Fourth slice delivery record

Touched files for the lifecycle and occupancy-history slice:

- `backend/src/main/java/com/societix/platform/identity/api/UnitAdministrationController.java`
- `backend/src/main/java/com/societix/platform/identity/api/UnitLifecycleUpdateRequest.java`
- `backend/src/main/java/com/societix/platform/identity/api/UnitOccupancyHistoryPageResponse.java`
- `backend/src/main/java/com/societix/platform/identity/api/UnitOccupancyHistoryResponse.java`
- `backend/src/main/java/com/societix/platform/identity/data/UnitAdministrationRepository.java`
- `backend/src/main/java/com/societix/platform/identity/internal/MembershipService.java`
- `backend/src/main/java/com/societix/platform/identity/internal/UnitAdministrationService.java`
- `backend/src/test/java/com/societix/platform/identity/internal/UnitAdministrationIT.java`
- `docs/api/units.md`
- `docs/tasks/SOC-14.md`

The focused acceptance-to-test mapping is listed under AC3 above. The suite also verifies that a
vacate emits one additional claims-sync outbox event for each newly suspended occupant and that a
failed attempt to vacate the only Secretary's unit leaves its lifecycle, occupancy, membership, and
outbox state unchanged.

Verification performed for this delivery:

- Passed on 2026-12-12: `cd backend && ./mvnw -Dit.test=UnitAdministrationIT verify` — unit suite and all 6 `UnitAdministrationIT` tests passed.
- Passed on 2026-12-12: `cd backend && ./mvnw verify` — 115 integration tests passed; no failures, errors, or skipped tests.

Both commands were run with Java 25; Docker was available for Testcontainers integration tests. No suggested-only commands are recorded for this delivery.
