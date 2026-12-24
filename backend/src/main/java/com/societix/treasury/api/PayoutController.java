package com.societix.treasury.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.internal.PayoutService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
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
 * {@code userId} claim. A replayed Idempotency-Key returns the original status and body, and approve
 * and execute take the payout version in {@code If-Match} (SOC-50).
 */
@RestController
@RequestMapping("/api/v1/payouts")
public class PayoutController {

    /** Who may request a payout. An accountant drafts; only a committee member approves (SOC-51). */
    private static final String MAKERS = "hasAnyRole(" + "T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";

    private final PayoutService payouts;
    private final IdempotentCommands idempotent;

    public PayoutController(PayoutService payouts, IdempotentCommands idempotent) {
        this.payouts = payouts;
        this.idempotent = idempotent;
    }

    @PostMapping
    @PreAuthorize(MAKERS)
    public ResponseEntity<PayoutResponse> request(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreatePayoutRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = claim(jwt, "userId");
        return idempotent.run(tenant, "POST /api/v1/payouts", idempotencyKey, List.of(maker, request),
                PayoutResponse.class, () -> {
                    PayoutResponse response = PayoutResponse.from(payouts.request(
                            tenant,
                            maker,
                            request.vendorId(),
                            request.payoutDate(),
                            request.baseAmountMinor(),
                            request.gstInputTaxMinor(),
                            request.tdsWithheldMinor(),
                            idempotencyKey));
                    return ResponseEntity.created(URI.create("/api/v1/payouts/" + response.id())).body(response);
                });
    }

    @PostMapping("/{payoutId}/approve")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name())")
    public ResponseEntity<PayoutResponse> approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        UUID tenant = RequestTenantContext.require();
        UUID checker = claim(jwt, "userId");
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/payouts/{id}/approve", idempotencyKey,
                List.of(checker, payoutId, expectedVersion), PayoutResponse.class,
                // A stored approval is replayed only while it stands: a key whose approval a bank
                // account change revoked gets 409, as a fresh call with it would.
                () -> payouts.refuseRevokedApprovalKey(tenant, payoutId, idempotencyKey),
                () -> ResponseEntity.ok(PayoutResponse.from(
                        payouts.approve(tenant, checker, payoutId, expectedVersion, idempotencyKey))));
    }

    @PostMapping("/{payoutId}/execute")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<PayoutResponse> execute(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = claim(jwt, "userId");
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        // 202: the payout is handed to the payment aggregator; EXECUTED needs provider confirmation.
        return idempotent.run(tenant, "POST /api/v1/payouts/{id}/execute", idempotencyKey,
                List.of(actor, payoutId, expectedVersion), PayoutResponse.class,
                () -> ResponseEntity.accepted().body(PayoutResponse.from(
                        payouts.submitForExecution(tenant, actor, payoutId, expectedVersion, idempotencyKey))));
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
