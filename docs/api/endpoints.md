# API endpoint index

Every endpoint of the versioned API, generated from [openapi.json](openapi.json) by
`OpenApiContractIT`. Do not edit by hand: run that test with `SOCIETIX_OPENAPI_WRITE=true`.
Request and response shapes are in the contract; who may call what is in
[capabilities.md](capabilities.md); the rules shared by all endpoints are in
[conventions.md](conventions.md).

## access-log

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/access-log` | `AccessLogController_entries` |

## accounting-period-requests

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/accounting-period-requests` | `AccountingPeriodRequestController_raise` |
| `GET` | `/api/v1/accounting-period-requests/{requestId}` | `AccountingPeriodRequestController_get` |
| `POST` | `/api/v1/accounting-period-requests/{requestId}/approve` | `AccountingPeriodRequestController_approve` |
| `POST` | `/api/v1/accounting-period-requests/{requestId}/reject` | `AccountingPeriodRequestController_reject` |

## accounting-periods

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/accounting-periods` | `AccountingPeriodController_list` |
| `GET` | `/api/v1/accounting-periods/policy` | `AccountingPeriodController_policy` |
| `GET` | `/api/v1/accounting-periods/{periodId}` | `AccountingPeriodController_get` |
| `POST` | `/api/v1/accounting-periods/{periodId}/confirm-close` | `AccountingPeriodCloseController_confirmClose` |
| `POST` | `/api/v1/accounting-periods/{periodId}/reject-close` | `AccountingPeriodCloseController_rejectClose` |
| `POST` | `/api/v1/accounting-periods/{periodId}/start-close` | `AccountingPeriodCloseController_startClose` |

## approvals

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/approvals/inbox` | `ApprovalController_inbox` |
| `GET` | `/api/v1/approvals/policies/{subjectType}` | `ApprovalController_policy` |
| `PUT` | `/api/v1/approvals/policies/{subjectType}` | `ApprovalController_definePolicy` |
| `GET` | `/api/v1/approvals/{roundId}` | `ApprovalController_round` |
| `POST` | `/api/v1/approvals/{roundId}/decisions` | `ApprovalController_decide` |

## asset-categories

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/asset-categories` | `AssetController_categories` |
| `POST` | `/api/v1/asset-categories` | `AssetController_createCategory` |
| `GET` | `/api/v1/asset-categories/{categoryId}` | `AssetController_category` |

## assets

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/assets` | `AssetController_list` |
| `POST` | `/api/v1/assets` | `AssetController_create` |
| `GET` | `/api/v1/assets/{assetId}` | `AssetController_get` |
| `PATCH` | `/api/v1/assets/{assetId}` | `AssetController_update` |
| `POST` | `/api/v1/assets/{assetId}/retire` | `AssetController_retire` |

## audit-log

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/audit-log` | `AuditLogController_entries` |
| `GET` | `/api/v1/audit-log/checkpoint` | `AuditLogController_checkpoint` |
| `POST` | `/api/v1/audit-log/verification` | `AuditLogController_verification` |

## bank-accounts

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/bank-accounts` | `BankAccountController_list` |
| `POST` | `/api/v1/bank-accounts` | `BankAccountController_create` |
| `GET` | `/api/v1/bank-accounts/{accountId}` | `BankAccountController_get` |
| `PUT` | `/api/v1/bank-accounts/{accountId}/signatories` | `BankAccountController_changeSignatories` |

## blocks

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/blocks` | `BlockController_list` |
| `POST` | `/api/v1/blocks` | `BlockController_create` |
| `GET` | `/api/v1/blocks/{blockId}/units` | `BlockController_units` |

## committee

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/committee` | `CommitteeController_roster` |
| `GET` | `/api/v1/committee/delegations` | `CommitteeController_delegations` |
| `POST` | `/api/v1/committee/delegations` | `CommitteeController_delegate` |
| `GET` | `/api/v1/committee/delegations/{delegationId}` | `CommitteeController_delegation` |
| `POST` | `/api/v1/committee/delegations/{delegationId}/revoke` | `CommitteeController_revoke` |

## committee-handovers

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/committee-handovers` | `CommitteeHandoverController_list` |
| `POST` | `/api/v1/committee-handovers` | `CommitteeHandoverController_create` |
| `GET` | `/api/v1/committee-handovers/{handoverId}` | `CommitteeHandoverController_get` |
| `POST` | `/api/v1/committee-handovers/{handoverId}/acknowledgements` | `CommitteeHandoverController_acknowledge` |
| `POST` | `/api/v1/committee-handovers/{handoverId}/cancel` | `CommitteeHandoverController_cancel` |
| `GET` | `/api/v1/committee-handovers/{handoverId}/packs` | `CommitteeHandoverController_packVersions` |
| `POST` | `/api/v1/committee-handovers/{handoverId}/packs` | `CommitteeHandoverController_generatePack` |
| `GET` | `/api/v1/committee-handovers/{handoverId}/packs/latest` | `CommitteeHandoverController_latestPack` |
| `GET` | `/api/v1/committee-handovers/{handoverId}/packs/{version}` | `CommitteeHandoverController_pack` |
| `POST` | `/api/v1/committee-handovers/{handoverId}/transfer` | `CommitteeHandoverController_transfer` |

## committee-terms

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/committee-terms` | `CommitteeTermController_list` |
| `POST` | `/api/v1/committee-terms` | `CommitteeTermController_recordSitting` |
| `GET` | `/api/v1/committee-terms/{termId}` | `CommitteeTermController_get` |

## copilot

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/copilot/answers` | `CopilotAnswerController_answer` |
| `GET` | `/api/v1/copilot/knowledge/search` | `KnowledgeSearchController_search` |
| `POST` | `/api/v1/copilot/queries` | `CopilotQueryController_run` |
| `GET` | `/api/v1/copilot/query-templates` | `CopilotQueryController_templates` |

## directory

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/directory` | `MemberPrivacyController_directory` |

## document-folders

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/document-folders` | `DocumentFolderController_list` |
| `POST` | `/api/v1/document-folders` | `DocumentFolderController_create` |
| `GET` | `/api/v1/document-folders/{folderId}` | `DocumentFolderController_get` |

## documents

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/documents` | `DocumentController_list` |
| `POST` | `/api/v1/documents` | `DocumentController_create` |
| `GET` | `/api/v1/documents/{documentId}` | `DocumentController_get` |
| `GET` | `/api/v1/documents/{documentId}/download` | `DocumentController_download` |
| `POST` | `/api/v1/documents/{documentId}/versions` | `DocumentController_publishVersion` |
| `GET` | `/api/v1/documents/{documentId}/versions/{version}` | `DocumentController_version` |

## gate

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/gate/entry-points` | `GateController_entryPoints` |
| `POST` | `/api/v1/gate/entry-points` | `GateController_createEntryPoint` |
| `GET` | `/api/v1/gate/holds` | `GateHoldController_active` |
| `GET` | `/api/v1/gate/holds/{holdId}` | `GateHoldController_get` |
| `POST` | `/api/v1/gate/holds/{holdId}/release` | `GateHoldController_release` |
| `PUT` | `/api/v1/gate/parcels/{id}` | `GateController_receiveParcel` |
| `POST` | `/api/v1/gate/parcels/{id}/collect` | `GateController_collectParcel` |
| `PUT` | `/api/v1/gate/policy` | `GateController_updatePolicy` |
| `GET` | `/api/v1/gate/retention` | `GateController_retention` |
| `POST` | `/api/v1/gate/shifts` | `GateController_startShift` |
| `POST` | `/api/v1/gate/shifts/{id}/end` | `GateController_endShift` |
| `GET` | `/api/v1/gate/sync` | `GateController_pull` |
| `POST` | `/api/v1/gate/sync` | `GateController_push` |
| `GET` | `/api/v1/gate/units` | `GateController_units` |
| `GET` | `/api/v1/gate/vehicles` | `VehicleController_forGuard` |
| `GET` | `/api/v1/gate/visits` | `GateController_committeeVisits` |
| `PUT` | `/api/v1/gate/visits/{visitId}/decision` | `GateController_decide` |
| `POST` | `/api/v1/gate/visits/{visitId}/exit` | `GateController_exit` |
| `PUT` | `/api/v1/gate/visits/{visitId}/fallback` | `GateController_fallback` |
| `POST` | `/api/v1/gate/visits/{visitId}/holds` | `GateHoldController_place` |
| `PUT` | `/api/v1/gate/worker-entries/{entryId}` | `WorkerController_enter` |
| `POST` | `/api/v1/gate/worker-entries/{entryId}/exit` | `WorkerController_exit` |

## governance

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/governance/notice-policy` | `NoticePolicyController_get` |
| `PUT` | `/api/v1/governance/notice-policy` | `NoticePolicyController_set` |
| `GET` | `/api/v1/governance/voting-policy` | `LiveQuorumController_policy` |
| `PUT` | `/api/v1/governance/voting-policy` | `LiveQuorumController_setPolicy` |

## imports

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/imports` | `ImportJobController_create` |
| `GET` | `/api/v1/imports/{id}` | `ImportJobController_get` |
| `POST` | `/api/v1/imports/{id}/commit` | `ImportJobController_commit` |
| `GET` | `/api/v1/imports/{id}/errors` | `ImportJobController_errors` |
| `GET` | `/api/v1/imports/{id}/ledgers` | `ImportJobController_ledgers` |
| `PUT` | `/api/v1/imports/{id}/mappings` | `ImportJobController_putMappings` |

## ledger

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/ledger/adjustments` | `LedgerAdjustmentController_post` |
| `GET` | `/api/v1/ledger/adjustments/{adjustmentId}` | `LedgerAdjustmentController_get` |
| `GET` | `/api/v1/ledger/reports/balance-sheet` | `FinancialStatementController_balanceSheet` |
| `GET` | `/api/v1/ledger/reports/bank-book` | `LedgerReportController_bankBook` |
| `GET` | `/api/v1/ledger/reports/cash-book` | `LedgerReportController_cashBook` |
| `GET` | `/api/v1/ledger/reports/day-book` | `LedgerReportController_dayBook` |
| `GET` | `/api/v1/ledger/reports/general-ledger` | `LedgerReportController_generalLedger` |
| `GET` | `/api/v1/ledger/reports/gst-summary` | `LedgerReportController_gstSummary` |
| `GET` | `/api/v1/ledger/reports/pnl` | `FinancialStatementController_profitAndLoss` |
| `GET` | `/api/v1/ledger/reports/tds-payable` | `LedgerReportController_tdsPayable` |
| `GET` | `/api/v1/ledger/reports/vendor-ageing` | `VendorBillController_ageing` |
| `GET` | `/api/v1/ledger/trial-balance` | `FinancialStatementController_trialBalance` |
| `GET` | `/api/v1/ledger/vouchers` | `LedgerVoucherController_list` |
| `POST` | `/api/v1/ledger/vouchers` | `LedgerVoucherController_create` |
| `GET` | `/api/v1/ledger/vouchers/{voucherId}` | `LedgerVoucherController_get` |
| `POST` | `/api/v1/ledger/vouchers/{voucherId}/approve` | `LedgerVoucherController_approve` |
| `POST` | `/api/v1/ledger/vouchers/{voucherId}/reject` | `LedgerVoucherController_reject` |
| `POST` | `/api/v1/ledger/vouchers/{voucherId}/reversal` | `LedgerVoucherController_reverse` |

## me

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/me/capabilities` | `MyCapabilitiesController_myCapabilities` |
| `PUT` | `/api/v1/me/contact-phone` | `MembershipController_updatePhoneNumber` |
| `PUT` | `/api/v1/me/delivery-preference` | `GateController_deliveryPreference` |
| `GET` | `/api/v1/me/meeting-notices` | `ReceivedNoticeController_list` |
| `GET` | `/api/v1/me/meeting-notices/{meetingId}` | `ReceivedNoticeController_get` |
| `GET` | `/api/v1/me/memberships` | `SessionController_myMemberships` |
| `GET` | `/api/v1/me/notices` | `MyNoticeController_list` |
| `GET` | `/api/v1/me/notices/{noticeId}` | `MyNoticeController_get` |
| `POST` | `/api/v1/me/notices/{noticeId}/read` | `MyNoticeController_read` |
| `GET` | `/api/v1/me/notification-preference` | `NotificationPreferenceController_get` |
| `PUT` | `/api/v1/me/notification-preference` | `NotificationPreferenceController_set` |
| `GET` | `/api/v1/me/notifications` | `ResidentInboxController_list` |
| `POST` | `/api/v1/me/notifications/read-all` | `ResidentInboxController_markAllRead` |
| `GET` | `/api/v1/me/notifications/unread-count` | `ResidentInboxController_unreadCount` |
| `POST` | `/api/v1/me/notifications/{notificationId}/read` | `ResidentInboxController_markRead` |
| `GET` | `/api/v1/me/privacy` | `MemberPrivacyController_myChoices` |
| `PUT` | `/api/v1/me/privacy` | `MemberPrivacyController_setChoices` |
| `GET` | `/api/v1/me/units` | `MyUnitsController_list` |
| `GET` | `/api/v1/me/units/{unitId}` | `MyUnitsController_get` |
| `GET` | `/api/v1/me/vehicles` | `VehicleController_mine` |
| `GET` | `/api/v1/me/visits` | `GateController_residentVisits` |
| `GET` | `/api/v1/me/workers` | `WorkerController_mine` |

## meetings

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/meetings` | `MeetingController_schedule` |
| `GET` | `/api/v1/meetings/{meetingId}` | `MeetingController_get` |
| `PUT` | `/api/v1/meetings/{meetingId}/attendance/{membershipId}` | `LiveQuorumController_checkIn` |
| `DELETE` | `/api/v1/meetings/{meetingId}/attendance/{membershipId}` | `LiveQuorumController_checkOut` |
| `POST` | `/api/v1/meetings/{meetingId}/notices` | `MeetingController_issueNotice` |
| `GET` | `/api/v1/meetings/{meetingId}/notices/proof` | `MeetingController_proof` |
| `GET` | `/api/v1/meetings/{meetingId}/quorum` | `LiveQuorumController_liveQuorum` |
| `GET` | `/api/v1/meetings/{meetingId}/resolutions` | `ResolutionController_list` |
| `POST` | `/api/v1/meetings/{meetingId}/resolutions` | `ResolutionController_create` |
| `GET` | `/api/v1/meetings/{meetingId}/voter-roll` | `LiveQuorumController_roll` |
| `POST` | `/api/v1/meetings/{meetingId}/voter-roll/freeze` | `LiveQuorumController_freezeRoll` |
| `GET` | `/api/v1/meetings/{meetingId}/voting` | `LiveQuorumController_voting` |
| `PUT` | `/api/v1/meetings/{meetingId}/voting` | `LiveQuorumController_setVoting` |

## membership-requests

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/membership-requests/pending` | `MembershipAdministrationController_pendingMemberships` |
| `POST` | `/api/v1/membership-requests/{membershipId}/approve` | `MembershipAdministrationController_approve` |
| `POST` | `/api/v1/membership-requests/{membershipId}/reject` | `MembershipAdministrationController_reject` |

## memberships

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/memberships` | `MembershipAdministrationController_approvedMemberships` |
| `POST` | `/api/v1/memberships/{membershipId}/phone-reveal` | `MembershipAdministrationController_revealPhone` |
| `PUT` | `/api/v1/memberships/{membershipId}/roles` | `MembershipAdministrationController_assignRoles` |
| `PUT` | `/api/v1/memberships/{membershipId}/suspension` | `MembershipAdministrationController_setSuspended` |

## notices

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/notices` | `NoticeController_list` |
| `POST` | `/api/v1/notices` | `NoticeController_draft` |
| `GET` | `/api/v1/notices/{noticeId}` | `NoticeController_get` |
| `PATCH` | `/api/v1/notices/{noticeId}` | `NoticeController_edit` |
| `POST` | `/api/v1/notices/{noticeId}/corrections` | `NoticeController_correct` |
| `POST` | `/api/v1/notices/{noticeId}/publish` | `NoticeController_publish` |
| `GET` | `/api/v1/notices/{noticeId}/recipients` | `NoticeController_recipients` |

## onboarding

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/onboarding/membership-requests` | `MembershipController_requestMembership` |
| `GET` | `/api/v1/onboarding/status` | `MembershipController_onboardingStatus` |

## parking-allotments

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/parking-allotments` | `ParkingController_allotments` |
| `POST` | `/api/v1/parking-allotments` | `ParkingController_allot` |
| `GET` | `/api/v1/parking-allotments/{allotmentId}` | `ParkingController_allotment` |
| `POST` | `/api/v1/parking-allotments/{allotmentId}/release` | `ParkingController_release` |

## parking-areas

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/parking-areas` | `ParkingController_areas` |
| `POST` | `/api/v1/parking-areas` | `ParkingController_createArea` |
| `GET` | `/api/v1/parking-areas/{areaId}` | `ParkingController_area` |
| `POST` | `/api/v1/parking-areas/{areaId}/retire` | `ParkingController_retireArea` |
| `POST` | `/api/v1/parking-areas/{areaId}/slots:bulk` | `ParkingController_createSlots` |

## parking-slots

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/parking-slots/{slotId}/retire` | `ParkingController_retireSlot` |

## payouts

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/payouts` | `PayoutController_list` |
| `POST` | `/api/v1/payouts` | `PayoutController_request` |
| `GET` | `/api/v1/payouts/{payoutId}` | `PayoutController_get` |
| `POST` | `/api/v1/payouts/{payoutId}/approve` | `PayoutController_approve` |
| `POST` | `/api/v1/payouts/{payoutId}/cancel` | `PayoutController_cancel` |
| `POST` | `/api/v1/payouts/{payoutId}/execute` | `PayoutController_execute` |
| `POST` | `/api/v1/payouts/{payoutId}/reject` | `PayoutController_reject` |

## polls

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/polls` | `PollController_list` |
| `POST` | `/api/v1/polls` | `PollController_create` |
| `GET` | `/api/v1/polls/{pollId}` | `PollController_get` |
| `POST` | `/api/v1/polls/{pollId}/close` | `PollController_close` |
| `POST` | `/api/v1/polls/{pollId}/responses` | `PollController_respond` |
| `GET` | `/api/v1/polls/{pollId}/responses/mine` | `PollController_mine` |
| `GET` | `/api/v1/polls/{pollId}/results` | `PollController_results` |

## resolutions

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/resolutions/{resolutionId}` | `ResolutionController_get` |
| `GET` | `/api/v1/resolutions/{resolutionId}/ballots` | `ResolutionController_ballots` |
| `POST` | `/api/v1/resolutions/{resolutionId}/ballots` | `ResolutionController_cast` |
| `POST` | `/api/v1/resolutions/{resolutionId}/close` | `ResolutionController_close` |
| `GET` | `/api/v1/resolutions/{resolutionId}/participation` | `ResolutionController_participation` |
| `GET` | `/api/v1/resolutions/{resolutionId}/participation/mine` | `ResolutionController_mine` |
| `GET` | `/api/v1/resolutions/{resolutionId}/receipts/{commitment}` | `ResolutionController_receipt` |
| `GET` | `/api/v1/resolutions/{resolutionId}/rejections` | `ResolutionController_rejections` |
| `GET` | `/api/v1/resolutions/{resolutionId}/tally` | `ResolutionController_tally` |

## session

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/session/society` | `SessionController_selectSociety` |

## societies

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/societies` | `SocietyController_create` |
| `GET` | `/api/v1/societies/{id}` | `SocietyController_get` |
| `GET` | `/api/v1/societies/{societyId}/first-secretary-candidates` | `MembershipAdministrationController_firstSecretaryCandidates` |
| `POST` | `/api/v1/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary` | `MembershipAdministrationController_appointFirstSecretary` |

## society

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/society/settings` | `SocietySettingController_list` |
| `PUT` | `/api/v1/society/settings/{key}` | `SocietySettingController_update` |

## test

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/test/treasurer` | `TreasurerTestController_treasurerOnlyOperation` |

## tickets

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/tickets` | `TicketController_list` |
| `POST` | `/api/v1/tickets` | `TicketController_raise` |
| `GET` | `/api/v1/tickets/mine` | `TicketController_mine` |
| `GET` | `/api/v1/tickets/{ticketId}` | `TicketController_get` |
| `PUT` | `/api/v1/tickets/{ticketId}/assignee` | `TicketController_assign` |
| `PUT` | `/api/v1/tickets/{ticketId}/status` | `TicketController_changeStatus` |

## units

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/units` | `UnitAdministrationController_list` |
| `PUT` | `/api/v1/units/{unitId}` | `UnitAdministrationController_update` |
| `POST` | `/api/v1/units/{unitId}/household-members` | `UnitAdministrationController_addHouseholdMember` |
| `GET` | `/api/v1/units/{unitId}/label-history` | `UnitAdministrationController_labelHistory` |
| `PUT` | `/api/v1/units/{unitId}/lifecycle` | `UnitAdministrationController_updateLifecycle` |
| `GET` | `/api/v1/units/{unitId}/meters` | `UnitAdministrationController_meters` |
| `POST` | `/api/v1/units/{unitId}/meters` | `UnitAdministrationController_addMeter` |
| `GET` | `/api/v1/units/{unitId}/occupancy-history` | `UnitAdministrationController_occupancyHistory` |
| `GET` | `/api/v1/units/{unitId}/owners` | `UnitAdministrationController_owners` |
| `POST` | `/api/v1/units/{unitId}/owners` | `UnitAdministrationController_addOwner` |
| `PUT` | `/api/v1/units/{unitId}/owners/shares` | `UnitAdministrationController_setOwnershipShares` |
| `POST` | `/api/v1/units/{unitId}/owners/{membershipId}/confirmation` | `UnitAdministrationController_confirmOwnership` |
| `GET` | `/api/v1/units/{unitId}/residents` | `UnitAdministrationController_residents` |
| `GET` | `/api/v1/units/{unitId}/vehicles` | `VehicleController_unitVehicles` |
| `POST` | `/api/v1/units/{unitId}/vehicles` | `VehicleController_add` |
| `GET` | `/api/v1/units/{unitId}/vehicles/{vehicleId}` | `VehicleController_vehicle` |
| `DELETE` | `/api/v1/units/{unitId}/vehicles/{vehicleId}` | `VehicleController_retire` |
| `PUT` | `/api/v1/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}` | `VehicleController_issueTag` |
| `POST` | `/api/v1/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}/return` | `VehicleController_returnTag` |

## uploads

| Method | Path | Operation |
|---|---|---|
| `POST` | `/api/v1/uploads` | `UploadController_begin` |
| `GET` | `/api/v1/uploads/{fileId}` | `UploadController_get` |
| `POST` | `/api/v1/uploads/{fileId}/complete` | `UploadController_complete` |

## vendor-bills

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/vendor-bills` | `VendorBillController_list` |
| `POST` | `/api/v1/vendor-bills` | `VendorBillController_record` |
| `GET` | `/api/v1/vendor-bills/{billId}` | `VendorBillController_get` |
| `POST` | `/api/v1/vendor-bills/{billId}/approve` | `VendorBillController_approve` |
| `POST` | `/api/v1/vendor-bills/{billId}/cancel` | `VendorBillController_cancel` |

## vendor-contracts

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/vendor-contracts` | `VendorContractController_list` |
| `POST` | `/api/v1/vendor-contracts` | `VendorContractController_create` |
| `GET` | `/api/v1/vendor-contracts/{contractId}` | `VendorContractController_get` |
| `POST` | `/api/v1/vendor-contracts/{contractId}/termination` | `VendorContractController_terminate` |

## vendors

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/vendors` | `VendorController_list` |
| `POST` | `/api/v1/vendors` | `VendorController_create` |
| `GET` | `/api/v1/vendors/{vendorId}` | `VendorController_get` |
| `PATCH` | `/api/v1/vendors/{vendorId}` | `VendorController_update` |
| `GET` | `/api/v1/vendors/{vendorId}/bank-revisions` | `VendorController_bankRevisions` |
| `POST` | `/api/v1/vendors/{vendorId}/bank-revisions` | `VendorController_proposeBankRevision` |
| `GET` | `/api/v1/vendors/{vendorId}/bank-revisions/{revisionId}` | `VendorController_bankRevision` |
| `POST` | `/api/v1/vendors/{vendorId}/bank-revisions/{revisionId}/approve` | `VendorController_approveBankRevision` |
| `POST` | `/api/v1/vendors/{vendorId}/deactivate` | `VendorController_deactivate` |
| `GET` | `/api/v1/vendors/{vendorId}/outstanding` | `VendorBillController_outstanding` |

## workers

| Method | Path | Operation |
|---|---|---|
| `GET` | `/api/v1/workers` | `WorkerController_all` |
| `POST` | `/api/v1/workers` | `WorkerController_add` |
| `GET` | `/api/v1/workers/{workerId}` | `WorkerController_one` |
| `POST` | `/api/v1/workers/{workerId}/assignments` | `WorkerController_assign` |
| `DELETE` | `/api/v1/workers/{workerId}/assignments/{assignmentId}` | `WorkerController_removeAssignment` |
| `POST` | `/api/v1/workers/{workerId}/deactivate` | `WorkerController_deactivate` |
| `POST` | `/api/v1/workers/{workerId}/decision` | `WorkerController_decide` |
| `GET` | `/api/v1/workers/{workerId}/entries` | `WorkerController_entries` |
| `POST` | `/api/v1/workers/{workerId}/passcode` | `WorkerController_issuePasscode` |
| `POST` | `/api/v1/workers/{workerId}/phone-reveal` | `WorkerController_revealPhone` |
