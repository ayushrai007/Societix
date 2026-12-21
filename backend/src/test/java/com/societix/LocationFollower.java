package com.societix;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * SOC-54: follows the {@code Location} of every {@code 201 Created} response a MockMvc test receives,
 * as the same caller, and fails the test when it does not resolve to a {@code 200}.
 *
 * <p>{@link TestcontainersConfiguration} registers it on every MockMvc, so each integration test that
 * creates something checks its {@code Location} too. A new endpoint whose {@code Location} has no GET
 * fails the first test that calls it.
 */
final class LocationFollower {

    /** Locations whose GET is still to come; each entry names the ticket that adds it. */
    static final List<String> NOT_YET_READABLE = List.of(
            // GET /api/v1/payouts/{id} arrives with SOC-111.
            "/api/v1/payouts/");

    private static final ThreadLocal<Boolean> FOLLOWING = ThreadLocal.withInitial(() -> false);

    private LocationFollower() {}

    static void follow(MvcResult created, ObjectProvider<MockMvc> mockMvc) throws Exception {
        if (created.getResponse().getStatus() != 201 || FOLLOWING.get()) {
            return;
        }
        String location = created.getResponse().getHeader("Location");
        if (location == null) {
            throw new AssertionError("201 response from " + created.getRequest().getRequestURI()
                    + " has no Location header");
        }
        if (NOT_YET_READABLE.stream().anyMatch(location::startsWith)) {
            return;
        }
        FOLLOWING.set(true);
        try {
            var request = get(location);
            Authentication caller = caller(created);
            if (caller != null) {
                request.with(authentication(caller));
            }
            int status = mockMvc.getObject().perform(request).andReturn().getResponse().getStatus();
            if (status != 200) {
                throw new AssertionError("Location " + location + " from POST " + created.getRequest().getRequestURI()
                        + " returned " + status + " instead of 200 for the caller who created it");
            }
        } finally {
            FOLLOWING.remove();
        }
    }

    /** The caller Spring Security authenticated for the original request, if any. */
    private static Authentication caller(MvcResult created) {
        Object context = created.getRequest()
                .getAttribute(RequestAttributeSecurityContextRepository.DEFAULT_REQUEST_ATTR_NAME);
        if (context instanceof SecurityContext securityContext && securityContext.getAuthentication() != null) {
            return securityContext.getAuthentication();
        }
        return created.getRequest().getUserPrincipal() instanceof Authentication principal ? principal : null;
    }
}
