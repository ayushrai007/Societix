package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.posting.PeriodCloseLock;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The society's period lock, the one {@link AccountingPeriodCloseService} takes before every step, and the
 * period rows a posting takes {@code FOR SHARE}.
 */
@Service
public class PeriodCloseLockService implements PeriodCloseLock {

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository periods;

    public PeriodCloseLockService(TenantSql tenantSql, AccountingPeriodRepository periods) {
        this.tenantSql = tenantSql;
        this.periods = periods;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdCloses(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        periods.lockSociety(tenantId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdPostingsThrough(UUID tenantId, LocalDate through) {
        tenantSql.setTenant(tenantId);
        periods.lockSociety(tenantId);
        periods.lockUnclosedStartingThrough(through);
    }
}
