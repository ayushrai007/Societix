package com.societix.platform.reports.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

class ReportRunWorkerTest {

    @Test
    void aBlockedReportDoesNotHoldTheDefaultScheduler() {
        CountDownLatch reportStarted = new CountDownLatch(1);
        CountDownLatch releaseReport = new CountDownLatch(1);
        CountDownLatch otherJobRan = new CountDownLatch(1);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any())).thenAnswer(invocation -> {
            reportStarted.countDown();
            releaseReport.await(10, TimeUnit.SECONDS);
            return List.of();
        });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(ReportRunWorker.class, DefaultScheduling.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(ReportRuns.class, () -> mock(ReportRuns.class))
                .withBean(Probe.class, () -> new Probe(reportStarted, otherJobRan))
                .run(context -> {
                    try {
                        assertThat(reportStarted.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(otherJobRan.await(5, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        releaseReport.countDown();
                    }
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class DefaultScheduling {}

    static class Probe {
        private final CountDownLatch reportStarted;
        private final CountDownLatch otherJobRan;

        Probe(CountDownLatch reportStarted, CountDownLatch otherJobRan) {
            this.reportStarted = reportStarted;
            this.otherJobRan = otherJobRan;
        }

        @Scheduled(fixedDelay = 25)
        void scheduledJob() {
            if (reportStarted.getCount() == 0) {
                otherJobRan.countDown();
            }
        }
    }
}
