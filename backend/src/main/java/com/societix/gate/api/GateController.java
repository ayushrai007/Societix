package com.societix.gate.api;

import com.societix.gate.internal.GateOperations;
import com.societix.gate.internal.GateVisits;
import com.societix.platform.BadRequestException;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.identity.resident.ResidentDirectory.Unit;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class GateController {
    private final GateOperations operations;

    private final GateVisits visits;

    public GateController(GateOperations operations, GateVisits visits) {
        this.operations = operations;
        this.visits = visits;
    }

    @PostMapping("/gate/sync")
    @PreAuthorize("hasRole('GUARD')")
    public PushResult push(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Push request) {
        return operations.pushFromGuard(RequestTenantContext.require(), actor(jwt), jwt.getClaimAsInstant("auth_time"), request);
    }

    @GetMapping("/gate/sync")
    @PreAuthorize("hasRole('GUARD')")
    public List<Operation> pull(@RequestParam(defaultValue = "0") String after) {
        try {
            long cursor = Long.parseLong(after);
            if (cursor >= 0) {
                return operations.pull(RequestTenantContext.require(), cursor);
            }
        } catch (NumberFormatException ignored) {
            // Return the same validation response for all malformed cursors.
        }
        throw new BadRequestException("Invalid sync cursor", "Expected a non-negative cursor", null);
    }

    @GetMapping("/gate/units")
    @PreAuthorize("hasRole('GUARD')")
    public CursorPage<Unit> units(@RequestParam(required = false) String cursor) {
        List<Unit> units = operations.units(RequestTenantContext.require(), unitAfter(cursor));
        // A full page may have more after it; the next call with this cursor returns the rest or none.
        String next = units.size() < UNIT_PAGE ? null : Cursors.encode(units.getLast().unitId().toString());
        return new CursorPage<>(units, next);
    }

    private static final int UNIT_PAGE = 100;

    private static UUID unitAfter(String cursor) {
        String key = Cursors.decode(cursor);
        if (key == null) {
            return null;
        }
        try {
            return UUID.fromString(key);
        } catch (IllegalArgumentException exception) {
            throw Cursors.invalidCursor();
        }
    }

    @GetMapping("/me/visits")
    @PreAuthorize("hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')")
    public VisitPage residentVisits(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) State state, @RequestParam(required = false) Long cursor) {
        return visits.page(RequestTenantContext.require(), actor(jwt), null, state, null, null, false, cursor);
    }

    @GetMapping("/gate/visits")
    @PreAuthorize("hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')")
    public VisitPage committeeVisits(@RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) State state, @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to, @RequestParam(defaultValue = "false") boolean overstaying,
            @RequestParam(required = false) Long cursor) {
        return visits.page(RequestTenantContext.require(), null, unitId, state, from, to, overstaying, cursor);
    }

    @GetMapping("/gate/entry-points")
    @PreAuthorize("hasAnyRole('GUARD', 'SECRETARY')")
    public CursorPage<EntryPoint> entryPoints() {
        // A society has a handful of entry points, so they come in one page.
        return new CursorPage<>(visits.entryPoints(RequestTenantContext.require()), null);
    }

    @PostMapping("/gate/entry-points")
    @PreAuthorize("hasRole('SECRETARY')")
    public EntryPoint createEntryPoint(@Valid @RequestBody NewEntryPoint request) {
        return visits.createEntryPoint(RequestTenantContext.require(), request);
    }

    @GetMapping("/gate/retention")
    @PreAuthorize("hasRole('GUARD')")
    public Retention retention() {
        return new Retention(visits.retentionDays(RequestTenantContext.require()));
    }

    @PutMapping("/gate/policy")
    @PreAuthorize("hasRole('SECRETARY')")
    public Policy updatePolicy(@Valid @RequestBody Policy policy) {
        return visits.updatePolicy(RequestTenantContext.require(), policy);
    }

    @PostMapping("/gate/shifts")
    @PreAuthorize("hasRole('GUARD')")
    public Shift startShift(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Device request) {
        return operations.startShift(RequestTenantContext.require(), actor(jwt), jwt.getClaimAsInstant("auth_time"), request);
    }

    @PostMapping("/gate/shifts/{id}/end")
    @PreAuthorize("hasRole('GUARD')")
    public Shift endShift(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return visits.endShift(RequestTenantContext.require(), actor(jwt), id);
    }

    @PostMapping("/gate/visits/{visitId}/exit")
    @PreAuthorize("hasRole('GUARD')")
    public Operation exit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID visitId) {
        return operations.exit(RequestTenantContext.require(), actor(jwt), visitId);
    }

    @PutMapping("/gate/visits/{visitId}/fallback")
    @PreAuthorize("hasAnyRole('GUARD', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')")
    public Operation fallback(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID visitId,
            @Valid @RequestBody Fallback request) {
        return operations.fallback(RequestTenantContext.require(), actor(jwt), visitId, request);
    }

    @PutMapping("/me/delivery-preference")
    @PreAuthorize("hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')")
    public DeliveryPreference deliveryPreference(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody DeliveryPreference preference) {
        return visits.deliveryPreference(RequestTenantContext.require(), actor(jwt), preference);
    }

    @PutMapping("/gate/parcels/{id}")
    @PreAuthorize("hasRole('GUARD')")
    public Parcel receiveParcel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @Valid @RequestBody NewParcel request) {
        return visits.receiveParcel(RequestTenantContext.require(), actor(jwt), id, request);
    }

    @PostMapping("/gate/parcels/{id}/collect")
    @PreAuthorize("hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')")
    public Parcel collectParcel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return visits.collectParcel(RequestTenantContext.require(), actor(jwt), id);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    @PutMapping("/gate/visits/{visitId}/decision")
    @PreAuthorize("hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')")
    public Operation decide(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID visitId,
                            @Valid @RequestBody Decide request) {
        return operations.decide(RequestTenantContext.require(), UUID.fromString(jwt.getClaimAsString("userId")),
                visitId, request.decision());
    }

    public record Push(@NotNull UUID deviceId,
                       @NotNull @Pattern(regexp = "[0-9a-f]{64}") String deviceKey,
                       @NotNull @Size(min = 1, max = 100) List<@NotNull @Valid CheckIn> operations) {
        @Override
        public String toString() {
            return "Gate push (device=" + deviceId + ")";
        }
    }

    public record CheckIn(
            @NotNull UUID visitId,
            @NotNull UUID unitId,
            @NotNull @Pattern(regexp = "[0-9a-f]{64}") String routingVersion,
            @NotNull UUID capturedBy,
            @Size(max = 120) String visitorName,
            @NotNull @Pattern(regexp = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}:[0-9]{12}") String operationId,
            @NotNull @Pattern(regexp = "[0-9]{13}:[0-9]{12}") String hlc,
            @Pattern(regexp = "[0-9a-f-]{36}:[0-9]{12}") String retryOf,
            Category category, boolean personalDataExpired) {
        public CheckIn(UUID visitId, UUID unitId, String routingVersion, UUID capturedBy, String visitorName,
                       String operationId, String hlc) {
            this(visitId, unitId, routingVersion, capturedBy, visitorName, operationId, hlc, null, Category.GUEST, false);
        }
        public CheckIn(UUID visitId, UUID unitId, String routingVersion, UUID capturedBy, String visitorName,
                       String operationId, String hlc, String retryOf) {
            this(visitId, unitId, routingVersion, capturedBy, visitorName, operationId, hlc, retryOf, Category.GUEST, false);
        }

        public CheckIn {
            category = category == null ? Category.GUEST : category;
        }

        @AssertTrue
        @JsonIgnore
        public boolean isPersonalDataValid() {
            return personalDataExpired ? visitorName == null : visitorName != null && !visitorName.isBlank();
        }
    }

    public enum State { INVITED, ARRIVED, AWAITING_HOST, TIMED_OUT, ADMITTED, DENIED, EXPIRED, REVOKED, EXITED }
    public enum Category { GUEST, DELIVERY, CAB, SERVICE_PROVIDER, DAILY_HELP, STAFF, CONTRACTOR, OTHER }
    public enum TimeoutAction { DENY, ESCALATE_TO_COMMITTEE_ON_DUTY, GUARD_DECIDES_WITH_REASON }
    public enum EntryKind { PEDESTRIAN, VEHICLE, SERVICE }
    public enum DeliveryMode { ASK, LEAVE_AT_GATE, ALLOW_TO_DOOR }

    public record Device(@NotNull UUID deviceId, @NotNull @Pattern(regexp = "[0-9a-f]{64}") String deviceKey,
                         UUID entryPointId) {
        @Override
        public String toString() {
            return "Gate device " + deviceId;
        }
    }
    public record EntryPoint(UUID id, String name, EntryKind kind) {}
    public record NewEntryPoint(@NotBlank @Size(max = 80) String name, @NotNull EntryKind kind) {}
    public record Retention(int retentionDays) {}
    public record Shift(UUID id, UUID entryPointId, Instant startedAt, Instant endedAt, int retentionDays) {}
    public record Policy(@Min(1) @Max(86400) int approvalTimeoutSeconds, @NotNull TimeoutAction onTimeout,
            UUID dutyMembershipId, @NotNull DeliveryMode deliveryDefault, LocalTime quietStart, LocalTime quietEnd,
            @NotBlank @Size(max = 80) String timeZone, @Min(1) @Max(30) int retentionDays) {}
    public record Fallback(@NotNull Decision decision, @NotBlank @Pattern(regexp = "[A-Z][A-Z0-9_]{0,63}")
                           String reasonCode) {}
    public record DeliveryPreference(@NotNull UUID unitId, @NotNull DeliveryMode mode, Instant validUntil) {}
    public record NewParcel(@NotNull UUID unitId, @NotBlank @Size(max = 80) String carrier) {}
    public record Parcel(UUID id, UUID unitId, String carrier, Instant receivedAt, Instant collectedAt) {}
    public record Visit(UUID visitId, UUID unitId, Category category, UUID entryPointId, State state,
            long version, String entryMode, String reasonCode, UUID invitedByMembershipId, UUID passId,
            Instant expectedFrom, Instant expectedUntil, Instant arrivedAt, Instant decidedAt, Instant exitedAt,
            UUID creatingDeviceId, UUID decisionActorId, String decisionActorKind, String visitorName, Instant redactAt) {}
    public record VisitPage(List<Visit> items, Long nextCursor) {}

    public enum Decision { APPROVED, DENIED }

    public record Decide(@NotNull Decision decision) {}

    public record PushResult(List<String> accepted, List<String> rejected) {}

    public record Operation(String cursor, String operationId, UUID visitId, UUID unitId,
                            String kind, String visitorName, String hlc, Category category, Instant redactAt, int retentionDays) {}
}
