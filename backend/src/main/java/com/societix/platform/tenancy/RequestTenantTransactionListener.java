package com.societix.platform.tenancy;

import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionStatus;

/**
 * Sets {@code app.tenant_id} as the first statement of every database transaction started during a
 * request that has a verified society (see {@link RequestTenantContext}).
 *
 * <p>Spring Boot registers every {@link TransactionExecutionListener} bean on the auto-configured
 * transaction manager, so this runs for {@code @Transactional} methods and {@code TransactionTemplate}
 * alike, including {@code REQUIRES_NEW} transactions. The setting is transaction-local
 * ({@code set_config(..., true)}), so PostgreSQL discards it at commit or rollback and a pooled
 * connection never carries one request's society into the next use.
 *
 * <p>If the tenant cannot be set, the transaction is rolled back and the failure is rethrown: the
 * request fails instead of running without the tenant it was authorized for.
 */
@Component
public class RequestTenantTransactionListener implements TransactionExecutionListener {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<PlatformTransactionManager> transactionManager;

    public RequestTenantTransactionListener(
            JdbcTemplate jdbcTemplate, ObjectProvider<PlatformTransactionManager> transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionManager = transactionManager;
    }

    @Override
    public void afterBegin(TransactionExecution transaction, Throwable beginFailure) {
        if (beginFailure != null) {
            return;
        }
        UUID tenantId = RequestTenantContext.current().orElse(null);
        if (tenantId == null) {
            return;
        }
        try {
            // The acting identity rides along so audit entries can name the acting membership (SOC-42).
            String actor = RequestTenantContext.actorIdentity().map(UUID::toString).orElse("");
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true) || set_config('app.actor_identity_id', ?, true)",
                    String.class, tenantId.toString(), actor);
        } catch (RuntimeException failure) {
            rollBack(transaction, failure);
            throw failure;
        }
    }

    private void rollBack(TransactionExecution transaction, RuntimeException failure) {
        if (!(transaction instanceof TransactionStatus status)) {
            transaction.setRollbackOnly();
            return;
        }
        try {
            transactionManager.getObject().rollback(status);
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }
}
