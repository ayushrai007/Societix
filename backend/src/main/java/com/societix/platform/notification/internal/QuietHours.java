package com.societix.platform.notification.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.notification.MessageClass;
import com.societix.platform.notification.NotificationChannel;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A society's quiet hours (SOC-33, PLT-15), read in its own time zone. A held message class on WhatsApp
 * or SMS waits until they end; the in-app inbox is silent, so it never waits.
 */
@Component
public class QuietHours {

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;
    private final Clock clock;
    private final boolean enabled;

    @Autowired
    public QuietHours(
            JdbcTemplate jdbcTemplate,
            TenantSql tenantSql,
            @Value("${societix.notifications.quiet-hours-enabled:true}") boolean enabled) {
        this(jdbcTemplate, tenantSql, Clock.systemUTC(), enabled);
    }

    QuietHours(JdbcTemplate jdbcTemplate, TenantSql tenantSql, Clock clock, boolean enabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** When a send of this class on this channel may go, if not now. Runs inside the caller's transaction. */
    public Optional<Instant> holdUntil(UUID societyId, MessageClass messageClass, String channelKey) {
        if (!enabled || !messageClass.heldInQuietHours() || NotificationChannel.IN_APP.equals(channelKey)) {
            return Optional.empty();
        }
        tenantSql.setTenant(societyId);
        Window window = jdbcTemplate.queryForObject(
                "SELECT timezone, quiet_hours_start, quiet_hours_end FROM society WHERE id = ?",
                (rs, rowNum) -> new Window(
                        ZoneId.of(rs.getString("timezone")),
                        rs.getObject("quiet_hours_start", LocalTime.class),
                        rs.getObject("quiet_hours_end", LocalTime.class)),
                societyId);
        return window.endIfInside(clock.instant());
    }

    record Window(ZoneId zone, LocalTime start, LocalTime end) {

        /** The end of the quiet window containing {@code now}, or empty when {@code now} is outside it. */
        Optional<Instant> endIfInside(Instant now) {
            ZonedDateTime local = now.atZone(zone);
            LocalTime time = local.toLocalTime();
            LocalDate today = local.toLocalDate();
            boolean overnight = start.isAfter(end);
            boolean inside = overnight
                    ? !time.isBefore(start) || time.isBefore(end)
                    : !time.isBefore(start) && time.isBefore(end);
            if (!inside) {
                return Optional.empty();
            }
            LocalDate endDate = overnight && !time.isBefore(start) ? today.plusDays(1) : today;
            // atZone moves a time that a clock change skips to just after the gap.
            return Optional.of(endDate.atTime(end).atZone(zone).toInstant());
        }
    }
}
