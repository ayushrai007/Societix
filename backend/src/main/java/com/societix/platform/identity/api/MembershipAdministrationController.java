package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.MembershipService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class MembershipAdministrationController {

    private final MembershipService memberships;

    public MembershipAdministrationController(MembershipService memberships) {
        this.memberships = memberships;
    }

    @GetMapping("/membership-requests/pending")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public List<PendingMembershipResponse> pendingMemberships() {
        return memberships.pendingMemberships(requestTenant());
    }

    @GetMapping("/memberships")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public List<ManagedMembershipResponse> approvedMemberships() {
        return memberships.approvedMemberships(requestTenant());
    }

    @GetMapping("/societies/{societyId}/first-secretary-candidates")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).PLATFORM_ADMIN.name())")
    public List<PendingMembershipResponse> firstSecretaryCandidates(@PathVariable UUID societyId) {
        return memberships.firstSecretaryCandidates(societyId);
    }

    @PostMapping("/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).PLATFORM_ADMIN.name())")
    public MembershipResponse appointFirstSecretary(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID societyId,
            @PathVariable UUID membershipId) {
        return memberships.appointFirstSecretary(societyId, membershipId, jwt.getSubject());
    }

    @PostMapping("/membership-requests/{membershipId}/approve")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID membershipId,
            @Valid @RequestBody MembershipApprovalBody body) {
        return memberships.approve(requestTenant(), membershipId, body.roles(), jwt.getSubject(), body.unitId());
    }

    @PostMapping("/membership-requests/{membershipId}/reject")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse reject(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID membershipId) {
        return memberships.reject(requestTenant(), membershipId, jwt.getSubject());
    }

    @PutMapping("/memberships/{membershipId}/roles")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse assignRoles(
            @PathVariable UUID membershipId, @Valid @RequestBody RoleAssignmentBody body) {
        return memberships.assignRoles(requestTenant(), membershipId, body.roles());
    }

    @PutMapping("/memberships/{membershipId}/suspension")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse setSuspended(@PathVariable UUID membershipId, @RequestBody SuspensionBody body) {
        return memberships.setSuspended(requestTenant(), membershipId, body.suspended());
    }

    /** The society verified from the token by the request filter; never taken from request input. */
    private static UUID requestTenant() {
        return RequestTenantContext.require();
    }

    public record SuspensionBody(boolean suspended) {}
}
