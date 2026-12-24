package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.LedgerAdjustmentService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Posts manual adjustments into the ledger of the request's verified society (SOC-13). */
@RestController
@RequestMapping("/api/v1/ledger/adjustments")
public class LedgerAdjustmentController {

    private final LedgerAdjustmentService adjustments;

    public LedgerAdjustmentController(LedgerAdjustmentService adjustments) {
        this.adjustments = adjustments;
    }

    @PostMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<LedgerAdjustmentResponse> post(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody PostLedgerAdjustmentRequest body) {
        LedgerAdjustmentResponse response = LedgerAdjustmentResponse.from(adjustments.post(
                RequestTenantContext.require(),
                TreasuryUser.id(jwt),
                body.date(),
                body.reason(),
                body.lines().stream().map(PostLedgerAdjustmentRequest.Line::toDomain).toList(),
                idempotencyKey));
        return ResponseEntity.created(URI.create("/api/v1/ledger/adjustments/" + response.id())).body(response);
    }

    /** The adjustment {@code POST}'s {@code Location} points at, in the caller's society only. */
    @GetMapping("/{adjustmentId}")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public LedgerAdjustmentResponse get(@PathVariable UUID adjustmentId) {
        return LedgerAdjustmentResponse.from(adjustments.get(RequestTenantContext.require(), adjustmentId));
    }
}
