package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** SOC-23: society-local dates against the real database. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class BusinessCalendarIT {

    /** 20:00 UTC on 20 December 2026 is already 01:30 on 21 December in India. */
    private static final Instant EVENING_UTC = Instant.parse("2026-12-20T20:00:00Z");

    @Autowired
    private SocietyOnboardingService onboarding;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TenantSql tenantSql;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void todayIsTheSocietyLocalDateNotTheServers() {
        UUID kolkata = society(null);
        UUID london = society("Europe/London");
        BusinessCalendar calendar = calendarAt(EVENING_UTC);

        assertThat(calendar.zone(kolkata)).isEqualTo(ZoneId.of("Asia/Kolkata"));
        assertThat(calendar.today(kolkata)).isEqualTo(LocalDate.of(2026, 12, 21));
        assertThat(calendar.today(london)).isEqualTo(LocalDate.of(2026, 12, 20));
        assertThat(LocalDate.ofInstant(EVENING_UTC, ZoneOffset.UTC))
                .as("the server's UTC date, which due dates must not use")
                .isEqualTo(LocalDate.of(2026, 12, 20));
        assertThat(calendar.dateOf(kolkata, EVENING_UTC)).isEqualTo(LocalDate.of(2026, 12, 21));
    }

    @Test
    void aDueDateIsCountedFromTheLocalDateAndSkipsHolidays() {
        UUID society = society(null);
        inTenant(society, () -> jdbcTemplate.update(
                "INSERT INTO society_holiday (tenant_id, holiday_date, name) VALUES (?, ?, 'Christmas'), (?, ?, 'Boxing Day')",
                society, LocalDate.of(2026, 12, 25), society, LocalDate.of(2026, 12, 26)));
        BusinessCalendar calendar = calendarAt(EVENING_UTC);

        assertThat(calendar.dueDate(society, 0)).isEqualTo(LocalDate.of(2026, 12, 21));
        assertThat(calendar.dueDate(society, 3)).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(calendar.dueDate(society, 4))
                .as("the 25th and 26th are holidays")
                .isEqualTo(LocalDate.of(2026, 12, 27));
        assertThat(calendar.isHoliday(society, LocalDate.of(2026, 12, 25))).isTrue();
        assertThatThrownBy(() -> calendar.dueDate(society, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    /** SOC-23 review: a run of holidays longer than any search limit still ends on a working day. */
    @Test
    void aLongRunOfHolidaysEndsOnTheFirstWorkingDay() {
        UUID society = society(null);
        LocalDate first = LocalDate.of(2027, 1, 1);
        LocalDate last = LocalDate.of(2027, 3, 2);
        inTenant(society, () -> {
            for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
                jdbcTemplate.update("INSERT INTO society_holiday (tenant_id, holiday_date, name) VALUES (?, ?, 'Closed')",
                        society, day);
            }
            return null;
        });
        BusinessCalendar calendar = calendarAt(EVENING_UTC);

        assertThat(first.datesUntil(last.plusDays(1)).count()).as("61 holidays in a row").isEqualTo(61);
        LocalDate next = calendar.onOrAfterHolidays(society, first);
        assertThat(next).isEqualTo(LocalDate.of(2027, 3, 3));
        assertThat(calendar.isHoliday(society, next)).isFalse();
        assertThat(calendar.onOrAfterHolidays(society, LocalDate.of(2027, 3, 4)))
                .as("a working day is its own answer")
                .isEqualTo(LocalDate.of(2027, 3, 4));
    }

    @Test
    void holidaysAreTenantIsolated() {
        UUID societyA = society(null);
        UUID societyB = society(null);
        inTenant(societyA, () -> jdbcTemplate.update(
                "INSERT INTO society_holiday (tenant_id, holiday_date, name) VALUES (?, ?, 'Local festival')",
                societyA, LocalDate.of(2027, 1, 14)));

        BusinessCalendar calendar = calendarAt(EVENING_UTC);
        assertThat(calendar.isHoliday(societyA, LocalDate.of(2027, 1, 14))).isTrue();
        assertThat(calendar.isHoliday(societyB, LocalDate.of(2027, 1, 14))).isFalse();
        assertThat(inTenant(societyB, () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM society_holiday", Integer.class)))
                .isZero();
    }

    @Test
    void theDatabaseRefusesAnUnknownTimeZone() {
        UUID society = society(null);

        assertThatThrownBy(() -> inTenant(society, () -> jdbcTemplate.update(
                        "UPDATE society SET timezone = 'Mars/Olympus' WHERE id = ?", society)))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("unknown time zone");
        inTenant(society, () -> jdbcTemplate.update(
                "UPDATE society SET timezone = 'Asia/Dubai' WHERE id = ?", society));
        assertThat(calendarAt(EVENING_UTC).zone(society)).isEqualTo(ZoneId.of("Asia/Dubai"));
    }

    /**
     * A calendar on a fixed clock. Built by hand, it has no transaction proxy, so each call runs in a
     * transaction here, as the bean's own calls do.
     */
    private BusinessCalendar calendarAt(Instant instant) {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        return new BusinessCalendar(jdbcTemplate, tenantSql, Clock.fixed(instant, ZoneOffset.UTC)) {
            @Override
            public ZoneId zone(UUID tenantId) {
                return transactions.execute(status -> super.zone(tenantId));
            }

            @Override
            public boolean isHoliday(UUID tenantId, LocalDate date) {
                return Boolean.TRUE.equals(transactions.execute(status -> super.isHoliday(tenantId, date)));
            }

            @Override
            public LocalDate onOrAfterHolidays(UUID tenantId, LocalDate date) {
                return transactions.execute(status -> super.onOrAfterHolidays(tenantId, date));
            }
        };
    }

    private UUID society(String timezone) {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Calendar Test " + UUID.randomUUID(), "1 Calendar Road, Pune", "MH", null, timezone))
                .getId();
    }

    private <T> T inTenant(UUID society, java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
