package com.societix.platform.health;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Readiness: how far the outbox is behind (SOC-43). The lag is the age of the oldest due event that is
 * not parked. Past the threshold the status is {@link ReadinessStatuses#DEGRADED}, which keeps the
 * instance in traffic: taking instances out would not drain the outbox faster.
 *
 * <p>The runtime role reads the outbox only under a tenant setting, so this asks
 * {@code outbox_pending_tenants} for the tenants with the oldest due work and reads each one's oldest
 * event in its own read-only transaction.
 */
@Component("outboxLag")
class OutboxLagHealthIndicator implements HealthIndicator {

    private static final int TENANTS_CHECKED = 20;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate readOnly;
    private final Duration threshold;

    OutboxLagHealthIndicator(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            @Value("${societix.health.outbox-lag-threshold:PT5M}") Duration threshold) {
        this.jdbcTemplate = jdbcTemplate;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.threshold = threshold;
    }

    @Override
    public Health health() {
        Instant oldest = null;
        List<UUID> tenants = jdbcTemplate.queryForList(
                "SELECT tenant_id FROM outbox_pending_tenants(?)", UUID.class, TENANTS_CHECKED);
        for (UUID tenant : tenants) {
            Timestamp created = readOnly.execute(status -> {
                jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
                return jdbcTemplate.queryForObject(
                        """
                        SELECT min(created_at) FROM outbox
                        WHERE tenant_id = ? AND processed_at IS NULL AND failed_at IS NULL
                          AND next_attempt_at <= now()
                        """,
                        Timestamp.class,
                        tenant);
            });
            if (created != null && (oldest == null || created.toInstant().isBefore(oldest))) {
                oldest = created.toInstant();
            }
        }
        Duration lag = oldest == null ? Duration.ZERO : Duration.between(oldest, Instant.now());
        Health.Builder health = lag.compareTo(threshold) > 0 ? Health.status(ReadinessStatuses.DEGRADED) : Health.up();
        return health.withDetail("lagSeconds", Math.max(0, lag.toSeconds()))
                .withDetail("thresholdSeconds", threshold.toSeconds())
                .build();
    }
}
