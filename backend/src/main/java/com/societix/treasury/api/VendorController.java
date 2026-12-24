package com.societix.treasury.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.treasury.api.VendorRequests.CreateVendor;
import com.societix.treasury.api.VendorRequests.DeactivateVendor;
import com.societix.treasury.api.VendorRequests.ProposeBankRevision;
import com.societix.treasury.api.VendorRequests.UpdateVendor;
import com.societix.treasury.api.VendorResponses.BankApprovalResponse;
import com.societix.treasury.api.VendorResponses.BankRevisionList;
import com.societix.treasury.api.VendorResponses.BankRevisionResponse;
import com.societix.treasury.api.VendorResponses.VendorPageResponse;
import com.societix.treasury.api.VendorResponses.VendorResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.VendorStatus;
import com.societix.treasury.internal.VendorService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The vendor master (SOC-112). The society is always the request's verified society (SOC-13). The
 * treasurer keeps the master and proposes bank accounts; a committee member who did not propose an
 * account approves it.
 */
@RestController
@RequestMapping("/api/v1/vendors")
public class VendorController {

    private static final String READERS = "hasAnyRole('TREASURER', 'COMMITTEE_MEMBER', 'SECRETARY')";

    private final VendorService vendors;
    private final IdempotentCommands idempotent;

    public VendorController(VendorService vendors, IdempotentCommands idempotent) {
        this.vendors = vendors;
        this.idempotent = idempotent;
    }

    @GetMapping
    @PreAuthorize(READERS)
    public VendorPageResponse list(
            @RequestParam(required = false) VendorStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return VendorPageResponse.from(vendors.list(RequestTenantContext.require(), status, page, size));
    }

    @GetMapping("/{vendorId}")
    @PreAuthorize(READERS)
    public VendorResponse get(@PathVariable UUID vendorId) {
        return VendorResponse.from(vendors.get(RequestTenantContext.require(), vendorId));
    }

    @PostMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<VendorResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateVendor request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/vendors", idempotencyKey, List.of(actor, request),
                VendorResponse.class, () -> {
                    VendorResponse response = VendorResponse.from(
                            vendors.create(tenant, actor, idempotencyKey, request.details()));
                    return ResponseEntity.created(URI.create("/api/v1/vendors/" + response.id())).body(response);
                });
    }

    @PatchMapping("/{vendorId}")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public VendorResponse update(@PathVariable UUID vendorId, @Valid @RequestBody UpdateVendor request) {
        return VendorResponse.from(vendors.update(
                RequestTenantContext.require(), vendorId, request.expectedVersion(), request.details()));
    }

    @PostMapping("/{vendorId}/deactivate")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public VendorResponse deactivate(@PathVariable UUID vendorId, @Valid @RequestBody DeactivateVendor request) {
        return VendorResponse.from(
                vendors.deactivate(RequestTenantContext.require(), vendorId, request.expectedVersion()));
    }

    @GetMapping("/{vendorId}/bank-revisions")
    @PreAuthorize(READERS)
    public BankRevisionList bankRevisions(@PathVariable UUID vendorId) {
        return BankRevisionList.from(vendors.bankRevisions(RequestTenantContext.require(), vendorId));
    }

    /** The revision a proposal's {@code Location} points at. */
    @GetMapping("/{vendorId}/bank-revisions/{revisionId}")
    @PreAuthorize(READERS)
    public BankRevisionResponse bankRevision(@PathVariable UUID vendorId, @PathVariable UUID revisionId) {
        return BankRevisionResponse.from(vendors.bankRevision(RequestTenantContext.require(), vendorId, revisionId));
    }

    @PostMapping("/{vendorId}/bank-revisions")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())")
    public ResponseEntity<BankRevisionResponse> proposeBankRevision(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID vendorId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ProposeBankRevision request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/vendors/{id}/bank-revisions", idempotencyKey,
                List.of(actor, vendorId, request), BankRevisionResponse.class, () -> {
                    BankRevisionResponse response = BankRevisionResponse.from(vendors.proposeBankRevision(
                            tenant,
                            actor,
                            vendorId,
                            idempotencyKey,
                            request.accountNumber(),
                            request.ifsc(),
                            request.beneficiaryName()));
                    return ResponseEntity.created(
                                    URI.create("/api/v1/vendors/" + vendorId + "/bank-revisions/" + response.id()))
                            .body(response);
                });
    }

    @PostMapping("/{vendorId}/bank-revisions/{revisionId}/approve")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name())")
    public BankApprovalResponse approveBankRevision(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID vendorId,
            @PathVariable UUID revisionId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return BankApprovalResponse.from(vendors.approveBankRevision(
                RequestTenantContext.require(), userId(jwt), vendorId, revisionId, ExpectedVersion.fromIfMatch(ifMatch)));
    }

    private UUID userId(Jwt jwt) {
        if (jwt == null) {
            throw new PayoutAuthorizationException();
        }
        Object value = jwt.getClaims().get("userId");
        try {
            return value instanceof UUID id ? id : UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw new PayoutAuthorizationException();
        }
    }
}
