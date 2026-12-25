package com.societix.platform.identity.api;

import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
    public CursorPage<PendingMembershipResponse> pendingMemberships(
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return memberships.pendingMemberships(requestTenant(), Cursors.decode(cursor), Cursors.limit(limit));
    }

    @GetMapping("/memberships")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public CursorPage<ManagedMembershipResponse> approvedMemberships(
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return memberships.approvedMemberships(requestTenant(), Cursors.decode(cursor), Cursors.limit(limit));
    }

    @GetMapping("/societies/{societyId}/first-secretary-candidates")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).PLATFORM_ADMIN.name())")
    public CursorPage<PendingMembershipResponse> firstSecretaryCandidates(
            @PathVariable UUID societyId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return memberships.firstSecretaryCandidates(societyId, Cursors.decode(cursor), Cursors.limit(limit));
    }

    @PostMapping("/societies/{societyId}/membership-requests/{membershipId}/appoint-first-secretary")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).PLATFORM_ADMIN.name())")
    public MembershipResponse appointFirstSecretary(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID societyId,
            @PathVariable UUID membershipId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return memberships.appointFirstSecretary(
                societyId, membershipId, jwt.getSubject(), ExpectedVersion.fromIfMatch(ifMatch));
    }

    @PostMapping("/membership-requests/{membershipId}/approve")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID membershipId,
            @Valid @RequestBody MembershipApprovalBody body) {
        return memberships.approve(
                requestTenant(), membershipId, body.roles(), jwt.getSubject(), body.unitId(), body.expectedVersion());
    }

    @PostMapping("/membership-requests/{membershipId}/reject")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse reject(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID membershipId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return memberships.reject(requestTenant(), membershipId, jwt.getSubject(), ExpectedVersion.fromIfMatch(ifMatch));
    }

    @PutMapping("/memberships/{membershipId}/roles")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse assignRoles(
            @PathVariable UUID membershipId, @Valid @RequestBody RoleAssignmentBody body) {
        return memberships.assignRoles(requestTenant(), membershipId, body.roles(), body.expectedVersion());
    }

    @PutMapping("/memberships/{membershipId}/suspension")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public MembershipResponse setSuspended(
            @PathVariable UUID membershipId, @Valid @RequestBody SuspensionBody body) {
        return memberships.setSuspended(requestTenant(), membershipId, body.suspended(), body.expectedVersion());
    }

    /** The society verified from the token by the request filter; never taken from request input. */
    private static UUID requestTenant() {
        return RequestTenantContext.require();
    }

    public record SuspensionBody(boolean suspended, @NotNull @PositiveOrZero Long expectedVersion) {}
}
