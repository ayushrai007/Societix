package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.UnitAdministrationService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import com.societix.platform.paging.CursorPage;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/v1/units")
@PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
public class UnitAdministrationController {

    private final UnitAdministrationService units;

    public UnitAdministrationController(UnitAdministrationService units) {
        this.units = units;
    }

    @GetMapping
    public UnitPageResponse list(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int size) {
        return units.list(requestTenant(), page, size);
    }

    @PutMapping("/{unitId}")
    public UnitResponse update(
            @PathVariable UUID unitId, @Valid @RequestBody UnitUpdateRequest request) {
        return units.update(requestTenant(), unitId, request);
    }

    @GetMapping("/{unitId}/occupancy-history")
    public UnitOccupancyHistoryPageResponse occupancyHistory(
            @PathVariable UUID unitId,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int size) {
        return units.occupancyHistory(requestTenant(), unitId, page, size);
    }

    @PutMapping("/{unitId}/lifecycle")
    public UnitResponse updateLifecycle(
            @PathVariable UUID unitId, @Valid @RequestBody UnitLifecycleUpdateRequest request) {
        return units.updateLifecycle(requestTenant(), unitId, request.lifecycleState(), request.expectedVersion());
    }

    /** Earlier (block, label) pairs of the unit, newest first (SOC-18). */
    @GetMapping("/{unitId}/label-history")
    public CursorPage<UnitLabelHistoryResponse> labelHistory(@PathVariable UUID unitId) {
        return new CursorPage<>(units.labelHistory(requestTenant(), unitId), null);
    }

    @GetMapping("/{unitId}/meters")
    public CursorPage<UnitMeterResponse> meters(@PathVariable UUID unitId) {
        return new CursorPage<>(units.meters(requestTenant(), unitId), null);
    }

    @PostMapping("/{unitId}/meters")
    public CursorPage<UnitMeterResponse> addMeter(
            @PathVariable UUID unitId, @Valid @RequestBody UnitMeterRequest request) {
        return new CursorPage<>(units.addMeter(requestTenant(), unitId, request), null);
    }

    /** The unit's current owners and shares. A small list, so one page with no cursor (SOC-17). */
    @GetMapping("/{unitId}/owners")
    public UnitOwnersResponse owners(@PathVariable UUID unitId) {
        return units.owners(requestTenant(), unitId);
    }

    /** Who currently lives in or looks after the unit (SOC-17). */
    @GetMapping("/{unitId}/residents")
    public CursorPage<UnitResidentResponse> residents(@PathVariable UUID unitId) {
        return new CursorPage<>(units.residents(requestTenant(), unitId), null);
    }

    @PostMapping("/{unitId}/owners")
    public UnitOwnersResponse addOwner(
            @PathVariable UUID unitId, @Valid @RequestBody AddUnitOwnerRequest request) {
        return units.addOwner(requestTenant(), unitId, request);
    }

    /** The Secretary confirms an ownership inferred from old residence records, keeping its dates (SOC-17). */
    @PostMapping("/{unitId}/owners/{membershipId}/confirmation")
    public UnitOwnersResponse confirmOwnership(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID unitId, @PathVariable UUID membershipId) {
        return units.confirmOwnership(requestTenant(), unitId, membershipId, jwt.getSubject());
    }

    /** The Secretary records explicit shares for the unit's current owners (SOC-17). */
    @PutMapping("/{unitId}/owners/shares")
    public UnitOwnersResponse setOwnershipShares(
            @PathVariable UUID unitId, @Valid @RequestBody OwnershipSharesRequest request) {
        return units.setOwnershipShares(requestTenant(), unitId, request);
    }

    @PostMapping("/{unitId}/household-members")
    public CursorPage<UnitResidentResponse> addHouseholdMember(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID unitId,
            @Valid @RequestBody HouseholdMemberRequest request) {
        return new CursorPage<>(units.addHouseholdMember(requestTenant(), unitId, request, jwt.getSubject()), null);
    }

    private static UUID requestTenant() {
        return RequestTenantContext.require();
    }
}
