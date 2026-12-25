package com.societix.platform.tenancy;

import java.util.Optional;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;

/**
 * The society of the current HTTP request, taken only from a verified sign-in token.
 *
 * <p>{@code MembershipAuthorizationFilter} is the only caller of {@link #bind(UUID)}. It binds the
 * token's {@code tenantId} claim after it has checked that claim against current membership state,
 * and unbinds it when the request finishes. {@link RequestTenantTransactionListener} then sets
 * {@code app.tenant_id} on every database transaction the request starts. Request bodies, paths and
 * query parameters never reach this class.
 *
 * <p>Background work (scheduled jobs, outbox processing) runs on threads that never have a binding,
 * so it keeps binding its tenant explicitly per transaction.
 */
public final class RequestTenantContext {

    private static final ThreadLocal<UUID> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<UUID> ACTOR = new ThreadLocal<>();

    private RequestTenantContext() {}

    /**
     * Binds the verified society for the rest of the current request on this thread.
     *
     * @throws IllegalStateException if a society is already bound, so one request can never carry two
     */
    public static Binding bind(UUID tenantId) {
        return bind(tenantId, null);
    }

    /**
     * Binds the verified society and the verified identity acting in it (SOC-42). The identity is the
     * token's checked {@code userId}; the audit log turns it into the acting membership.
     */
    public static Binding bind(UUID tenantId, UUID actorIdentityId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("A request tenant must not be null");
        }
        if (CURRENT.get() != null) {
            throw new IllegalStateException("A request tenant is already bound on this thread");
        }
        CURRENT.set(tenantId);
        if (actorIdentityId != null) {
            ACTOR.set(actorIdentityId);
        }
        return new Binding();
    }

    /** The verified society of the current request, or empty outside a society-scoped request. */
    public static Optional<UUID> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** The verified identity acting in the current request, or empty. */
    public static Optional<UUID> actorIdentity() {
        return Optional.ofNullable(ACTOR.get());
    }

    /**
     * The verified society of the current request.
     *
     * @throws AccessDeniedException if the request carries no verified society
     */
    public static UUID require() {
        UUID tenantId = CURRENT.get();
        if (tenantId == null) {
            throw new AccessDeniedException("The request has no verified society context");
        }
        return tenantId;
    }

    /** Removes the request's society binding when closed. */
    public static final class Binding implements AutoCloseable {

        private Binding() {}

        @Override
        public void close() {
            CURRENT.remove();
            ACTOR.remove();
        }
    }
}
