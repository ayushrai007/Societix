package com.societix.treasury.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.LedgerVoucher;
import com.societix.treasury.internal.LedgerVoucherService;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Manual vouchers (SOC-109) in the request's verified society. A treasurer or an accountant drafts a
 * voucher, and a treasurer drafts a reversal; a different treasurer, Secretary or committee member
 * approves it. An accountant never approves or rejects one (SOC-51).
 */
@RestController
@RequestMapping("/api/v1/ledger/vouchers")
public class LedgerVoucherController {

    private static final String MAKER = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";
    /** Who may draft a reversal was not decided for accountants, so it stays with treasurers. */
    private static final String REVERSAL_MAKER =
            "hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())";
    private static final String CHECKER = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name())";
    private static final String READER = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name(), "
            + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";
    private static final int MAX_SIZE = 100;

    private final LedgerVoucherService vouchers;
    private final IdempotentCommands idempotent;

    public LedgerVoucherController(LedgerVoucherService vouchers, IdempotentCommands idempotent) {
        this.vouchers = vouchers;
        this.idempotent = idempotent;
    }

    @PostMapping
    @PreAuthorize(MAKER)
    public ResponseEntity<LedgerVoucherResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody LedgerVoucherRequests.Create body) {
        UUID society = RequestTenantContext.require();
        UUID user = TreasuryUser.id(jwt);
        return idempotent.run(society, "POST /api/v1/ledger/vouchers", idempotencyKey, List.of(user, body),
                LedgerVoucherResponse.class, () -> created(vouchers.draft(society, user, body.type(), body.date(),
                        body.narration(), body.lines().stream().map(PostLedgerAdjustmentRequest.Line::toDomain).toList())));
    }

    @PostMapping("/{voucherId}/reversal")
    @PreAuthorize(REVERSAL_MAKER)
    public ResponseEntity<LedgerVoucherResponse> reverse(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID voucherId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody LedgerVoucherRequests.Reversal body) {
        UUID society = RequestTenantContext.require();
        UUID user = TreasuryUser.id(jwt);
        return idempotent.run(society, "POST /api/v1/ledger/vouchers/{id}/reversal", idempotencyKey,
                List.of(user, voucherId, body), LedgerVoucherResponse.class,
                () -> created(vouchers.draftReversal(society, user, voucherId, body.date(), body.narration())));
    }

    @PostMapping("/{voucherId}/approve")
    @PreAuthorize(CHECKER)
    public ResponseEntity<LedgerVoucherResponse> approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID voucherId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        UUID society = RequestTenantContext.require();
        UUID user = TreasuryUser.id(jwt);
        return idempotent.run(society, "POST /api/v1/ledger/vouchers/{id}/approve", idempotencyKey,
                List.of(user, voucherId), LedgerVoucherResponse.class,
                () -> ResponseEntity.ok(LedgerVoucherResponse.from(vouchers.approve(society, user, voucherId))));
    }

    @PostMapping("/{voucherId}/reject")
    @PreAuthorize(CHECKER)
    public LedgerVoucherResponse reject(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID voucherId,
            @Valid @RequestBody LedgerVoucherRequests.Reject body) {
        return LedgerVoucherResponse.from(
                vouchers.reject(RequestTenantContext.require(), TreasuryUser.id(jwt), voucherId, body.reason()));
    }

    @GetMapping("/{voucherId}")
    @PreAuthorize(READER)
    public LedgerVoucherResponse get(@PathVariable UUID voucherId) {
        return LedgerVoucherResponse.from(vouchers.get(RequestTenantContext.require(), voucherId));
    }

    @GetMapping
    @PreAuthorize(READER)
    public RecordPage<LedgerVoucherResponse> list(
            @RequestParam(required = false) LedgerVoucher.Status status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw new AccountingPeriodRequestException("Page must be 0 or more and size between 1 and " + MAX_SIZE);
        }
        return RecordPage.of(vouchers.page(RequestTenantContext.require(), status, size + 1, page * size),
                page, size, LedgerVoucherResponse::from);
    }

    private static ResponseEntity<LedgerVoucherResponse> created(LedgerVoucher voucher) {
        LedgerVoucherResponse response = LedgerVoucherResponse.from(voucher);
        return ResponseEntity.created(URI.create("/api/v1/ledger/vouchers/" + response.id())).body(response);
    }
}
