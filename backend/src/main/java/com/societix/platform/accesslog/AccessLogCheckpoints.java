package com.societix.platform.accesslog;

import com.societix.platform.jobs.DueWorkJob;
import java.nio.ByteBuffer;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seals each finished day of the access log (SOC-144). The day's rows are hashed in ID order
 * ({@code access_log_day_digest}); the digest is stored in {@code access_log_checkpoint}, and an
 * {@code ACCESS_LOG_CHECKPOINT} audit entry whose operation ID is the digest's first 16 bytes puts it
 * into the tamper-evident audit chain. A day is sealed only once it ended at least {@link #GRACE} ago.
 *
 * <p>Writers and the sealer share one advisory lock per society: {@link AccessLog#record} takes it in
 * shared mode before inserting, and the sealer takes it exclusively. So the sealer waits for every write
 * already under way, however long its transaction stays open, and a write that starts afterwards stamps
 * {@code recorded_at} after the sealed day. No committed row can be left out of its day's checkpoint.
 */
@Component
public class AccessLogCheckpoints implements DueWorkJob {

    static final Duration GRACE = Duration.ofMinutes(10);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ZoneId zone;
    private final Clock clock;

    @Autowired
    public AccessLogCheckpoints(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager, @Value("${societix.jobs.zone}") String zone) {
        this(jdbc, transactionManager, ZoneId.of(zone), Clock.systemUTC());
    }

    AccessLogCheckpoints(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ZoneId zone, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.zone = zone;
        this.clock = clock;
    }

    @Override
    public String jobKey() {
        return "platform.access-log-checkpoint";
    }

    @Override
    public void runDueWork() {
        sealFinishedDays(clock.instant());
    }

    /** Seals every unsealed day that ended at least {@link #GRACE} before {@code now}. Returns how many. */
    public int sealFinishedDays(Instant now) {
        Instant before = now.minus(GRACE).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
        List<UUID> tenants = transactions.execute(status -> jdbc.queryForList(
                "SELECT tenant_id FROM access_log_tenants_before(?)", UUID.class, Timestamp.from(before)));
        int sealed = 0;
        for (UUID tenant : tenants) {
            Integer count = transactions.execute(status -> sealTenant(tenant, before));
            sealed += count == null ? 0 : count;
        }
        return sealed;
    }

    private int sealTenant(UUID tenant, Instant before) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
        // One sealer per society at a time, and no access-log write of the society in flight (see the class note).
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('societix.access-log:' || ?, 0))::text",
                String.class, tenant.toString());
        List<LocalDate> days = jdbc.queryForList("""
                SELECT DISTINCT (a.recorded_at AT TIME ZONE ?)::date AS day
                FROM access_log a
                WHERE a.tenant_id = ? AND a.recorded_at < ?
                  AND NOT EXISTS (SELECT 1 FROM access_log_checkpoint c
                                  WHERE c.tenant_id = a.tenant_id AND c.log_date = (a.recorded_at AT TIME ZONE ?)::date)
                ORDER BY day
                """, LocalDate.class, zone.getId(), tenant, Timestamp.from(before), zone.getId());
        for (LocalDate day : days) {
            Instant from = day.atStartOfDay(zone).toInstant();
            Instant to = day.plusDays(1).atStartOfDay(zone).toInstant();
            jdbc.query("SELECT entry_count, last_entry_id, digest FROM access_log_day_digest(?, ?, ?)",
                    rows -> {
                        byte[] digest = rows.getBytes("digest");
                        UUID operation = firstHalf(digest);
                        jdbc.update("""
                                INSERT INTO access_log_checkpoint
                                    (tenant_id, log_date, entry_count, last_entry_id, digest, audit_operation_id)
                                VALUES (?, ?, ?, ?, ?, ?)
                                """, tenant, day, rows.getInt("entry_count"), rows.getLong("last_entry_id"), digest, operation);
                        jdbc.update("INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?, 'ACCESS_LOG_CHECKPOINT', ?)",
                                tenant, operation);
                    },
                    tenant, Timestamp.from(from), Timestamp.from(to));
        }
        return days.size();
    }

    static UUID firstHalf(byte[] digest) {
        ByteBuffer buffer = ByteBuffer.wrap(digest, 0, 16);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
