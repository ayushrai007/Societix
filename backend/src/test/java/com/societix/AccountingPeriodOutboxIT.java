package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.domain.PeriodRequestKind;
import com.societix.treasury.internal.AccountingPeriodCloseService;
import com.societix.treasury.internal.AccountingPeriodJob;
import com.societix.treasury.internal.AccountingPeriodRequestService;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-100 part 2: the real outbox poller finishes every {@code treasury.period.*} and
 * {@code treasury.financial-year.*} event instead of retrying and parking it, for a society that V17
 * backfilled and for one onboarded afterwards.
 */
@SpringBootTest(properties = "societix.outbox.poll-delay-ms=200")
@Import({TestcontainersConfiguration.class, AccountingPeriodOutboxIT.ExistingSociety.class})
class AccountingPeriodOutboxIT {

    private static final UUID BACKFILLED = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /** Adds a society before V17 runs, so that application startup backfills it. */
    @TestConfiguration(proxyBeanMethods = false)
    static class ExistingSociety {

        @Bean
        FlywayMigrationStrategy societyFromBeforeAccountingPeriods() {
            return flyway -> {
                Flyway.configure()
                        .configuration(flyway.getConfiguration())
                        .target("16")
                        .load()
                        .migrate();
                try (Connection connection = flyway.getConfiguration().getDataSource().getConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('"
                            + BACKFILLED + "', '" + BACKFILLED + "', 'Existing', 'Test address', 'MH')");
                } catch (SQLException exception) {
                    throw new IllegalStateException(exception);
                }
                flyway.migrate();
            };
        }
    }

    @Autowired SocietyOnboardingService onboarding;
    @Autowired AccountingPeriodRequestService requests;
    @Autowired AccountingPeriodCloseService closes;
    @Autowired AccountingPeriodRepository periods;
    @Autowired TenantSql tenantSql;
    @Autowired OutboxWriter outbox;
    @Autowired JsonMapper jsonMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void backfilledAndOnboardedSocietiesEventsAreProcessedAndNotParked() {
        UUID onboarded = onboard("MONTHLY");

        for (UUID society : new UUID[] {BACKFILLED, onboarded}) {
            awaitProcessed(society, "treasury.period.created", 1);
            // The history that outlives the outbox holds one row for each of the twelve periods.
            assertThat(query(society, "select count(*) from accounting_period_event e "
                            + "join accounting_period p on p.id = e.period_id where e.action = 'PERIOD_CREATED'"))
                    .isEqualTo(12L);
        }
    }

    @Test
    void everyPeriodEventTypeIsProcessedAndNotParked() {
        UUID society = onboard("MANUAL");
        UUID treasurer = UUID.randomUUID();
        UUID secretary = UUID.randomUUID();
        LocalDate start = AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC()));

        PeriodChange modeChange =
                new PeriodChange(PeriodRequestKind.MODE_CHANGE, AccountingPeriodMode.ANNUAL, null, null, null, null);
        PeriodChange tenDays =
                new PeriodChange(PeriodRequestKind.MANUAL_CREATE, null, null, start, start.plusDays(9), null);
        UUID create = requests.raise(society, treasurer, tenDays, null, "create").id();
        long period = requests.approve(society, secretary, true, create, "approve-create").periodId();
        new AccountingPeriodJob(
                        tenantSql, periods, outbox, jsonMapper, transactionManager,
                        Clock.fixed(start.plusDays(5).atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC))
                .runDueWork();
        PeriodChange wholeYear = new PeriodChange(
                PeriodRequestKind.MANUAL_EDIT, null, period, null, start.plusYears(1).minusDays(1), null);
        UUID edit = requests.raise(society, treasurer, wholeYear, null, "edit").id();
        requests.approve(society, secretary, true, edit, "approve-edit");
        UUID rejected = requests.raise(society, treasurer, modeChange, null, "mode-1").id();
        requests.reject(society, secretary, true, rejected, "Not this year", "reject-mode");
        UUID approved = requests.raise(society, treasurer, modeChange, null, "mode-2").id();
        requests.approve(society, secretary, true, approved, "approve-mode");

        awaitProcessed(society, "treasury.period.created", 1);
        awaitProcessed(society, "treasury.period.request-raised", 4);
        awaitProcessed(society, "treasury.period.request-decided", 4);
        awaitProcessed(society, "treasury.period.mode-changed", 1);
        awaitProcessed(society, "treasury.period.coverage-low", 1);
        assertThat(query(society, "select count(*) from outbox where processed_at is null or attempts > 0"))
                .isEqualTo(0L);
        // A later consumer can still find each warning and decision in the history.
        assertThat(query(society, "select string_agg(distinct action, ',' order by action) from accounting_period_event"))
                .isEqualTo("COVERAGE_LOW,MODE_CHANGED,PERIOD_CREATED,PERIOD_EDITED,REQUEST_APPROVED,REQUEST_RAISED,REQUEST_REJECTED");
    }

    @Test
    void closeReopenAndYearCloseEventsAreProcessedAndNotParked() {
        UUID society = onboard("ANNUAL");
        UUID treasurer = UUID.randomUUID();
        UUID secretary = UUID.randomUUID();
        LocalDate lastYear =
                AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC())).minusYears(1);
        // Last year has ended, so its period can close.
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'ANNUAL')",
                society, lastYear));
        long period = (Long) query(society, "select id from accounting_period where starts_on = '" + lastYear + "'");

        closes.startClose(society, treasurer, period, "start-1");
        closes.rejectClose(society, secretary, true, period, "Recheck the bank book", "reject-1");
        closes.startClose(society, treasurer, period, "start-2");
        closes.confirmClose(society, secretary, period, "confirm-2");
        PeriodChange reopen = new PeriodChange(PeriodRequestKind.REOPEN, null, period, null, null, null);
        UUID reopenRequest = requests.raise(society, treasurer, reopen, "Audit finding", "reopen").id();
        requests.approve(society, secretary, true, reopenRequest, "approve-reopen");
        closes.confirmClose(society, secretary, period, "confirm-3");
        PeriodChange yearClose =
                new PeriodChange(PeriodRequestKind.FINANCIAL_YEAR_CLOSE, null, null, null, null, lastYear);
        UUID yearRequest = requests.raise(society, treasurer, yearClose, null, "year").id();
        requests.approve(society, secretary, true, yearRequest, "approve-year");

        awaitProcessed(society, "treasury.period.closing-started", 2);
        awaitProcessed(society, "treasury.period.close-rejected", 1);
        awaitProcessed(society, "treasury.period.closed", 2);
        awaitProcessed(society, "treasury.period.reopened", 1);
        awaitProcessed(society, "treasury.financial-year.closed", 1);
        awaitProcessed(society, "treasury.period.request-raised", 2);
        awaitProcessed(society, "treasury.period.request-decided", 2);
        assertThat(query(society, "select count(*) from outbox where processed_at is null or attempts > 0"))
                .isEqualTo(0L);
    }

    private UUID onboard(String mode) {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Period Outbox " + UUID.randomUUID(), "1 Test Road, Pune", "MH", mode))
                .getId();
    }

    private void awaitProcessed(UUID society, String eventType, int expected) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(query(
                        society,
                        "select count(*) filter (where processed_at is not null and failed_at is null and attempts = 0)"
                                + " || ' of ' || count(*) from outbox where event_type = '" + eventType + "'"))
                .as(eventType)
                .isEqualTo(expected + " of " + expected));
    }

    private void inSociety(UUID society, Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            work.run();
        });
    }

    private Object query(UUID society, String sql) {
        Supplier<Object> work = () -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return jdbc.queryForObject(sql, Object.class);
        };
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }
}
