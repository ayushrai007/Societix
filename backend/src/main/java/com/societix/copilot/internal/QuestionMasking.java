package com.societix.copilot.internal;

import com.societix.copilot.data.MaskingDirectoryRepository;
import com.societix.copilot.domain.PersonalDataMasker;
import com.societix.platform.identity.domain.TenantSql;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Masks a copilot question for personal data before it reaches the model (SOC-181, decided 2026-12-26):
 * reads the society's directory under its tenant, in a read-only transaction whose statement the server
 * cuts off at the answer's deadline ({@link StatementTimeout}), then replaces what {@link PersonalDataMasker}
 * finds with typed placeholders. The directory stays in this call and is not kept, logged or returned.
 * The member's own words for each placeholder are returned only inside {@link PersonalDataMasker.Masked},
 * for the answer service to put back into the reply ([Decided 2026-12-26]); they are never sent, logged
 * or stored.
 */
@Component
class QuestionMasking {

    private final MaskingDirectoryRepository directory;
    private final TenantSql tenantSql;
    private final StatementTimeout statementTimeout;
    private final TransactionTemplate reads;

    QuestionMasking(MaskingDirectoryRepository directory, TenantSql tenantSql, StatementTimeout statementTimeout,
                    PlatformTransactionManager transactions) {
        this.directory = directory;
        this.tenantSql = tenantSql;
        this.statementTimeout = statementTimeout;
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
    }

    /**
     * {@code question} masked with {@code societyId}'s directory, read by {@code deadline}.
     *
     * @throws org.springframework.dao.DataAccessException when the directory cannot be read, by the deadline
     *     ({@link StatementTimeout#isTimeout}) or otherwise
     */
    PersonalDataMasker.Masked mask(UUID societyId, String question, Deadline deadline) {
        PersonalDataMasker.Directory known = reads.execute(status -> {
            statementTimeout.limit(deadline);
            tenantSql.setTenant(societyId);
            return directory.read(societyId);
        });
        return PersonalDataMasker.mask(question, known);
    }
}
