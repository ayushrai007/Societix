package com.societix.migration.imports;

import com.societix.treasury.posting.HistoryLedgerReads;
import com.societix.treasury.posting.PeriodCloseGuard;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-202: a period that holds a committed import cannot close until that import is verified, by a run
 * whose every line matched or by a recorded acceptance of the latest run. An acceptance is recorded only
 * once it has the sign-offs the society's policy asks for, so a pending sign-off round still holds the
 * close.
 *
 * <p>An import holds the dates from its opening journal (else its first voucher) to its last voucher.
 *
 * <p>The close calls this under the society's period lock. {@link ImportVerificationService} publishes runs
 * and acceptances under the same lock, so the latest run read here stays the latest until the close commits.
 * An import commit that posts into the period takes its row FOR SHARE (V17), so it commits before the close
 * locks the row, and is read here as COMMITTED, or waits and then meets a period that no longer accepts it.
 */
@Component
class ImportVerificationCloseGuard implements PeriodCloseGuard {

    private final ImportVerificationRepository runs;
    private final ImportJobRepository jobs;
    private final HistoryLedgerReads ledger;

    ImportVerificationCloseGuard(ImportVerificationRepository runs, ImportJobRepository jobs, HistoryLedgerReads ledger) {
        this.runs = runs;
        this.jobs = jobs;
        this.ledger = ledger;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<String> reasonToKeepOpen(UUID tenantId, LocalDate startsOn, LocalDate endsOn) {
        for (ImportVerificationRepository.UnverifiedJob job : runs.unverifiedCommittedJobs()) {
            LocalDate first = job.firstDate();
            boolean hasOpening = jobs.ledgers(job.id()).stream().anyMatch(mapping -> mapping.openingBalanceMinor() != 0);
            if (hasOpening) {
                first = ledger.postedDate(tenantId, job.kind().sourceType(), HistoryImportService.OPENING_SOURCE_KEY)
                        .orElse(first);
            }
            LocalDate last = job.lastDate() != null ? job.lastDate() : first;
            if (first == null || first.isAfter(endsOn) || last.isBefore(startsOn)) {
                continue;
            }
            return Optional.of("The period holds import " + job.id() + ", which is not verified yet"
                    + (job.latestStatus() == null ? "" : " (its latest verification run is " + job.latestStatus() + ")")
                    + "; verify it, or accept its differences with a reason, before the period closes");
        }
        return Optional.empty();
    }
}
