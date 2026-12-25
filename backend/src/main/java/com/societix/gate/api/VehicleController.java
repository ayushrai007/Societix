package com.societix.gate.api;

import com.societix.gate.internal.Vehicles;
import com.societix.gate.internal.Vehicles.Tag;
import com.societix.gate.internal.Vehicles.Vehicle;
import com.societix.gate.vehicles.RegistrationInUseException;
import com.societix.gate.vehicles.TagKind;
import com.societix.gate.vehicles.VehicleKind;
import com.societix.gate.vehicles.VehicleRegister;
import com.societix.gate.vehicles.VehicleRegister.NewVehicle;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The vehicle register (SOC-126), in the request's verified society. */
@RestController
@RequestMapping("/api/v1")
public class VehicleController {

    private static final String READERS =
            "hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')";
    private static final String WRITERS = "hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";
    private static final String COMMITTEE = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";

    private final Vehicles vehicles;

    public VehicleController(Vehicles vehicles) {
        this.vehicles = vehicles;
    }

    @GetMapping("/units/{unitId}/vehicles")
    @PreAuthorize(READERS)
    public CursorPage<VehicleResponse> unitVehicles(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID unitId, @RequestParam(defaultValue = "false") boolean includeRetired) {
        return new CursorPage<>(vehicles.ofUnit(RequestTenantContext.require(), actor(jwt), unitId,
                manages(authentication, true), includeRetired).stream().map(VehicleResponse::full).toList(), null);
    }

    @GetMapping("/units/{unitId}/vehicles/{vehicleId}")
    @PreAuthorize(READERS)
    public VehicleResponse vehicle(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID unitId, @PathVariable UUID vehicleId) {
        return VehicleResponse.full(vehicles.one(RequestTenantContext.require(), actor(jwt), unitId, vehicleId,
                manages(authentication, true)));
    }

    @PostMapping("/units/{unitId}/vehicles")
    @PreAuthorize(WRITERS)
    public ResponseEntity<VehicleResponse> add(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID unitId, @Valid @RequestBody NewVehicleRequest request) {
        try {
            VehicleRegister.normalise(request.registrationNumber());
        } catch (IllegalArgumentException exception) {
            throw new BadRequestException("Validation failed", exception.getMessage(), null);
        }
        Vehicle vehicle;
        try {
            vehicle = vehicles.add(RequestTenantContext.require(), actor(jwt), manages(authentication, false),
                    new NewVehicle(unitId, request.registrationNumber(), request.kind(), request.makeModel(),
                            request.ownerMembershipId()));
        } catch (RegistrationInUseException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage());
        }
        return ResponseEntity.created(URI.create("/api/v1/units/" + unitId + "/vehicles/" + vehicle.id()))
                .body(VehicleResponse.full(vehicle));
    }

    @DeleteMapping("/units/{unitId}/vehicles/{vehicleId}")
    @PreAuthorize(WRITERS)
    public ResponseEntity<Void> retire(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID unitId, @PathVariable UUID vehicleId) {
        vehicles.retire(RequestTenantContext.require(), actor(jwt), unitId, vehicleId, manages(authentication, false));
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}")
    @PreAuthorize(COMMITTEE)
    public VehicleResponse issueTag(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID unitId,
            @PathVariable UUID vehicleId, @PathVariable UUID tagId, @Valid @RequestBody NewTag request) {
        return VehicleResponse.full(vehicles.issueTag(RequestTenantContext.require(), actor(jwt), unitId, vehicleId,
                tagId, new Vehicles.NewTag(request.kind(), request.reference(), request.issuedOn())));
    }

    @PostMapping("/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}/return")
    @PreAuthorize(COMMITTEE)
    public VehicleResponse returnTag(@PathVariable UUID unitId, @PathVariable UUID vehicleId, @PathVariable UUID tagId) {
        return VehicleResponse.full(vehicles.returnTag(RequestTenantContext.require(), unitId, vehicleId, tagId));
    }

    @GetMapping("/me/vehicles")
    @PreAuthorize(READERS)
    public CursorPage<VehicleResponse> mine(@AuthenticationPrincipal Jwt jwt) {
        return new CursorPage<>(vehicles.mine(RequestTenantContext.require(), actor(jwt)).stream()
                .map(VehicleResponse::full).toList(), null);
    }

    /** For guards: registration numbers are masked, and no owner, model or tag is shown. */
    @GetMapping("/gate/vehicles")
    @PreAuthorize("hasRole('GUARD')")
    public CursorPage<VehicleResponse> forGuard(@RequestParam(required = false) String registration,
                                @RequestParam(required = false) UUID unitId) {
        if ((registration == null) == (unitId == null)) {
            throw new BadRequestException("Validation failed", "Give either registration or unitId", null);
        }
        return new CursorPage<>(vehicles.forGuard(RequestTenantContext.require(), registration, unitId).stream()
                .map(VehicleResponse::masked).toList(), null);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    /** Whether the caller acts for the whole society: the committee, and for reads also the auditor. */
    private static boolean manages(Authentication authentication, boolean reading) {
        return authentication.getAuthorities().stream().anyMatch(authority ->
                Role.COMMITTEE_ROLES.stream().anyMatch(role -> role.authority().equals(authority.getAuthority()))
                        || (reading && Role.AUDITOR.authority().equals(authority.getAuthority())));
    }

    public record NewVehicleRequest(@NotBlank @Size(max = 20) String registrationNumber, @NotNull VehicleKind kind,
                                    @Size(max = 80) String makeModel, UUID ownerMembershipId) {}

    public record NewTag(@NotNull TagKind kind, @NotBlank @Size(max = 64) String reference, LocalDate issuedOn) {}

    public record VehicleResponse(UUID id, UUID unitId, String unitLabel, String wing, String registrationNumber, VehicleKind kind,
                                  String makeModel, UUID ownerMembershipId, String status, Instant registeredAt,
                                  Instant retiredAt, List<Tag> tags) {
        static VehicleResponse full(Vehicle vehicle) {
            return new VehicleResponse(vehicle.id(), vehicle.unitId(), vehicle.unitLabel(), vehicle.wing(), vehicle.registrationNumber(),
                    vehicle.kind(), vehicle.makeModel(), vehicle.ownerMembershipId(), vehicle.status(),
                    vehicle.registeredAt(), vehicle.retiredAt(), vehicle.tags());
        }

        static VehicleResponse masked(Vehicle vehicle) {
            return new VehicleResponse(vehicle.id(), vehicle.unitId(), vehicle.unitLabel(), vehicle.wing(),
                    VehicleRegister.mask(vehicle.normalisedRegistration()), vehicle.kind(), null, null,
                    vehicle.status(), null, null, List.of());
        }
    }
}
