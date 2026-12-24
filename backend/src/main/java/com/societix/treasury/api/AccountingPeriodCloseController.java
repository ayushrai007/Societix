package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.AccountingPeriodCloseService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Closes an accounting period of the request's verified society (SOC-13) with two people. */
@RestController
@RequestMapping("/api/v1/accounting-periods/{periodId}")
public class AccountingPeriodCloseController {

    private final AccountingPeriodCloseService closes;

    public AccountingPeriodCloseController(AccountingPeriodCloseService closes) {
        this.closes = closes;
    }

    @PostMapping("/start-close")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public AccountingPeriodResponse startClose(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable long periodId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return AccountingPeriodResponse.from(closes.startClose(
                RequestTenantContext.require(), TreasuryUser.id(jwt), periodId, idempotencyKey));
    }

    @PostMapping("/confirm-close")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public AccountingPeriodResponse confirmClose(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable long periodId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return AccountingPeriodResponse.from(closes.confirmClose(
                RequestTenantContext.require(), TreasuryUser.id(jwt), periodId, idempotencyKey));
    }

    /** A treasurer may reject only a close they started themselves; the service checks that. */
    @PostMapping("/reject-close")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public AccountingPeriodResponse rejectClose(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable long periodId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RejectAccountingPeriodRequest body,
            HttpServletRequest request) {
        boolean mayConfirm = request.isUserInRole("SECRETARY") || request.isUserInRole("AUDITOR");
        return AccountingPeriodResponse.from(closes.rejectClose(
                RequestTenantContext.require(), TreasuryUser.id(jwt), mayConfirm, periodId, body.reason(),
                idempotencyKey));
    }
}
