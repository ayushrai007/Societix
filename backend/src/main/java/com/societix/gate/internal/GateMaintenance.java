package com.societix.gate.internal;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.DueWorkJob;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class GateMaintenance implements DueWorkJob {
    private static final int PAGE_SIZE = 200;
    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final GateVisits visits;
    private final AuditLog audit;
    private final TransactionTemplate transactions;

    GateMaintenance(JdbcTemplate jdbc, TenantSql tenantSql, GateVisits visits, AuditLog audit,
                    PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.visits = visits;
        this.audit = audit;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public String jobKey() {
        return "gate.visit-maintenance";
    }

    @Override
    public void runDueWork() {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM gate_maintenance_tenants(?::uuid, ?)", UUID.class, cursor, PAGE_SIZE));
            for (UUID tenant : page) {
                try {
                    transactions.executeWithoutResult(status -> {
                        tenantSql.setTenant(tenant);
                        GateOperations.serializeWrites(jdbc, tenant);
                        Instant now = Instant.now();
                        visits.advanceDue(tenant, now);
                        if (visits.purge(tenant, now, null) > 0) {
                            audit.append(tenant, AuditLog.Action.DATA_DELETED, UUID.randomUUID());
                        }
                    });
                } catch (RuntimeException exception) {
                    LoggerFactory.getLogger(GateMaintenance.class).atError().addKeyValue("societyId", tenant)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Gate visits could not be maintained");
                }
            }
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast();
        }
    }
}
