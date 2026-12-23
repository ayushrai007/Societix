package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.data.VendorContractRepository;
import com.societix.treasury.domain.AccountingCalendar;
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
 * Announces vendor contract renewal reminders when they fall due (SOC-112). Each day, for every
 * society, it claims the reminders due by today and writes one {@code treasury.contract.renewal-due}
 * event per claim. The claim and the event commit together, so a repeated, concurrent or missed run
 * announces each contract's reminder date exactly once.
 */
@Component
public class VendorContractRenewalReminderJob implements DueWorkJob {

    private static final Logger logger = LoggerFactory.getLogger(VendorContractRenewalReminderJob.class);
    private static final int PAGE_SIZE = 200;

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository societies;
    private final VendorContractRepository contracts;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;
    private final Clock clock;

    @Autowired
    public VendorContractRenewalReminderJob(
            TenantSql tenantSql,
            AccountingPeriodRepository societies,
            VendorContractRepository contracts,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this(tenantSql, societies, contracts, outbox, jsonMapper, transactionManager, Clock.systemUTC());
    }

    public VendorContractRenewalReminderJob(
            TenantSql tenantSql,
            AccountingPeriodRepository societies,
            VendorContractRepository contracts,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.tenantSql = tenantSql;
        this.societies = societies;
        this.contracts = contracts;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Override
    public String jobKey() {
        return "treasury.contract-renewal-reminders";
    }

    @Override
    public void runDueWork() {
        LocalDate today = AccountingCalendar.today(clock);
        UUID after = null;
        while (true) {
            UUID cursor = after;
            List<UUID> page = transactions.execute(status -> societies.findSocieties(cursor, PAGE_SIZE));
            for (UUID societyId : page) {
                try {
                    transactions.executeWithoutResult(status -> remind(societyId, today));
                } catch (RuntimeException exception) {
                    logger.atError()
                            .addKeyValue("jobKey", jobKey())
                            .addKeyValue("societyId", societyId)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("Contract renewal reminders could not be claimed for a society");
                }
            }
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast();
        }
    }

    private void remind(UUID societyId, LocalDate today) {
        tenantSql.setTenant(societyId);
        for (UUID contractId : contracts.claimDueRenewalReminders(today)) {
            contracts.find(contractId).ifPresent(contract -> outbox.append(new OutboxEvent(
                    societyId,
                    TreasuryEventTypes.CONTRACT_RENEWAL_DUE,
                    jsonMapper.createObjectNode()
                            .put("contractId", contract.id().toString())
                            .put("vendorId", contract.vendorId().toString())
                            .put("endsOn", contract.endsOn().toString())
                            .put("renewalType", contract.renewalType().name())
                            .put("reminderOn", contract.renewalReminderOn().toString()))));
        }
    }
}
