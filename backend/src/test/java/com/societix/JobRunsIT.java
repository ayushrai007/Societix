package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.jobs.JobRuns;
import com.societix.platform.jobs.JobRuns.Claim;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** SOC-23: each (society, job kind, occurrence) is claimed once, even under retries and races. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class JobRunsIT {

    private static final String KIND = "dues.reminder";
    private static final Duration LEASE = Duration.ofMinutes(10);

    @Autowired
    private JobRuns jobRuns;

    @Autowired
    private SocietyOnboardingService onboarding;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void concurrentRunsClaimAnOccurrenceOnce() throws Exception {
        UUID society = society();
        int runs = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(runs);
        try {
            List<Future<Optional<Claim>>> results = new ArrayList<>();
            for (int i = 0; i < runs; i++) {
                results.add(pool.submit((Callable<Optional<Claim>>) () -> {
                    start.await();
                    return jobRuns.claim(society, KIND, "2026-12-21", LEASE);
                }));
            }
            start.countDown();
            int claimed = 0;
            for (Future<Optional<Claim>> result : results) {
                claimed += result.get().isPresent() ? 1 : 0;
            }
            assertThat(claimed).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(row(society, "2026-12-21")).containsEntry("status", "RUNNING").containsEntry("attempt", 1);
    }

    @Test
    void aSucceededOccurrenceIsNeverClaimedAgain() {
        UUID society = society();
        Claim claim = jobRuns.claim(society, KIND, "2026-12-22", LEASE).orElseThrow();
        jobRuns.succeed(claim);

        assertThat(jobRuns.claim(society, KIND, "2026-12-22", LEASE)).isEmpty();
        assertThat(jobRuns.claim(society, KIND, "2026-12-23", LEASE))
                .as("the next day's occurrence is its own")
                .isPresent();
        assertThat(row(society, "2026-12-22")).containsEntry("status", "SUCCEEDED");
    }

    @Test
    void aFailedOccurrenceIsRetriedWithTheNextAttemptThenAbandoned() {
        UUID society = society();
        for (int attempt = 1; attempt <= JobRuns.MAX_ATTEMPTS; attempt++) {
            Claim claim = jobRuns.claim(society, KIND, "2026-12-24", LEASE).orElseThrow();
            assertThat(claim.attempt()).isEqualTo(attempt);
            jobRuns.fail(claim, new IllegalStateException("provider down"));
        }

        assertThat(jobRuns.claim(society, KIND, "2026-12-24", LEASE)).isEmpty();
        assertThat(row(society, "2026-12-24"))
                .containsEntry("status", "ABANDONED")
                .containsEntry("attempt", JobRuns.MAX_ATTEMPTS)
                .containsEntry("last_error", IllegalStateException.class.getName());
    }

    @Test
    void aRunThatDiedIsTakenOverOnlyAfterItsLease() {
        UUID society = society();
        Claim first = jobRuns.claim(society, KIND, "2026-12-25", LEASE).orElseThrow();
        assertThat(jobRuns.claim(society, KIND, "2026-12-25", LEASE)).as("lease still held").isEmpty();

        inTenant(society, () -> jdbcTemplate.update(
                "UPDATE job_run SET lease_until = now() - interval '1 second' WHERE id = ?", first.id()));
        Claim second = jobRuns.claim(society, KIND, "2026-12-25", LEASE).orElseThrow();

        assertThat(second.attempt()).isEqualTo(2);
        assertThatThrownBy(() -> jobRuns.succeed(first))
                .as("the run that died cannot record an outcome over the new claim")
                .isInstanceOf(IllegalStateException.class);
        jobRuns.succeed(second);
        assertThat(row(society, "2026-12-25")).containsEntry("status", "SUCCEEDED");
    }

    @Test
    void occurrencesAreTenantIsolated() {
        UUID societyA = society();
        UUID societyB = society();
        jobRuns.claim(societyA, KIND, "2026-12-26", LEASE).orElseThrow();

        assertThat(jobRuns.claim(societyB, KIND, "2026-12-26", LEASE))
                .as("another society's occurrence with the same key is separate")
                .isPresent();
        assertThat(inTenant(societyB, () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM job_run WHERE tenant_id = ?", Integer.class, societyA)))
                .isZero();
        assertThatThrownBy(() -> inTenant(societyB, () -> jdbcTemplate.update(
                        "INSERT INTO job_run (id, tenant_id, job_kind, occurrence_key, status, attempt, lease_until) "
                                + "VALUES (?, ?, 'dues.reminder', 'x', 'RUNNING', 1, now())",
                        UUID.randomUUID(), societyA)))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> inTenant(societyA, () -> jdbcTemplate.update("DELETE FROM job_run")))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("permission denied");
    }

    private Map<String, Object> row(UUID society, String occurrence) {
        return inTenant(society, () -> jdbcTemplate.queryForMap(
                "SELECT status, attempt, last_error FROM job_run WHERE job_kind = ? AND occurrence_key = ?",
                KIND, occurrence));
    }

    private UUID society() {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Job Run Test " + UUID.randomUUID(), "1 Job Road, Pune", "MH"))
                .getId();
    }

    private <T> T inTenant(UUID society, java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
