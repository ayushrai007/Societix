package com.societix.platform.reports.internal;

import java.util.List;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Runs one due report per tick on a thread reserved for reports. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "societix.reports", name = "poller-enabled", havingValue = "true", matchIfMissing = true)
class ReportRunWorker {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReportRunWorker.class);

    private final ReportRuns runs;
    private final JdbcTemplate jdbc;

    ReportRunWorker(ReportRuns runs, JdbcTemplate jdbc) {
        this.runs = runs;
        this.jdbc = jdbc;
    }

    @Bean(defaultCandidate = false)
    static ThreadPoolTaskScheduler reportRunScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("report-run-");
        return scheduler;
    }

    @Scheduled(scheduler = "reportRunScheduler", fixedDelayString = "${societix.reports.poll-delay-ms:3000}")
    @SchedulerLock(name = "societixReportRun", lockAtMostFor = "PT5M")
    public void poll() {
        List<Pending> due = jdbc.query("SELECT tenant_id, run_id FROM report_run_next_pending()",
                (row, index) -> new Pending(row.getObject("tenant_id", UUID.class), row.getObject("run_id", UUID.class)));
        for (Pending pending : due) {
            try {
                runs.execute(pending.tenant(), pending.run());
            } catch (RuntimeException failure) {
                LOGGER.atWarn().addKeyValue("runId", pending.run())
                        .addKeyValue("failureType", failure.getClass().getSimpleName())
                        .log("Report attempt could not complete");
            }
        }
    }

    private record Pending(UUID tenant, UUID run) {}
}
