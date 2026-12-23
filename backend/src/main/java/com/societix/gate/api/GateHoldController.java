package com.societix.gate.api;

import com.societix.gate.internal.GateHolds;
import com.societix.gate.internal.GateHolds.Hold;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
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
import org.springframework.web.bind.annotation.RestController;

/** Incident holds on gate visits (SOC-141), in the request's verified society. */
@RestController
@RequestMapping("/api/v1/gate")
public class GateHoldController {

    private final GateHolds holds;

    public GateHoldController(GateHolds holds) {
        this.holds = holds;
    }

    @PostMapping("/visits/{visitId}/holds")
    @PreAuthorize("hasRole('SECRETARY')")
    public ResponseEntity<Hold> place(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID visitId,
                                      @Valid @RequestBody NewHold request) {
        Hold hold = holds.place(RequestTenantContext.require(), actor(jwt), visitId, request.reason());
        return ResponseEntity.created(URI.create("/api/v1/gate/holds/" + hold.id())).body(hold);
    }

    @GetMapping("/holds")
    @PreAuthorize("hasAnyRole('SECRETARY', 'AUDITOR')")
    public HoldList active() {
        return new HoldList(holds.active(RequestTenantContext.require()));
    }

    @GetMapping("/holds/{holdId}")
    @PreAuthorize("hasAnyRole('SECRETARY', 'AUDITOR')")
    public Hold get(@PathVariable UUID holdId) {
        return holds.get(RequestTenantContext.require(), holdId);
    }

    @PostMapping("/holds/{holdId}/release")
    @PreAuthorize("hasRole('SECRETARY')")
    public Hold release(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID holdId) {
        return holds.release(RequestTenantContext.require(), actor(jwt), holdId);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    /** {@code reason} is an incident reference, never a visitor's name or number. */
    public record NewHold(@NotBlank @Size(max = 200) String reason) {}

    public record HoldList(List<Hold> items) {}
}
