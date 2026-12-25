package com.societix.gate.api;

import com.societix.gate.internal.Parking;
import com.societix.gate.internal.Parking.Allotment;
import com.societix.gate.internal.Parking.Area;
import com.societix.gate.internal.Parking.AreaDetail;
import com.societix.gate.internal.Parking.AreaKind;
import com.societix.gate.internal.Parking.BulkSlots;
import com.societix.gate.internal.Parking.Slot;
import com.societix.gate.vehicles.VehicleKind;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Parking areas, slots and allotments (SOC-127), in the request's verified society. */
@RestController
@RequestMapping("/api/v1")
public class ParkingController {

    private static final String COMMITTEE = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";
    private static final String COMMITTEE_OR_AUDITOR = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')";

    private final Parking parking;

    public ParkingController(Parking parking) {
        this.parking = parking;
    }

    @GetMapping("/parking-areas")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public CursorPage<Area> areas() {
        return new CursorPage<>(parking.areas(RequestTenantContext.require()), null);
    }

    @GetMapping("/parking-areas/{areaId}")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public AreaDetail area(@PathVariable UUID areaId) {
        return parking.area(RequestTenantContext.require(), areaId);
    }

    @PostMapping("/parking-areas")
    @PreAuthorize(COMMITTEE)
    public ResponseEntity<Area> createArea(@Valid @RequestBody NewArea request) {
        Area area = parking.createArea(RequestTenantContext.require(), request.name(), request.kind(), request.covered());
        return ResponseEntity.created(URI.create("/api/v1/parking-areas/" + area.id())).body(area);
    }

    @PostMapping("/parking-areas/{areaId}/slots:bulk")
    @PreAuthorize(COMMITTEE)
    public BulkSlots createSlots(@PathVariable UUID areaId, @Valid @RequestBody NewSlots request) {
        return parking.createSlots(RequestTenantContext.require(), areaId, request.prefix(), request.from(),
                request.to(), request.vehicleKind());
    }

    @PostMapping("/parking-areas/{areaId}/retire")
    @PreAuthorize(COMMITTEE)
    public Area retireArea(@PathVariable UUID areaId) {
        return parking.retireArea(RequestTenantContext.require(), areaId);
    }

    @PostMapping("/parking-slots/{slotId}/retire")
    @PreAuthorize(COMMITTEE)
    public Slot retireSlot(@PathVariable UUID slotId) {
        return parking.retireSlot(RequestTenantContext.require(), slotId);
    }

    @GetMapping("/parking-allotments")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public CursorPage<Allotment> allotments(@RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) UUID slotId, @RequestParam(defaultValue = "true") boolean active,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return parking.allotments(RequestTenantContext.require(), unitId, slotId, active, limit, cursor);
    }

    @GetMapping("/parking-allotments/{allotmentId}")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public Allotment allotment(@PathVariable UUID allotmentId) {
        return parking.allotment(RequestTenantContext.require(), allotmentId);
    }

    @PostMapping("/parking-allotments")
    @PreAuthorize(COMMITTEE)
    public ResponseEntity<Allotment> allot(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody NewAllotment request) {
        Allotment allotment = parking.allot(RequestTenantContext.require(), actor(jwt), new Parking.NewAllotment(
                request.slotId(), request.unitId(), request.vehicleId(), request.validFrom(), request.validUntil()));
        return ResponseEntity.created(URI.create("/api/v1/parking-allotments/" + allotment.id())).body(allotment);
    }

    @PostMapping("/parking-allotments/{allotmentId}/release")
    @PreAuthorize(COMMITTEE)
    public Allotment release(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID allotmentId) {
        return parking.release(RequestTenantContext.require(), actor(jwt), allotmentId);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    public record NewArea(@NotBlank @Size(max = 80) String name, @NotNull AreaKind kind, boolean covered) {}

    public record NewSlots(@NotBlank @Size(max = 30) String prefix, @NotNull @Min(0) Integer from,
                           @NotNull @Min(0) Integer to, @NotNull VehicleKind vehicleKind) {}

    /** {@code validUntil} is the first day the slot is free again; leave it out for an open-ended allotment. */
    public record NewAllotment(@NotNull UUID slotId, @NotNull UUID unitId, UUID vehicleId, LocalDate validFrom,
                               LocalDate validUntil) {}
}
