package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.internal.PayoutService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Maker-checker payout endpoints. The society is always the request's verified society (SOC-13);
 * request bodies and paths cannot choose it. The acting user still comes from the token's
 * {@code userId} claim.
 */
@RestController
@RequestMapping("/api/v1/payouts")
public class PayoutController {

    private final PayoutService payouts;

    public PayoutController(PayoutService payouts) {
        this.payouts = payouts;
    }

    @PostMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<PayoutResponse> request(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreatePayoutRequest request) {
        PayoutResponse response = PayoutResponse.from(payouts.request(
                RequestTenantContext.require(),
                claim(jwt, "userId"),
                request.vendorReference(),
                request.payoutDate(),
                request.baseAmountMinor(),
                request.gstInputTaxMinor(),
                request.tdsWithheldMinor(),
                idempotencyKey));
        return ResponseEntity.created(URI.create("/api/v1/payouts/" + response.id())).body(response);
    }

    @PostMapping("/{payoutId}/approve")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name())")
    public PayoutResponse approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return PayoutResponse.from(payouts.approve(
                RequestTenantContext.require(), claim(jwt, "userId"), payoutId, idempotencyKey));
    }

    @PostMapping("/{payoutId}/execute")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<PayoutResponse> execute(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        // 202: the payout is handed to the payment aggregator; EXECUTED needs provider confirmation.
        return ResponseEntity.accepted().body(PayoutResponse.from(payouts.submitForExecution(
                RequestTenantContext.require(), claim(jwt, "userId"), payoutId, idempotencyKey)));
    }

    private UUID claim(Jwt jwt, String name) {
        if (jwt == null) {
            throw new PayoutAuthorizationException();
        }
        Object value = jwt.getClaims().get(name);
        try {
            return value instanceof UUID id ? id : UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw new PayoutAuthorizationException();
        }
    }
}
