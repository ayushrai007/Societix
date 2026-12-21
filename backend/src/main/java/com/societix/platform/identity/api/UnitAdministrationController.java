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

    /** The unit's current owners and shares. A small list, so one page with no cursor (SOC-17). */
    @GetMapping("/{unitId}/owners")
    public CursorPage<UnitOwnerResponse> owners(@PathVariable UUID unitId) {
        return new CursorPage<>(units.owners(requestTenant(), unitId), null);
    }

    /** Who currently lives in or looks after the unit (SOC-17). */
    @GetMapping("/{unitId}/residents")
    public CursorPage<UnitResidentResponse> residents(@PathVariable UUID unitId) {
        return new CursorPage<>(units.residents(requestTenant(), unitId), null);
    }

    @PostMapping("/{unitId}/owners")
    public CursorPage<UnitOwnerResponse> addOwner(
            @PathVariable UUID unitId, @Valid @RequestBody AddUnitOwnerRequest request) {
        return new CursorPage<>(units.addOwner(requestTenant(), unitId, request), null);
    }

    /** The Secretary records explicit shares for the unit's current owners (SOC-17). */
    @PutMapping("/{unitId}/owners/shares")
    public CursorPage<UnitOwnerResponse> setOwnershipShares(
            @PathVariable UUID unitId, @Valid @RequestBody OwnershipSharesRequest request) {
        return new CursorPage<>(units.setOwnershipShares(requestTenant(), unitId, request), null);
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
