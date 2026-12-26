package com.societix.governance.api;

import com.societix.governance.api.MinutesRequests.NameConfirmers;
import com.societix.governance.api.MinutesResponses.ConfirmersResponse;
import com.societix.governance.internal.MinutesService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The society's default list of committee members who may confirm minutes (SOC-168, decided 2026-12-26),
 * for every minutes record without a list of its own. The Secretary names them; the committee and the
 * auditor read the list.
 */
@RestController
@RequestMapping("/api/v1/minutes-confirmers")
public class MinutesConfirmersController {

    private final MinutesService minutes;

    public MinutesConfirmersController(MinutesService minutes) {
        this.minutes = minutes;
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public ConfirmersResponse get() {
        return ConfirmersResponse.from(minutes.societyConfirmers(RequestTenantContext.require()));
    }

    @PutMapping
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ConfirmersResponse name(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody NameConfirmers request) {
        return ConfirmersResponse.from(minutes.nameSocietyConfirmers(RequestTenantContext.require(),
                GovernanceRequest.userId(jwt), request.expectedVersion(), request.membershipIds()));
    }
}
