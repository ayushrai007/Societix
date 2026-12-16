package com.societix.platform.society.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.data.SocietyRepository;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.platform.society.domain.Society;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SocietyOnboardingService {

    private final SocietyRepository societies;
    private final TenantSql tenantSql;

    public SocietyOnboardingService(SocietyRepository societies, TenantSql tenantSql) {
        this.societies = societies;
        this.tenantSql = tenantSql;
    }

    @Transactional
    public Society onboard(CreateSocietyRequest request) {
        UUID id = UUID.randomUUID();
        // The tenant registry is itself protected by RLS. During onboarding the new
        // tenant is the only valid context for the row being inserted. This is a platform
        // administrator operation, so it may target a society other than the caller's own.
        tenantSql.setOperatorTenant(id);
        AccountingPeriodMode periodMode = request.accountingPeriodMode() == null
                ? AccountingPeriodMode.MONTHLY
                : AccountingPeriodMode.valueOf(request.accountingPeriodMode());
        // V11, V12 and V17 triggers on society also create its ledger accounts and accounting periods.
        return societies.save(new Society(id, request.name(), request.address(), request.state(), periodMode));
    }
}
