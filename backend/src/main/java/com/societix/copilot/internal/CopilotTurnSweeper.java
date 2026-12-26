package com.societix.copilot.internal;

import java.util.List;
import java.util.UUID;
import net.javacrumbs.shedlock.core.LockAssert;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Picks up conversation turns whose hand-off to a worker was lost (a full worker pool, a restart, a
 * worker that died holding a lease) and hands them to {@link CopilotTurnWorker} again (SOC-181 part 3).
 * It reads only society and message ids, through the {@code copilot_turns_due} SECURITY DEFINER function;
 * each turn is then claimed under its own society's RLS. One instance sweeps at a time.
 */
@Component
@ConditionalOnProperty(prefix = "societix.copilot.conversations.sweep", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class CopilotTurnSweeper {

    static final String LOCK_NAME = "societixCopilotTurnSweep";
    static final int BATCH = 50;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate reads;
    private final CopilotTurnWorker worker;

    CopilotTurnSweeper(JdbcTemplate jdbc, PlatformTransactionManager transactions, CopilotTurnWorker worker) {
        this.jdbc = jdbc;
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
        this.worker = worker;
    }

    /** Hands every due turn, up to {@link #BATCH}, to the worker. */
    @Scheduled(fixedDelayString = "${societix.copilot.conversations.sweep.delay-ms:5000}")
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT1M")
    public void sweep() {
        LockAssert.assertLocked();
        List<Due> due = reads.execute(status -> jdbc.query("SELECT tenant_id, message_id FROM copilot_turns_due(?)",
                (row, number) -> new Due(row.getObject("tenant_id", UUID.class), row.getObject("message_id", UUID.class)),
                BATCH));
        for (Due turn : due) {
            worker.dispatch(turn.tenant(), turn.messageId());
        }
    }

    private record Due(UUID tenant, UUID messageId) {}
}
