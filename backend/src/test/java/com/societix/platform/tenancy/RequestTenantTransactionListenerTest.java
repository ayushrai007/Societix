package com.societix.platform.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionStatus;

class RequestTenantTransactionListenerTest {

    private static final UUID SOCIETY_A = UUID.fromString("825bf83f-2189-43f2-b089-6fb275112d45");
    private static final String SET_TENANT =
            "select set_config('app.tenant_id', ?, true) || set_config('app.actor_identity_id', ?, true)";

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider = mock(ObjectProvider.class);
    private final RequestTenantTransactionListener listener =
            new RequestTenantTransactionListener(jdbcTemplate, transactionManagerProvider);

    @Test
    void newTransactionInASocietyRequestIsBoundTransactionLocally() {
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            listener.afterBegin(mock(TransactionStatus.class), null);
        }

        verify(jdbcTemplate).queryForObject(SET_TENANT, String.class, SOCIETY_A.toString(), "");
    }

    @Test
    void theVerifiedIdentityIsSetWithTheSocietyForTheAuditActor() {
        UUID identity = UUID.randomUUID();
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A, identity)) {
            listener.afterBegin(mock(TransactionStatus.class), null);
        }
        assertThat(RequestTenantContext.actorIdentity()).isEmpty();

        verify(jdbcTemplate).queryForObject(SET_TENANT, String.class, SOCIETY_A.toString(), identity.toString());
    }

    @Test
    void transactionWithoutARequestSocietyIsLeftUnboundSoRlsFailsClosed() {
        listener.afterBegin(mock(TransactionStatus.class), null);

        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void failedBeginIsNotTouched() {
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            listener.afterBegin(mock(TransactionStatus.class), new IllegalStateException("begin failed"));
        }

        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void failureToBindRollsTheTransactionBackAndFailsTheRequest() {
        TransactionStatus status = mock(TransactionStatus.class);
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("connection lost");
        when(jdbcTemplate.queryForObject(eq(SET_TENANT), eq(String.class), anyString(), anyString())).thenThrow(failure);
        when(transactionManagerProvider.getObject()).thenReturn(transactionManager);

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> listener.afterBegin(status, null)).isSameAs(failure);
        }

        verify(transactionManager).rollback(status);
    }

    @Test
    void failureOnANonStatusExecutionMarksItRollbackOnly() {
        TransactionExecution execution = mock(TransactionExecution.class);
        when(jdbcTemplate.queryForObject(eq(SET_TENANT), eq(String.class), anyString(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("connection lost"));

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> listener.afterBegin(execution, null))
                    .isInstanceOf(DataAccessResourceFailureException.class);
        }

        verify(execution).setRollbackOnly();
        verifyNoInteractions(transactionManagerProvider);
    }
}
