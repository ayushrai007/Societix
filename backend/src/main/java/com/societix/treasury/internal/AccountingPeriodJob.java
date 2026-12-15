package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps accounting periods ahead of the calendar, every day for every society.
 *
 * <p>From 1 March it creates the next financial year in the mode in force for that year. A society
 * that manages its own periods gets one warning event when its last period is about to end. Each
 * society is handled in its own transaction, so one failure does not stop the others, and a missed
 * or repeated run changes nothing beyond what is due.
 */
@Component
public class AccountingPeriodJob implements DueWorkJob {

    private static final Logger logger = LoggerFactory.getLogger(AccountingPeriodJob.class);
    private static final int PAGE_SIZE = 200;
    private static final int COVERAGE_WARNING_DAYS = 15;

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository periods;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;
    private final Clock clock;

    @Autowired
    public AccountingPeriodJob(
            TenantSql tenantSql,
            AccountingPeriodRepository periods,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this(tenantSql, periods, outbox, jsonMapper, transactionManager, Clock.systemUTC());
    }

    public AccountingPeriodJob(
            TenantSql tenantSql,
            AccountingPeriodRepository periods,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Override
    public String jobKey() {
        return "treasury.accounting-periods";
    }

    @Override
    public void runDueWork() {
        LocalDate today = AccountingCalendar.today(clock);
        UUID after = null;
        while (true) {
            UUID cursor = after;
            List<UUID> societies = transactions.execute(status -> periods.findSocieties(cursor, PAGE_SIZE));
            for (UUID societyId : societies) {
                try {
                    transactions.executeWithoutResult(status -> maintain(societyId, today));
                } catch (RuntimeException exception) {
                    logger.atError()
                            .addKeyValue("jobKey", jobKey())
                            .addKeyValue("societyId", societyId)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Accounting periods could not be maintained for a society");
                }
            }
            if (societies.size() < PAGE_SIZE) {
                return;
            }
            after = societies.getLast();
        }
    }

    private void maintain(UUID societyId, LocalDate today) {
        tenantSql.setTenant(societyId);
        periods.ensurePeriods(societyId, today);
        periods.findLatest()
                .filter(latest -> !latest.endsOn().isAfter(today.plusDays(COVERAGE_WARNING_DAYS)))
                .filter(latest -> continuesManually(societyId, latest))
                .filter(latest -> periods.appendCoverageLow(societyId, latest))
                .ifPresent(latest -> outbox.append(new OutboxEvent(
                        societyId,
                        "treasury.period.coverage-low",
                        jsonMapper.createObjectNode()
                                .put("periodId", latest.id())
                                .put("coveredUntil", latest.endsOn().toString()))));
    }

    private boolean continuesManually(UUID societyId, AccountingPeriod latest) {
        LocalDate nextYear = AccountingCalendar.financialYearStart(latest.endsOn().plusDays(1));
        return periods.modeFor(societyId, nextYear) == AccountingPeriodMode.MANUAL;
    }
}
