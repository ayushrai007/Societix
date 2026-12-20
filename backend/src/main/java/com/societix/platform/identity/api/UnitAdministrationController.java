package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.UnitAdministrationService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import com.societix.platform.paging.CursorPage;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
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

    private static UUID requestTenant() {
        return RequestTenantContext.require();
    }
}
