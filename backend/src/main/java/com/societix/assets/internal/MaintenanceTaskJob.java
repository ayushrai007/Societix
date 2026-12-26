package com.societix.assets.internal;

import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.jobs.JobRuns;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes maintenance tasks each day (SOC-261). For every society with a schedule in use it claims
 * the day in the job-run ledger, writes the tasks that have entered their reminder window, and
 * records success in the same transaction. A second run on the same day gets no claim, and a task
 * that already exists for a schedule and date is never written twice, so the work happens once.
 */
@Component
class MaintenanceTaskJob implements DueWorkJob {

    static final String JOB_KIND = "assets.maintenance-tasks";
    private static final Logger LOGGER = LoggerFactory.getLogger(MaintenanceTaskJob.class);
    private static final int PAGE_SIZE = 200;
    private static final Duration LEASE = Duration.ofMinutes(10);

    private final JdbcTemplate jdbc;
    private final Maintenance maintenance;
    private final JobRuns jobRuns;
    private final BusinessCalendar calendar;
    private final TransactionTemplate transactions;

    MaintenanceTaskJob(JdbcTemplate jdbc, Maintenance maintenance, JobRuns jobRuns, BusinessCalendar calendar,
                       PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.maintenance = maintenance;
        this.jobRuns = jobRuns;
        this.calendar = calendar;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public String jobKey() {
        return JOB_KIND;
    }

    @Override
    public void runDueWork() {
        UUID after = null;
        for (;;) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> jdbc.queryForList(
                    "SELECT tenant_id FROM maintenance_schedule_tenants(?::uuid, ?)", UUID.class, cursor, PAGE_SIZE));
            page.forEach(this::runFor);
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast();
        }
    }

    private void runFor(UUID tenant) {
        try {
            if (!maintenance.hasActiveSchedules(tenant)) {
                return;
            }
            // One occurrence a society a day, by the society's own date.
            jobRuns.claim(tenant, JOB_KIND, calendar.today(tenant).toString(), LEASE).ifPresent(claim -> {
                try {
                    transactions.executeWithoutResult(status -> {
                        maintenance.writeDueTasks(tenant);
                        jobRuns.succeedWith(claim);
                    });
                } catch (RuntimeException exception) {
                    jobRuns.fail(claim, exception);
                    throw exception;
                }
            });
        } catch (RuntimeException exception) {
            LOGGER.atError().addKeyValue("jobKey", JOB_KIND).addKeyValue("societyId", tenant)
                    .addKeyValue("failureType", exception.getClass().getSimpleName())
                    .log("Maintenance tasks could not be written for a society");
        }
    }
}
