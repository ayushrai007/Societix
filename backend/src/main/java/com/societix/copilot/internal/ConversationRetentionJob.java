package com.societix.copilot.internal;

import com.societix.copilot.data.ConversationRepository;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.DueWorkJob;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes copilot conversations whose retention has ended (SOC-181 part 3): the conversation, every
 * message in it and its ticket drafts, each conversation in its own transaction with one
 * {@code DATA_DELETED} entry in the society's audit log (resource {@code copilot_conversation}). A ticket
 * raised from a draft stays in the helpdesk. Running it again deletes nothing twice; a conversation used
 * again since it was listed is kept.
 */
@Component
class ConversationRetentionJob implements DueWorkJob {

    private static final Logger logger = LoggerFactory.getLogger(ConversationRetentionJob.class);
    private static final int TENANT_PAGE = 200;
    private static final int BATCH = 100;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final ConversationRepository conversations;
    private final AuditLog audit;
    private final TransactionTemplate transactions;

    ConversationRetentionJob(JdbcTemplate jdbc, TenantSql tenantSql, ConversationRepository conversations,
                             AuditLog audit, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.conversations = conversations;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public String jobKey() {
        return "copilot.conversation-retention";
    }

    @Override
    public void runDueWork() {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM copilot_conversation_retention_tenants(?::uuid, ?)", UUID.class, cursor,
                    TENANT_PAGE));
            for (UUID tenant : page) {
                try {
                    purge(tenant);
                } catch (RuntimeException failed) {
                    logger.atError().addKeyValue("jobKey", jobKey()).addKeyValue("societyId", tenant)
                            .addKeyValue("failureType", failed.getClass().getSimpleName())
                            .log("Expired copilot conversations could not be deleted");
                }
            }
            if (page.size() < TENANT_PAGE) {
                return;
            }
            after = page.getLast();
        }
    }

    private void purge(UUID tenant) {
        for (;;) {
            List<UUID> due = transactions.execute(status -> {
                tenantSql.setTenant(tenant);
                return conversations.dueForDeletion(tenant, BATCH);
            });
            int deleted = 0;
            for (UUID id : due) {
                Boolean gone = transactions.execute(status -> {
                    tenantSql.setTenant(tenant);
                    if (!conversations.deleteIfDue(tenant, id)) {
                        return false;
                    }
                    audit.append(tenant, AuditLog.Action.DATA_DELETED, id, "copilot_conversation", id);
                    return true;
                });
                if (Boolean.TRUE.equals(gone)) {
                    deleted++;
                }
            }
            // A batch that deleted nothing (every row locked or used again) ends this society's run.
            if (due.size() < BATCH || deleted == 0) {
                return;
            }
        }
    }
}
