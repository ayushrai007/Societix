package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.VendorContractService;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Vendor contracts (SOC-164). The society is always the request's verified society (SOC-13). */
@RestController
@RequestMapping("/api/v1/vendor-contracts")
public class VendorContractController {

    private final VendorContractService contracts;

    public VendorContractController(VendorContractService contracts) {
        this.contracts = contracts;
    }

    @PostMapping
    @PreAuthorize(RequestActor.RECORD_KEEPERS)
    public ResponseEntity<VendorContractResponse> create(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateVendorContractRequest request) {
        VendorContractResponse response = VendorContractResponse.from(contracts.create(
                RequestTenantContext.require(),
                RequestActor.userId(jwt),
                new VendorContractService.NewContract(
                        request.vendorReference(),
                        request.vendorName(),
                        request.scope(),
                        request.contractValueMinor(),
                        request.startsOn(),
                        request.endsOn(),
                        request.renewalType(),
                        request.renewalNoticeDays(),
                        request.documentReference())));
        return ResponseEntity.created(URI.create("/api/v1/vendor-contracts/" + response.id())).body(response);
    }

    @GetMapping
    @PreAuthorize(RequestActor.RECORD_READERS)
    public RecordPage<VendorContractResponse> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        RecordPage.requireValid(page, size);
        return RecordPage.of(
                contracts.page(RequestTenantContext.require(), page, size), page, size, VendorContractResponse::from);
    }

    @GetMapping("/{contractId}")
    @PreAuthorize(RequestActor.RECORD_READERS)
    public VendorContractResponse get(@PathVariable UUID contractId) {
        return VendorContractResponse.from(contracts.get(RequestTenantContext.require(), contractId));
    }

    @PostMapping("/{contractId}/termination")
    @PreAuthorize(RequestActor.RECORD_KEEPERS)
    public VendorContractResponse terminate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID contractId,
            @Valid @RequestBody TerminateVendorContractRequest request) {
        return VendorContractResponse.from(contracts.terminate(
                RequestTenantContext.require(), RequestActor.userId(jwt), contractId, request.terminatedOn()));
    }
}
