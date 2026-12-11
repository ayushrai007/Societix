package com.societix.platform.identity.internal;

import com.societix.platform.identity.api.UnitPageResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.data.UnitAdministrationRepository;
import com.societix.platform.identity.domain.TenantSql;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class UnitAdministrationService {

    private final UnitAdministrationRepository units;
    private final TenantSql tenantSql;

    public UnitAdministrationService(UnitAdministrationRepository units, TenantSql tenantSql) {
        this.units = units;
        this.tenantSql = tenantSql;
    }

    @Transactional(readOnly = true)
    public UnitPageResponse list(UUID tenantId, int page, int size) {
        tenantSql.setTenant(tenantId);
        return new UnitPageResponse(units.findPage(tenantId, page, size), page, size, units.count(tenantId));
    }

    @Transactional
    public UnitResponse update(UUID tenantId, UUID unitId, UnitUpdateRequest request) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        try {
            units.update(tenantId, unitId, request);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Unit label is already in use", exception);
        }
        return requireUnit(tenantId, unitId);
    }

    private UnitResponse requireUnit(UUID tenantId, UUID unitId) {
        return units.findById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
    }
}
