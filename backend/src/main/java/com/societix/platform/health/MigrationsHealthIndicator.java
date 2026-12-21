package com.societix.platform.health;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** Readiness: every migration in the build is applied and none failed (SOC-43). */
@Component("migrations")
class MigrationsHealthIndicator implements HealthIndicator {

    private final Flyway flyway;

    MigrationsHealthIndicator(Flyway flyway) {
        this.flyway = flyway;
    }

    @Override
    public Health health() {
        MigrationInfoService info = flyway.info();
        int pending = info.pending().length;
        long failed = java.util.Arrays.stream(info.all()).filter(m -> m.getState().isFailed()).count();
        MigrationInfo current = info.current();
        Health.Builder health = pending == 0 && failed == 0 ? Health.up() : Health.down();
        return health.withDetail("current", current == null ? "none" : current.getVersion().toString())
                .withDetail("pending", pending)
                .withDetail("failed", failed)
                .build();
    }
}
