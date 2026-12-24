package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.BankAccountService;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Society bank accounts and signatories (SOC-164), always in the request's verified society. */
@RestController
@RequestMapping("/api/v1/bank-accounts")
public class BankAccountController {

    private final BankAccountService accounts;

    public BankAccountController(BankAccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping
    @PreAuthorize(RequestActor.RECORD_KEEPERS)
    public ResponseEntity<BankAccountResponse> create(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateBankAccountRequest request) {
        BankAccountResponse response = BankAccountResponse.from(accounts.create(
                RequestTenantContext.require(),
                RequestActor.userId(jwt),
                new BankAccountService.NewBankAccount(
                        request.accountLabel(),
                        request.bankName(),
                        request.ifsc(),
                        request.accountNumberLast4(),
                        request.signatoryMembershipIds(),
                        request.signatoriesEffectiveFrom())));
        return ResponseEntity.created(URI.create("/api/v1/bank-accounts/" + response.id())).body(response);
    }

    @GetMapping
    @PreAuthorize(RequestActor.RECORD_READERS)
    public RecordPage<BankAccountResponse> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        RecordPage.requireValid(page, size);
        return RecordPage.of(accounts.page(RequestTenantContext.require(), page, size), page, size, BankAccountResponse::from);
    }

    @GetMapping("/{accountId}")
    @PreAuthorize(RequestActor.RECORD_READERS)
    public BankAccountResponse get(@PathVariable UUID accountId) {
        return BankAccountResponse.from(accounts.get(RequestTenantContext.require(), accountId));
    }

    @PutMapping("/{accountId}/signatories")
    @PreAuthorize(RequestActor.RECORD_KEEPERS)
    public BankAccountResponse changeSignatories(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID accountId,
            @Valid @RequestBody ChangeSignatoriesRequest request) {
        return BankAccountResponse.from(accounts.changeSignatories(
                RequestTenantContext.require(),
                RequestActor.userId(jwt),
                accountId,
                request.signatoryMembershipIds(),
                request.effectiveFrom(),
                request.expectedVersion()));
    }
}
