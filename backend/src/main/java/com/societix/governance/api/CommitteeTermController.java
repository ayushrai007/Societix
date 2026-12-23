package com.societix.governance.api;

import com.societix.governance.internal.CommitteeTermService;
import com.societix.platform.tenancy.RequestTenantContext;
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

/** Committee terms (SOC-164), always in the request's verified society (SOC-13). */
@RestController
@RequestMapping("/api/v1/committee-terms")
public class CommitteeTermController {

    private final CommitteeTermService terms;

    public CommitteeTermController(CommitteeTermService terms) {
        this.terms = terms;
    }

    @PostMapping
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<CommitteeTermResponse> recordSitting(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RecordCommitteeTermRequest request) {
        CommitteeTermResponse response = CommitteeTermResponse.from(terms.recordSitting(
                RequestTenantContext.require(),
                GovernanceRequest.userId(jwt),
                request.electedOn(),
                request.startsOn(),
                request.seats().stream().map(SeatBody::toSeat).toList()));
        return ResponseEntity.created(URI.create("/api/v1/committee-terms/" + response.id())).body(response);
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<CommitteeTermResponse> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(
                terms.page(RequestTenantContext.require(), page, size), page, size, CommitteeTermResponse::from);
    }

    @GetMapping("/{termId}")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public CommitteeTermResponse get(@PathVariable UUID termId) {
        return CommitteeTermResponse.from(terms.get(RequestTenantContext.require(), termId));
    }
}
