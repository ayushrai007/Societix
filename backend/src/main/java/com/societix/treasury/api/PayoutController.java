package com.societix.treasury.api;

import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.VendorPayout;
import com.societix.treasury.internal.PayoutLifecycleService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.data.VendorBillRepository;
import com.societix.treasury.internal.PayoutService;
import com.societix.treasury.internal.VendorBillService;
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

    private final PayoutLifecycleService lifecycle;
    private final VendorBillService bills;

    @org.springframework.beans.factory.annotation.Autowired
    public PayoutController(
            PayoutService payouts, IdempotentCommands idempotent, PayoutLifecycleService lifecycle,
            VendorBillService bills) {
        this.bills = bills;
        this.lifecycle = lifecycle;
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
                            idempotencyKey,
                            request.bills() == null ? List.of() : request.bills().stream()
                                    .map(bill -> new VendorBillRepository.Allocation(bill.billId(), bill.amountMinor()))
                                    .toList()));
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
                () -> payouts.refuseRevokedApprovalKey(tenant, checker, payoutId, idempotencyKey),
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

    private static final String READERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";
    private static final int MAX_SIZE = 100;

    /** Payouts newest first, with an opaque {@code cursor} for the next page (SOC-111). */
    @GetMapping
    @PreAuthorize(READERS)
    public PayoutPageResponse list(
            @RequestParam(required = false) PayoutStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new PayoutRequestException("size must be between 1 and " + MAX_SIZE);
        }
        Instant beforeRequestedAt = null;
        UUID beforeId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
                beforeRequestedAt = Instant.parse(parts[0]);
                beforeId = UUID.fromString(parts[1]);
            } catch (RuntimeException exception) {
                throw new PayoutRequestException("cursor is not valid");
            }
        }
        List<VendorPayout> rows = lifecycle.page(RequestTenantContext.require(), status, beforeRequestedAt, beforeId, size + 1);
        String next = null;
        if (rows.size() > size) {
            rows = rows.subList(0, size);
            VendorPayout last = rows.getLast();
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (last.requestedAt() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
        }
        return new PayoutPageResponse(rows.stream().map(PayoutResponse::from).toList(), next);
    }

    /** One payout with its closing details, action history and any reconciliation case. */
    @GetMapping("/{payoutId}")
    @PreAuthorize(READERS)
    public PayoutDetailResponse get(@PathVariable UUID payoutId) {
        UUID tenant = RequestTenantContext.require();
        return PayoutDetailResponse.from(lifecycle.get(tenant, payoutId), bills.allocations(tenant, payoutId));
    }

    @PostMapping("/{payoutId}/reject")
    @PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public ResponseEntity<PayoutResponse> reject(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody CloseRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID checker = claim(jwt, "userId");
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/payouts/{id}/reject", idempotencyKey,
                List.of(checker, payoutId, expectedVersion, String.valueOf(body.reason())), PayoutResponse.class,
                () -> ResponseEntity.ok(PayoutResponse.from(lifecycle.reject(
                        tenant, checker, payoutId, expectedVersion, body.reason(), idempotencyKey))));
    }

    /**
     * The maker withdraws their own payout while it is {@code REQUESTED}: a treasurer, or an accountant
     * who drafted it. Anyone else, or a payout past {@code REQUESTED}, gets {@code 409}.
     */
    @PostMapping("/{payoutId}/cancel")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PayoutResponse> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID payoutId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) CloseRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = claim(jwt, "userId");
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        String reason = body == null ? null : body.reason();
        return idempotent.run(tenant, "POST /api/v1/payouts/{id}/cancel", idempotencyKey,
                List.of(maker, payoutId, expectedVersion, String.valueOf(reason)), PayoutResponse.class,
                () -> ResponseEntity.ok(PayoutResponse.from(lifecycle.cancel(
                        tenant, maker, payoutId, expectedVersion, reason, idempotencyKey))));
    }

    /** {@code reason} is required to reject and optional to cancel. */
    public record CloseRequest(@jakarta.validation.constraints.Size(max = 500) String reason) {}

    public record PayoutPageResponse(List<PayoutResponse> items, String nextCursor) {}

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
