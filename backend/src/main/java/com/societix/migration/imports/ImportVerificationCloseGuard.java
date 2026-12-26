package com.societix.migration.imports;

import com.societix.treasury.posting.PeriodCloseGuard;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-202: a period that holds a committed import cannot close until that import is verified, by a run
 * whose every line matched or by a treasurer's recorded acceptance of the latest run.
 *
 * <p>An import holds the dates from its opening date (its opening journal's, or a later file's compared
 * opening balances', else its first voucher's) to its last voucher.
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
    private final HistoryImportService imports;

    ImportVerificationCloseGuard(ImportVerificationRepository runs, ImportJobRepository jobs, HistoryImportService imports) {
        this.runs = runs;
        this.jobs = jobs;
        this.imports = imports;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<String> reasonToKeepOpen(UUID tenantId, LocalDate startsOn, LocalDate endsOn) {
        for (ImportVerificationRepository.UnverifiedJob job : runs.unverifiedCommittedJobs()) {
            LocalDate first = jobs.find(job.id()).map(found -> imports.openingDateOf(tenantId, found))
                    .orElse(job.firstDate());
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
