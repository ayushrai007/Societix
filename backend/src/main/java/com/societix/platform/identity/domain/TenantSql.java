package com.societix.platform.identity.domain;

import com.societix.platform.tenancy.RequestTenantContext;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.NamedInterface;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Applies or checks the transaction-local tenant required by PostgreSQL RLS.
 *
 * <p>During a request with a verified society, the transaction already carries that society as
 * {@code app.tenant_id} (set by {@code RequestTenantTransactionListener}). Code on that path never
 * replaces it: {@link #setTenant(UUID)} only confirms the transaction is bound to the requested
 * society and refuses any other, so a society id taken from a request body or path cannot override
 * the verified token. Outside such a request (scheduled jobs, outbox handlers, pre-membership
 * onboarding), {@link #setTenant(UUID)} binds the society explicitly.
 */
@Component
@NamedInterface("tenant-sql")
public class TenantSql {

    private final JdbcTemplate jdbcTemplate;

    public TenantSql(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Binds {@code tenantId} to the current transaction, or, during a society-scoped request, checks
     * that the transaction is already bound to it.
     *
     * @throws AccessDeniedException if a society-scoped request asks for a different society
     */
    public void setTenant(UUID tenantId) {
        if (RequestTenantContext.current().isPresent()) {
            requireTransactionTenant(tenantId);
            return;
        }
        bind(tenantId);
    }

    /**
     * Binds a society chosen by a platform-administrator operation (for example creating a society or
     * appointing its first secretary), which may differ from the administrator's own society.
     *
     * @throws AccessDeniedException if the request carries a different verified society and the caller
     *     is not a platform administrator
     */
    public void setOperatorTenant(UUID tenantId) {
        Optional<UUID> requestTenant = RequestTenantContext.current();
        if (requestTenant.isPresent() && !requestTenant.get().equals(tenantId) && !isPlatformAdmin()) {
            throw new AccessDeniedException("Only a platform administrator can act on another society");
        }
        bind(tenantId);
    }

    private void requireTransactionTenant(UUID tenantId) {
        String transactionTenant = jdbcTemplate.queryForObject(
                "select coalesce(current_setting('app.tenant_id', true), '')", String.class);
        if (!tenantId.toString().equals(transactionTenant)) {
            throw new AccessDeniedException("The requested society does not match the verified request society");
        }
    }

    private void bind(UUID tenantId) {
        jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
    }

    private static boolean isPlatformAdmin() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null
                && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                        .anyMatch(authority -> Role.PLATFORM_ADMIN.authority().equals(authority.getAuthority()));
    }
}
