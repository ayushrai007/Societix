package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.LedgerAdjustmentService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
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
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public LedgerAdjustmentResponse post(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody PostLedgerAdjustmentRequest body) {
        return LedgerAdjustmentResponse.from(adjustments.post(
                RequestTenantContext.require(),
                TreasuryUser.id(jwt),
                body.date(),
                body.reason(),
                body.lines().stream().map(PostLedgerAdjustmentRequest.Line::toDomain).toList(),
                idempotencyKey));
    }
}
