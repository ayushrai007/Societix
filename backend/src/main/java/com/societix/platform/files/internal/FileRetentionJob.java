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
                    while (purgeBatch(tenant) == FILE_BATCH) {
                        // Keep going until this society has no due file left.
                    }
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

    private int purgeBatch(UUID tenant) {
        return transactions.execute(status -> {
            tenantSql.setTenant(tenant);
            List<UUID[]> due = jdbc.query("""
                    SELECT id, object_key FROM stored_file
                    WHERE tenant_id = ? AND status <> 'DELETED' AND delete_after <= now()
                    ORDER BY delete_after LIMIT ? FOR UPDATE SKIP LOCKED
                    """, (row, index) -> new UUID[] {row.getObject("id", UUID.class), row.getObject("object_key", UUID.class)},
                    tenant, FILE_BATCH);
            for (UUID[] file : due) {
                try {
                    // Bytes first: if the transaction then fails, the next run finds the row again.
                    storage.delete(file[1]);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
                jdbc.update("UPDATE stored_file SET status = 'DELETED', deleted_at = clock_timestamp()"
                        + " WHERE tenant_id = ? AND id = ?", tenant, file[0]);
                audit.append(tenant, AuditLog.Action.DATA_DELETED, file[0]);
            }
            return due.size();
        });
    }
}
