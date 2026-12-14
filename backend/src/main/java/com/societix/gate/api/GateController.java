package com.societix.gate.api;

import com.societix.gate.internal.GateOperations;
import com.societix.platform.BadRequestException;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.identity.resident.ResidentDirectory.Unit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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
@RequestMapping("/api/v1/gate")
public class GateController {
    private final GateOperations operations;

    public GateController(GateOperations operations) {
        this.operations = operations;
    }

    @PostMapping("/sync")
    @PreAuthorize("hasRole('GUARD')")
    public PushResult push(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Push request) {
        return operations.push(RequestTenantContext.require(), UUID.fromString(jwt.getClaimAsString("userId")), request);
    }

    @GetMapping("/sync")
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
        throw new BadRequestException("Invalid sync cursor", "Expected a non-negative cursor", "SOC-400-VALIDATION");
    }

    @GetMapping("/units")
    @PreAuthorize("hasRole('GUARD')")
    public List<Unit> units(@RequestParam(required = false) UUID after) {
        return operations.units(RequestTenantContext.require(), after);
    }

    @GetMapping("/visits")
    @PreAuthorize("hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')")
    public List<Operation> pending(@AuthenticationPrincipal Jwt jwt) {
        return operations.pending(RequestTenantContext.require(), UUID.fromString(jwt.getClaimAsString("userId")));
    }

    @PutMapping("/visits/{visitId}/decision")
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
            @NotBlank @Size(max = 120) String visitorName,
            @NotNull @Pattern(regexp = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}:[0-9]{12}") String operationId,
            @NotNull @Pattern(regexp = "[0-9]{13}:[0-9]{12}") String hlc,
            @Pattern(regexp = "[0-9a-f-]{36}:[0-9]{12}") String retryOf) {
        public CheckIn(UUID visitId, UUID unitId, String routingVersion, UUID capturedBy, String visitorName,
                       String operationId, String hlc) {
            this(visitId, unitId, routingVersion, capturedBy, visitorName, operationId, hlc, null);
        }
    }

    public enum Decision { APPROVED, DENIED }

    public record Decide(@NotNull Decision decision) {}

    public record PushResult(List<String> accepted, List<String> rejected) {}

    public record Operation(String cursor, String operationId, UUID visitId, UUID unitId,
                            String kind, String visitorName, String hlc) {}
}
