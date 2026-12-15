package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.internal.AccountingPeriodRequestService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.time.Month;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Maker-checker requests that change accounting periods. The society is the request's verified
 * society (SOC-13); the acting user is the token's {@code userId}.
 */
@RestController
@RequestMapping("/api/v1/accounting-period-requests")
public class AccountingPeriodRequestController {

    private final AccountingPeriodRequestService requests;

    public AccountingPeriodRequestController(AccountingPeriodRequestService requests) {
        this.requests = requests;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public AccountingPeriodRequestResponse raise(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RaiseAccountingPeriodRequest body) {
        LocalDate yearStart =
                body.financialYear() == null ? null : LocalDate.of(body.financialYear(), Month.APRIL, 1);
        PeriodChange change = new PeriodChange(
                body.kind(), body.mode(), body.periodId(), body.startsOn(), body.endsOn(), yearStart);
        return AccountingPeriodRequestResponse.from(requests.raise(
                RequestTenantContext.require(), TreasuryUser.id(jwt), change, body.reason(), idempotencyKey));
    }

    @PostMapping("/{requestId}/approve")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public AccountingPeriodRequestResponse approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        return AccountingPeriodRequestResponse.from(requests.approve(
                RequestTenantContext.require(), TreasuryUser.id(jwt), isSecretary(request), requestId,
                idempotencyKey));
    }

    @PostMapping("/{requestId}/reject")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public AccountingPeriodRequestResponse reject(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RejectAccountingPeriodRequest body,
            HttpServletRequest request) {
        return AccountingPeriodRequestResponse.from(requests.reject(
                RequestTenantContext.require(), TreasuryUser.id(jwt), isSecretary(request), requestId,
                body.reason(), idempotencyKey));
    }

    /** An auditor may decide only some kinds; the service checks that once it knows the request. */
    private static boolean isSecretary(HttpServletRequest request) {
        return request.isUserInRole("SECRETARY");
    }
}
