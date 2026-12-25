package com.societix.platform.society.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.data.SocietyRepository;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.platform.society.domain.Society;
import com.societix.platform.BadRequestException;
import com.societix.platform.tenancy.RequestTenantContext;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Optional;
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
        String timezone = knownZone(request.timezoneOrDefault());
        UUID id = UUID.randomUUID();
        // The tenant registry is itself protected by RLS. During onboarding the new
        // tenant is the only valid context for the row being inserted. This is a platform
        // administrator operation, so it may target a society other than the caller's own.
        tenantSql.setOperatorTenant(id);
        AccountingPeriodMode periodMode = request.accountingPeriodMode() == null
                ? AccountingPeriodMode.MONTHLY
                : AccountingPeriodMode.valueOf(request.accountingPeriodMode());
        // V11, V12 and V17 triggers on society also create its ledger accounts and accounting periods.
        return societies.save(new Society(id, request.name(), request.address(), request.state(), periodMode, timezone));
    }

    /**
     * Finds a society for the caller. A platform administrator may read any society; anyone else only
     * the society their verified request is bound to. Every other id is empty, never an error, so a
     * caller cannot tell another society's id from one that does not exist.
     */
    @Transactional(readOnly = true)
    public Optional<Society> find(UUID id, boolean platformAdmin) {
        if (platformAdmin) {
            tenantSql.setOperatorTenant(id);
            return societies.findById(id);
        }
        Optional<UUID> requestSociety = RequestTenantContext.current();
        if (requestSociety.isEmpty() || !requestSociety.get().equals(id)) {
            return Optional.empty();
        }
        return societies.findById(id);
    }

    /** Accepts only a region-based IANA zone, such as Asia/Kolkata; a fixed offset has no daylight rules. */
    private static String knownZone(String timezone) {
        try {
            ZoneId zone = ZoneId.of(timezone);
            if (zone.getId().equals(timezone) && timezone.contains("/")) {
                return timezone;
            }
        } catch (DateTimeException ignored) {
            // reported below
        }
        throw new BadRequestException("Invalid time zone", "timezone must be an IANA time zone such as Asia/Kolkata", null);
    }
}
