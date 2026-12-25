package com.societix.governance.internal;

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
 * Starts and ends committee leave cover each day (SOC-169). Each society is reconciled in its own
 * transaction, so one failure does not stop the others, and a missed or repeated run changes only
 * what is due.
 */
@Component
class CommitteeDelegationJob implements DueWorkJob {

    private static final Logger logger = LoggerFactory.getLogger(CommitteeDelegationJob.class);
    private static final int PAGE_SIZE = 200;

    private final JdbcTemplate jdbc;
    private final CommitteeDelegationService delegations;
    private final TransactionTemplate transactions;

    CommitteeDelegationJob(
            JdbcTemplate jdbc, CommitteeDelegationService delegations, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.delegations = delegations;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public String jobKey() {
        return "governance.committee-delegations";
    }

    @Override
    public void runDueWork() {
        var today = delegations.today();
        UUID after = null;
        while (true) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM committee_delegation_tenants(?::uuid, ?)", UUID.class, cursor, PAGE_SIZE));
            for (UUID societyId : page) {
                try {
                    transactions.executeWithoutResult(status -> delegations.reconcile(societyId, today));
                } catch (RuntimeException exception) {
                    logger.atError()
                            .addKeyValue("jobKey", jobKey())
                            .addKeyValue("societyId", societyId)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Committee leave cover could not be reconciled for a society");
                }
            }
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast();
        }
    }
}
