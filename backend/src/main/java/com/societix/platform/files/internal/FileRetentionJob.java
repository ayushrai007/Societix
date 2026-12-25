package com.societix.platform.files.internal;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.DueWorkJob;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes files whose retention has ended: the bytes leave object storage, the row becomes DELETED
 * and each deletion is written to the society's audit log. Running it again deletes nothing twice.
 */
@Component
class FileRetentionJob implements DueWorkJob {

    private static final int TENANT_PAGE = 200;
    private static final int FILE_BATCH = 100;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final ObjectStorage storage;
    private final AuditLog audit;
    private final TransactionTemplate transactions;

    FileRetentionJob(JdbcTemplate jdbc, TenantSql tenantSql, ObjectStorage storage, AuditLog audit,
                     PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.storage = storage;
        this.audit = audit;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public String jobKey() {
        return "platform.file-retention";
    }

    @Override
    public void runDueWork() {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM stored_file_retention_tenants(?::uuid, ?)", UUID.class, cursor, TENANT_PAGE));
            for (UUID tenant : page) {
                try {
                    purgeDueFiles(tenant);
                } catch (RuntimeException exception) {
                    LoggerFactory.getLogger(FileRetentionJob.class).atError().addKeyValue("societyId", tenant)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Expired files could not be deleted");
                }
            }
            if (page.size() < TENANT_PAGE) {
                return;
            }
            after = page.getLast();
        }
    }

    // Advance past failed and locked rows for this run. They stay eligible on the next run.
    private void purgeDueFiles(UUID tenant) {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> due = transactions.execute(status -> {
                tenantSql.setTenant(tenant);
                return jdbc.queryForList("""
                        SELECT id FROM stored_file
                        WHERE tenant_id = ? AND status <> 'DELETED' AND delete_after <= now()
                            AND (CAST(? AS uuid) IS NULL OR id > ?)
                        ORDER BY id LIMIT ?
                        """, UUID.class, tenant, cursor, cursor, FILE_BATCH);
            });
            for (UUID id : due) {
                try {
                    transactions.executeWithoutResult(status -> purgeOne(tenant, id));
                } catch (RuntimeException exception) {
                    LoggerFactory.getLogger(FileRetentionJob.class).atError().addKeyValue("societyId", tenant)
                            .addKeyValue("fileId", id).addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Expired file could not be deleted");
                }
            }
            if (due.size() < FILE_BATCH) {
                return;
            }
            after = due.getLast();
        }
    }

    private void purgeOne(UUID tenant, UUID id) {
        tenantSql.setTenant(tenant);
        // An attachment or another worker may have changed the file since the page was read.
        List<UUID> keys = jdbc.queryForList("""
                SELECT object_key FROM stored_file WHERE tenant_id = ? AND id = ?
                    AND status <> 'DELETED' AND delete_after <= now() FOR UPDATE SKIP LOCKED
                """, UUID.class, tenant, id);
        if (keys.isEmpty()) {
            return;
        }
        try {
            // Deleting an already absent object is safe if a previous commit failed.
            storage.delete(keys.getFirst());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        jdbc.update("UPDATE stored_file SET status = 'DELETED', deleted_at = clock_timestamp()"
                + " WHERE tenant_id = ? AND id = ?", tenant, id);
        audit.append(tenant, AuditLog.Action.DATA_DELETED, id, "stored_file", id);
    }
}
