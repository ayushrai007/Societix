package com.societix.platform.security;

import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.internal.MembershipAuthorizationService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Checks every tenant API request against current membership state and token authorization version.
 *
 * <p>Once a society-scoped token passes those checks, this filter binds the token's {@code tenantId}
 * claim as the request's society ({@link RequestTenantContext}) for the rest of the filter chain and
 * removes it when the request finishes, even if the request fails. Every database transaction the
 * request starts then runs with that society as {@code app.tenant_id}, so row-level security applies
 * per request. This is the only place a request's society is bound.
 */
public class MembershipAuthorizationFilter extends OncePerRequestFilter {

    private static final String ONBOARDING_PREFIX = "/api/v1/onboarding/";
    // Choosing a society and listing one's societies happen before a token speaks for a society; their
    // services identify the person from the verified token and check each society themselves (SOC-15).
    private static final String SESSION_PREFIX = "/api/v1/session/";
    private static final String MY_MEMBERSHIPS_PATH = "/api/v1/me/memberships";
    private static final String HEALTH_PATH = "/health";
    private static final String ACTUATOR_HEALTH_PATH = "/actuator/health";
    private final MembershipAuthorizationService memberships;

    public MembershipAuthorizationFilter(MembershipAuthorizationService memberships) {
        this.memberships = memberships;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path.startsWith(ONBOARDING_PREFIX)
                || path.startsWith(SESSION_PREFIX)
                || MY_MEMBERSHIPS_PATH.equals(path)
                || HEALTH_PATH.equals(path)
                || ACTUATOR_HEALTH_PATH.equals(path)
                || path.startsWith(ACTUATOR_HEALTH_PATH + "/")) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!(authentication.getPrincipal() instanceof Jwt jwt)) {
            deny();
            return;
        }

        UUID requestTenant = null;
        UUID actorIdentity = null;
        try {
            boolean platformAdmin = authentication.getAuthorities().stream()
                    .anyMatch(authority -> authority.getAuthority()
                            .equals(Role.PLATFORM_ADMIN.authority()));
            boolean societyRole = authentication.getAuthorities().stream()
                    .anyMatch(authority -> authority.getAuthority().startsWith("ROLE_")
                            && !authority.getAuthority().equals(Role.PLATFORM_ADMIN.authority()));
            String userIdClaim = jwt.getClaimAsString("userId");
            Object versionClaim = jwt.getClaim("authorizationVersion");
            if (userIdClaim == null || !(versionClaim instanceof Number version)) {
                deny();
                return;
            }
            UUID userId = UUID.fromString(userIdClaim);
            actorIdentity = userId;
            boolean current = true;
            if (platformAdmin) {
                current = memberships.hasActivePlatformAdmin(jwt.getSubject(), userId, version.longValue());
            }

            String tenantIdClaim = jwt.getClaimAsString("tenantId");
            boolean societyContext = tenantIdClaim != null || societyRole;
            if (societyContext) {
                if (tenantIdClaim == null) {
                    deny();
                    return;
                }
                Object membershipVersionClaim = jwt.getClaim("membershipAuthorizationVersion");
                if (platformAdmin && !(membershipVersionClaim instanceof Number)) {
                    deny();
                    return;
                }
                long membershipVersion = membershipVersionClaim instanceof Number membershipVersionNumber
                        ? membershipVersionNumber.longValue()
                        : version.longValue();
                requestTenant = UUID.fromString(tenantIdClaim);
                current = current && memberships.hasCurrentApprovedMembership(
                        jwt.getSubject(), userId, requestTenant, membershipVersion);
            } else if (!platformAdmin) {
                deny();
                return;
            }
            if (!current) {
                deny();
                return;
            }
        } catch (IllegalArgumentException exception) {
            deny();
            return;
        }
        if (requestTenant == null) {
            filterChain.doFilter(request, response);
            return;
        }
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(requestTenant, actorIdentity)) {
            filterChain.doFilter(request, response);
        }
    }

    private void deny() {
        throw new AccessDeniedException("Current account status or authorization version is invalid");
    }
}
