package com.societix.platform.jobs;

import com.societix.platform.identity.domain.TenantSql;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Society-local calendar dates (PLT-07). Instants are stored in UTC; a due date, a business date or a
 * job occurrence is a {@link LocalDate} in the society's own time zone, never the server's.
 */
@Component
public class BusinessCalendar {

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;
    private final Clock clock;

    @Autowired
    public BusinessCalendar(JdbcTemplate jdbcTemplate, TenantSql tenantSql) {
        this(jdbcTemplate, tenantSql, Clock.systemUTC());
    }

    public BusinessCalendar(JdbcTemplate jdbcTemplate, TenantSql tenantSql, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
        this.clock = clock;
    }

    /** The society's IANA time zone. */
    @Transactional(readOnly = true)
    public ZoneId zone(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        String zone = jdbcTemplate.queryForObject(
                "SELECT timezone FROM society WHERE id = ?", String.class, tenantId);
        return ZoneId.of(zone);
    }

    /** Today's date where the society is. */
    @Transactional(readOnly = true)
    public LocalDate today(UUID tenantId) {
        return LocalDate.now(clock.withZone(zone(tenantId)));
    }

    /** The society-local date on which {@code instant} fell. */
    @Transactional(readOnly = true)
    public LocalDate dateOf(UUID tenantId, Instant instant) {
        return LocalDate.ofInstant(instant, zone(tenantId));
    }

    @Transactional(readOnly = true)
    public boolean isHoliday(UUID tenantId, LocalDate date) {
        tenantSql.setTenant(tenantId);
        Boolean holiday = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_holiday WHERE tenant_id = ? AND holiday_date = ?)",
                Boolean.class,
                tenantId,
                date);
        return Boolean.TRUE.equals(holiday);
    }

    /**
     * {@code date}, or the first later day that is not one of the society's holidays, however long the
     * run of holidays. One query reads the holidays from {@code date} on, in order, and the first gap is
     * the answer.
     */
    @Transactional(readOnly = true)
    public LocalDate onOrAfterHolidays(UUID tenantId, LocalDate date) {
        tenantSql.setTenant(tenantId);
        LocalDate candidate = date;
        for (LocalDate holiday : jdbcTemplate.queryForList(
                "SELECT holiday_date FROM society_holiday WHERE tenant_id = ? AND holiday_date >= ? ORDER BY holiday_date",
                LocalDate.class,
                tenantId,
                date)) {
            if (!holiday.equals(candidate)) {
                break;
            }
            candidate = candidate.plusDays(1);
        }
        return candidate;
    }

    /**
     * A due date {@code days} calendar days after the society's today, moved past holidays. SOC-101 bills
     * and SOC-104 reminders compute due dates through this method, never from the server's clock.
     */
    @Transactional(readOnly = true)
    public LocalDate dueDate(UUID tenantId, int days) {
        if (days < 0) {
            throw new IllegalArgumentException("days must not be negative");
        }
        return onOrAfterHolidays(tenantId, today(tenantId).plusDays(days));
    }
}
