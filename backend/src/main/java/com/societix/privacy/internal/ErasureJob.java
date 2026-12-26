package com.societix.privacy.internal;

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
 * Carries out approved erasures each day (SOC-143). Each erasure runs in its own transaction with
 * its request and deletion record, so a failure leaves that request approved for the next run and a
 * repeated run finds nothing left to do.
 */
@Component
class ErasureJob implements DueWorkJob {

    static final String JOB_KEY = "privacy.erasures";
    private static final Logger LOGGER = LoggerFactory.getLogger(ErasureJob.class);
    private static final int PAGE_SIZE = 200;

    private final JdbcTemplate jdbc;
    private final Erasure erasure;
    private final TransactionTemplate transactions;

    ErasureJob(JdbcTemplate jdbc, Erasure erasure, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.erasure = erasure;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public String jobKey() {
        return JOB_KEY;
    }

    @Override
    public void runDueWork() {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM data_rights_erasure_tenants(?::uuid, ?)", UUID.class, cursor, PAGE_SIZE));
            for (UUID tenant : page) {
                for (UUID request : erasure.approved(tenant)) {
                    carryOut(tenant, request);
                }
            }
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast();
        }
    }

    private void carryOut(UUID tenant, UUID request) {
        try {
            erasure.carryOut(tenant, request);
        } catch (RuntimeException exception) {
            LOGGER.atError().addKeyValue("jobKey", JOB_KEY).addKeyValue("societyId", tenant)
                    .addKeyValue("requestId", request).addKeyValue("failureType", exception.getClass().getSimpleName())
                    .log("An approved erasure could not be carried out");
        }
    }
}
