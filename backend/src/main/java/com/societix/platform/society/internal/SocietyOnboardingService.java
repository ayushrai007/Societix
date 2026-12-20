package com.societix.platform.society.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.data.SocietyRepository;
import com.societix.platform.society.domain.Society;
import com.societix.platform.BadRequestException;
import java.time.DateTimeException;
import java.time.ZoneId;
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
        return societies.save(new Society(id, request.name(), request.address(), request.state(), timezone));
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
