package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.FundBalanceRepository;
import com.societix.treasury.funds.FundBalances;
import com.societix.treasury.funds.UnknownFundException;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Live fund balances for other modules (SOC-163); each call joins the caller's transaction. */
@Service
class FundBalanceService implements FundBalances {

    private final TenantSql tenantSql;
    private final FundBalanceRepository repository;

    FundBalanceService(TenantSql tenantSql, FundBalanceRepository repository) {
        this.tenantSql = tenantSql;
        this.repository = repository;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Snapshot activeFunds(UUID societyId, Collection<String> accountCodes) {
        tenantSql.setTenant(societyId);
        Set<String> codes = new TreeSet<>(accountCodes);
        Snapshot snapshot = repository.activeByCode(societyId, codes.toArray(String[]::new));
        snapshot.funds().forEach(fund -> codes.remove(fund.accountCode()));
        if (!codes.isEmpty()) {
            throw new UnknownFundException(List.copyOf(codes));
        }
        return snapshot;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Snapshot balances(UUID societyId, Collection<Long> accountIds) {
        tenantSql.setTenant(societyId);
        return repository.byId(societyId, accountIds.stream().distinct().toArray(Long[]::new));
    }
}
