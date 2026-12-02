package com.societix.platform.identity.domain;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.societix.platform.tenancy.RequestTenantContext;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class TenantSqlTest {

    private static final UUID SOCIETY_A = UUID.fromString("825bf83f-2189-43f2-b089-6fb275112d45");
    private static final UUID SOCIETY_B = UUID.fromString("0b7c1e44-55a3-4b2f-9a43-1c7d7f0f2b6e");
    private static final String SET_TENANT = "select set_config('app.tenant_id', ?, true)";
    private static final String CURRENT_TENANT = "select coalesce(current_setting('app.tenant_id', true), '')";

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final TenantSql tenantSql = new TenantSql(jdbcTemplate);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void outsideASocietyRequestTheTenantIsBoundExplicitly() {
        tenantSql.setTenant(SOCIETY_B);

        verify(jdbcTemplate).queryForObject(SET_TENANT, String.class, SOCIETY_B.toString());
    }

    @Test
    void inASocietyRequestTheVerifiedTenantIsConfirmedNotReplaced() {
        when(jdbcTemplate.queryForObject(CURRENT_TENANT, String.class)).thenReturn(SOCIETY_A.toString());

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            tenantSql.setTenant(SOCIETY_A);
        }

        verify(jdbcTemplate, never()).queryForObject(eq(SET_TENANT), eq(String.class), anyString());
    }

    @Test
    void inASocietyRequestAnotherSocietyFromRequestInputIsDenied() {
        when(jdbcTemplate.queryForObject(CURRENT_TENANT, String.class)).thenReturn(SOCIETY_A.toString());

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> tenantSql.setTenant(SOCIETY_B)).isInstanceOf(AccessDeniedException.class);
        }

        verify(jdbcTemplate, never()).queryForObject(eq(SET_TENANT), eq(String.class), anyString());
    }

    @Test
    void inASocietyRequestAnUnboundTransactionIsDenied() {
        when(jdbcTemplate.queryForObject(CURRENT_TENANT, String.class)).thenReturn("");

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> tenantSql.setTenant(SOCIETY_A)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test
    void nonAdministratorCannotUseAnOperatorBindingToReachAnotherSociety() {
        SecurityContextHolder.getContext().setAuthentication(authenticated(Role.SECRETARY));

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> tenantSql.setOperatorTenant(SOCIETY_B))
                    .isInstanceOf(AccessDeniedException.class);
        }

        verify(jdbcTemplate, never()).queryForObject(eq(SET_TENANT), eq(String.class), anyString());
    }

    @Test
    void platformAdministratorWithASocietyClaimCanActOnAnotherSociety() {
        SecurityContextHolder.getContext().setAuthentication(authenticated(Role.PLATFORM_ADMIN, Role.SECRETARY));

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            tenantSql.setOperatorTenant(SOCIETY_B);
        }

        verify(jdbcTemplate).queryForObject(SET_TENANT, String.class, SOCIETY_B.toString());
    }

    @Test
    void operatorBindingOutsideASocietyRequestBindsExplicitly() {
        tenantSql.setOperatorTenant(SOCIETY_B);

        verify(jdbcTemplate).queryForObject(SET_TENANT, String.class, SOCIETY_B.toString());
    }

    private static TestingAuthenticationToken authenticated(Role... roles) {
        TestingAuthenticationToken token = new TestingAuthenticationToken(
                "user", "n/a", List.of(roles).stream().map(Role::authority).toArray(String[]::new));
        token.setAuthenticated(true);
        return token;
    }
}
