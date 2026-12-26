package com.societix.amenities.api;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.OptBoolean;
import com.societix.amenities.internal.Amenities;
import com.societix.amenities.internal.Amenities.Amenity;
import com.societix.amenities.internal.Amenities.Availability;
import com.societix.amenities.internal.Amenities.Closure;
import com.societix.amenities.internal.Amenities.Kind;
import com.societix.amenities.internal.Amenities.Policy;
import com.societix.amenities.internal.Amenities.Rules;
import com.societix.amenities.internal.Amenities.SlotTemplate;
import com.societix.amenities.internal.Amenities.Unit;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.math.BigDecimal;
import java.net.URI;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Amenity set-up (SOC-240), in the request's verified society. Slot times are times of day in the
 * society's time zone; closures are instants; money is in minor units (paise).
 */
@RestController
@RequestMapping(AmenityController.ENDPOINT)
public class AmenityController {

    static final String ENDPOINT = "/api/v1/amenities";
    private static final String ONE = "/{amenityId}";
    /** Every member of the society, so a resident can see what there is to book. */
    private static final String MEMBERS = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER',"
            + " 'FACILITY_MANAGER', 'AUDITOR', 'OWNER', 'TENANT')";
    /** Who sets up amenities, units, slots and closures. */
    private static final String MANAGERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'FACILITY_MANAGER')";
    /** Booking rules carry fees and restrictions, so only the committee sets them. */
    private static final String COMMITTEE = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";

    private final Amenities amenities;
    private final IdempotentCommands idempotent;

    public AmenityController(Amenities amenities, IdempotentCommands idempotent) {
        this.amenities = amenities;
        this.idempotent = idempotent;
    }

    @GetMapping
    @PreAuthorize(MEMBERS)
    public CursorPage<Amenity> list(@RequestParam(required = false) Boolean active,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        return amenities.page(RequestTenantContext.require(), active, Cursors.decode(cursor), Cursors.limit(limit));
    }

    /** One amenity with its units, weekly slots and current booking rules. */
    @GetMapping(ONE)
    @PreAuthorize(MEMBERS)
    public Amenity get(@PathVariable UUID amenityId) {
        return amenities.get(RequestTenantContext.require(), amenityId);
    }

    @PostMapping
    @PreAuthorize(MANAGERS)
    public ResponseEntity<Amenity> create(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewAmenity request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/amenities", idempotencyKey, List.of(actor, request), Amenity.class,
                () -> {
                    Amenity amenity = amenities.create(tenant, actor, request.name(), request.location(), request.kind());
                    return ResponseEntity.created(URI.create(ENDPOINT + "/" + amenity.id())).body(amenity);
                });
    }

    @PatchMapping(ONE)
    @PreAuthorize(MANAGERS)
    public Amenity update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch, @Valid @RequestBody AmenityChange request) {
        return amenities.update(RequestTenantContext.require(), actor(jwt), amenityId,
                ExpectedVersion.of(request.expectedVersion(), ifMatch), request.name(), request.location(),
                request.active());
    }

    @PostMapping(ONE + "/units")
    @PreAuthorize(MANAGERS)
    public ResponseEntity<Unit> addUnit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewUnit request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/amenities/units", idempotencyKey,
                List.of(actor, amenityId, request), Unit.class, () -> ResponseEntity.created(URI.create(ENDPOINT + "/" + amenityId))
                        .body(amenities.addUnit(tenant, actor, amenityId, request.label())));
    }

    @PostMapping(ONE + "/units/{unitId}/deactivate")
    @PreAuthorize(MANAGERS)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deactivateUnit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId, @PathVariable UUID unitId) {
        amenities.deactivateUnit(RequestTenantContext.require(), actor(jwt), amenityId, unitId);
    }

    @PostMapping(ONE + "/slot-templates")
    @PreAuthorize(MANAGERS)
    public ResponseEntity<SlotTemplate> addSlotTemplate(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewSlotTemplate request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/amenities/slot-templates", idempotencyKey,
                List.of(actor, amenityId, request), SlotTemplate.class, () -> ResponseEntity.created(URI.create(ENDPOINT + "/" + amenityId))
                        .body(amenities.addSlotTemplate(tenant, actor, amenityId, request.weekday(),
                                request.localStart(), request.durationMinutes(), request.capacity())));
    }

    @PostMapping(ONE + "/slot-templates/{slotTemplateId}/deactivate")
    @PreAuthorize(MANAGERS)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deactivateSlotTemplate(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @PathVariable UUID slotTemplateId) {
        amenities.deactivateSlotTemplate(RequestTenantContext.require(), actor(jwt), amenityId, slotTemplateId);
    }

    /** Every version of the booking rules, newest first. */
    @GetMapping(ONE + "/policies")
    @PreAuthorize(MEMBERS)
    public CursorPage<Policy> policies(@PathVariable UUID amenityId) {
        return new CursorPage<>(amenities.policies(RequestTenantContext.require(), amenityId), null);
    }

    @GetMapping(ONE + "/policies/{version}")
    @PreAuthorize(MEMBERS)
    public Policy policy(@PathVariable UUID amenityId, @PathVariable int version) {
        return amenities.policy(RequestTenantContext.require(), amenityId, version);
    }

    /** Adds the next version of the booking rules; the version before it ends at the same moment. */
    @PostMapping(ONE + "/policies")
    @PreAuthorize(COMMITTEE)
    public ResponseEntity<Policy> addPolicy(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewPolicy request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/amenities/policies", idempotencyKey,
                List.of(actor, amenityId, request), Policy.class, () -> {
                    Policy policy = amenities.addPolicy(tenant, actor, amenityId, request.expectedCurrentVersion(),
                            request.rules());
                    return ResponseEntity.created(URI.create(ENDPOINT + "/" + amenityId + "/policies/"
                            + policy.version())).body(policy);
                });
    }

    /** Closures that have not ended and are not cancelled. */
    @GetMapping(ONE + "/closures")
    @PreAuthorize(MEMBERS)
    public CursorPage<Closure> closures(@PathVariable UUID amenityId) {
        return new CursorPage<>(amenities.closures(RequestTenantContext.require(), amenityId), null);
    }

    @PostMapping(ONE + "/closures")
    @PreAuthorize(MANAGERS)
    public ResponseEntity<Closure> addClosure(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewClosure request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/amenities/closures", idempotencyKey,
                List.of(actor, amenityId, request), Closure.class, () -> ResponseEntity.created(URI.create(ENDPOINT + "/" + amenityId + "/closures"))
                        .body(amenities.addClosure(tenant, actor, amenityId, request.from(), request.to(),
                                request.reason())));
    }

    @PostMapping(ONE + "/closures/{closureId}/cancel")
    @PreAuthorize(MANAGERS)
    public Closure cancelClosure(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID amenityId,
            @PathVariable UUID closureId) {
        return amenities.cancelClosure(RequestTenantContext.require(), actor(jwt), amenityId, closureId);
    }

    /** The slots of one day, in the society's time zone, that no closure covers. */
    @GetMapping(ONE + "/availability")
    @PreAuthorize(MEMBERS)
    public Availability availability(@PathVariable UUID amenityId, @RequestParam LocalDate date) {
        return amenities.availability(RequestTenantContext.require(), amenityId, date);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    public record NewAmenity(@NotBlank @Size(max = 80) String name, @Size(max = 120) String location,
                             @NotNull Kind kind) {}

    /** A field left out keeps its value. An empty {@code location} clears it. */
    public record AmenityChange(
            @PositiveOrZero Long expectedVersion,
            @Size(max = 80) @Pattern(regexp = "(?s).*\\S.*", message = "must not be blank") String name,
            @Size(max = 120) String location, Boolean active) {}

    public record NewUnit(@NotBlank @Size(max = 60) String label) {}

    /** {@code localStart} is a time of day such as {@code 06:30}, in the society's time zone. */
    public record NewSlotTemplate(@NotNull DayOfWeek weekday, @NotNull @TimeOfDay LocalTime localStart,
                                  @NotNull @Min(15) @Max(1440) Integer durationMinutes,
                                  @NotNull @Min(1) @Max(1000) Integer capacity) {}

    /** The ten booking rules, and optionally the version this one replaces (0 when there is none). */
    public record NewPolicy(
            @PositiveOrZero Integer expectedCurrentVersion,
            @NotNull @Min(0) @Max(365) Integer advanceDays, @Min(1) @Max(1000) Integer maxPerUnitPerPeriod,
            @NotNull Boolean approvalRequired,
            @NotNull @PositiveOrZero @Digits(integer = 18, fraction = 0) BigDecimal feeMinor,
            @NotNull @PositiveOrZero @Digits(integer = 18, fraction = 0) BigDecimal depositMinor,
            @NotNull Boolean guestAllowed,
            @NotNull @PositiveOrZero @Digits(integer = 18, fraction = 0) BigDecimal guestFeeMinor,
            @NotNull @Min(0) @Max(43200) Integer cooldownMinutes, @Size(max = 4000) String rulesText,
            @Size(max = 200) String restrictionBylawReference) {
        Rules rules() {
            // Whole paise: a fractional amount is refused by validation before this is called.
            return new Rules(advanceDays, maxPerUnitPerPeriod, approvalRequired, feeMinor.longValueExact(),
                    depositMinor.longValueExact(), guestAllowed, guestFeeMinor.longValueExact(), cooldownMinutes,
                    rulesText, restrictionBylawReference);
        }
    }

    public record NewClosure(@NotNull Instant from, @NotNull Instant to, @NotBlank @Size(max = 300) String reason) {}

    /** A time of day to the minute, such as {@code 06:30}. Seconds are refused, not dropped. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
    @JacksonAnnotationsInside
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "HH:mm", lenient = OptBoolean.FALSE)
    @interface TimeOfDay {}
}
