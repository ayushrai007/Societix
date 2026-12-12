package com.societix.governance.api;

import com.societix.governance.internal.NoticePolicyService;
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

/** The society's minimum notice period for general meetings. Only the Secretary changes it. */
@RestController
@RequestMapping("/api/v1/governance/notice-policy")
public class NoticePolicyController {

    private final NoticePolicyService policies;

    public NoticePolicyController(NoticePolicyService policies) {
        this.policies = policies;
    }

    @GetMapping
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public NoticePolicyResponse get() {
        return NoticePolicyResponse.from(policies.policy(RequestTenantContext.require()));
    }

    @PutMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public NoticePolicyResponse set(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody NoticePolicyRequest request) {
        return NoticePolicyResponse.from(policies.setMinimumNoticeDays(
                RequestTenantContext.require(), GovernanceActor.userId(jwt), request.minimumNoticeDays(), request.confirmed()));
    }
}
