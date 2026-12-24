package com.societix.platform.jobs;

import com.societix.platform.identity.domain.TenantSql;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The per-tenant ledger of recurring job runs (PLT-07). A recurring job claims its occurrence, such as
 * ({@code dues.reminder}, {@code 2026-12-21}), before doing any work, and records the outcome after. A
 * retried or concurrent run gets no claim while another holds the lease or after the occurrence
 * succeeded, so each occurrence's work happens once.
 *
 * <p>{@link #claim}, {@link #succeed} and {@link #fail} each commit on their own ({@code REQUIRES_NEW})
 * so a claim is visible to other instances at once and a failure survives the job's own rollback.
 *
 * <p>A lease can run out while its run is still alive, and another run then takes the occurrence over.
 * The claim alone therefore cannot stop both runs from committing the same effect. A job whose effect
 * must happen once (a ledger posting, an outbox event, a message) records success with
 * {@link #succeedWith} inside the transaction that writes the effect: it locks the occurrence's row and
 * checks that this claim still holds it, so the effect and the outcome commit together or not at all.
 * A run whose claim was taken over rolls its effect back; a run waiting to take over sees the
 * occurrence succeeded once the first commits.
 */
@Component
public class JobRuns {

    /** A failed occurrence is retried this many times in all before it is abandoned. */
    public static final int MAX_ATTEMPTS = 5;

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;

    public JobRuns(JdbcTemplate jdbcTemplate, TenantSql tenantSql) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
    }

    /** A held claim on one occurrence. */
    public record Claim(UUID id, UUID tenantId, String jobKind, String occurrenceKey, int attempt) {}

    /**
     * Claims an occurrence for {@code lease}. Returns empty when the occurrence already succeeded, was
     * abandoned, or another run holds an unexpired lease. A failed occurrence, or one whose lease ran out
     * because its run died, is claimed again with the next attempt number.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Claim> claim(UUID tenantId, String jobKind, String occurrenceKey, Duration lease) {
        Objects.requireNonNull(lease, "lease must not be null");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        tenantSql.setTenant(tenantId);
        String interval = lease.toMillis() + " milliseconds";
        UUID id = UUID.randomUUID();
        List<Claim> inserted = jdbcTemplate.query(
                """
                INSERT INTO job_run (id, tenant_id, job_kind, occurrence_key, status, attempt, lease_until)
                VALUES (?, ?, ?, ?, 'RUNNING', 1, now() + ?::interval)
                ON CONFLICT (tenant_id, job_kind, occurrence_key) DO NOTHING
                RETURNING id, attempt
                """,
                (row, number) -> new Claim(
                        row.getObject("id", UUID.class), tenantId, jobKind, occurrenceKey, row.getInt("attempt")),
                id,
                tenantId,
                jobKind,
                occurrenceKey,
                interval);
        if (!inserted.isEmpty()) {
            return Optional.of(inserted.getFirst());
        }
        // The row exists. Take it over only if it failed, or its run died and the lease ran out. The
        // row lock serialises concurrent takers; the loser sees the winner's fresh lease and gets nothing.
        List<Claim> retaken = jdbcTemplate.query(
                """
                UPDATE job_run
                SET status = 'RUNNING', attempt = attempt + 1, lease_until = now() + ?::interval,
                    started_at = now(), finished_at = NULL
                WHERE tenant_id = ? AND job_kind = ? AND occurrence_key = ?
                  AND attempt < ?
                  AND (status = 'FAILED' OR (status = 'RUNNING' AND lease_until < now()))
                RETURNING id, attempt
                """,
                (row, number) -> new Claim(
                        row.getObject("id", UUID.class), tenantId, jobKind, occurrenceKey, row.getInt("attempt")),
                interval,
                tenantId,
                jobKind,
                occurrenceKey,
                MAX_ATTEMPTS);
        if (!retaken.isEmpty()) {
            return Optional.of(retaken.getFirst());
        }
        abandonIfExhausted(tenantId, jobKind, occurrenceKey);
        return Optional.empty();
    }

    /** Records that the claimed occurrence's work is done. It is never claimed again. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void succeed(Claim claim) {
        finish(claim, "SUCCEEDED", null);
    }

    /**
     * Records success in the caller's transaction, the one that writes the job's effect. Throws
     * {@link IllegalStateException} when another run took the occurrence over, which rolls the effect
     * back. The row lock makes a concurrent takeover wait for this transaction; once it commits, the
     * occurrence is {@code SUCCEEDED} and is never claimed again.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void succeedWith(Claim claim) {
        finish(claim, "SUCCEEDED", null);
    }

    /** Records a failure; the occurrence is retried by a later run until {@link #MAX_ATTEMPTS}. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(Claim claim, Throwable failure) {
        finish(claim, claim.attempt() >= MAX_ATTEMPTS ? "ABANDONED" : "FAILED", failure.getClass().getName());
    }

    private void finish(Claim claim, String status, String error) {
        tenantSql.setTenant(claim.tenantId());
        int updated = jdbcTemplate.update(
                """
                UPDATE job_run SET status = ?, finished_at = now(), last_error = ?
                WHERE id = ? AND tenant_id = ? AND status = 'RUNNING' AND attempt = ?
                """,
                status,
                error == null ? null : error.substring(0, Math.min(error.length(), 200)),
                claim.id(),
                claim.tenantId(),
                claim.attempt());
        if (updated != 1) {
            throw new IllegalStateException("The job run claim was lost; another run took over the occurrence");
        }
    }

    private void abandonIfExhausted(UUID tenantId, String jobKind, String occurrenceKey) {
        jdbcTemplate.update(
                """
                UPDATE job_run SET status = 'ABANDONED', finished_at = now()
                WHERE tenant_id = ? AND job_kind = ? AND occurrence_key = ? AND attempt >= ?
                  AND (status = 'FAILED' OR (status = 'RUNNING' AND lease_until < now()))
                """,
                tenantId,
                jobKind,
                occurrenceKey,
                MAX_ATTEMPTS);
    }
}
