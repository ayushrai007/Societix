package com.societix.platform.identity.internal;

import com.societix.platform.web.StaleVersionException;
import com.societix.platform.identity.api.UnitPageResponse;
import com.societix.platform.identity.api.UnitOccupancyHistoryPageResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.data.UnitAdministrationRepository;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.identity.domain.UnitLifecycleState;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class UnitAdministrationService {

    private final UnitAdministrationRepository units;
    private final MembershipService memberships;
    private final TenantSql tenantSql;

    public UnitAdministrationService(
            UnitAdministrationRepository units, MembershipService memberships, TenantSql tenantSql) {
        this.units = units;
        this.memberships = memberships;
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
        UnitResponse current = units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        requireVersion(current, request.expectedVersion());
        try {
            units.update(tenantId, unitId, request);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Unit label is already in use", exception);
        }
        return requireUnit(tenantId, unitId);
    }

    @Transactional(readOnly = true)
    public UnitOccupancyHistoryPageResponse occupancyHistory(UUID tenantId, UUID unitId, int page, int size) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return new UnitOccupancyHistoryPageResponse(
                units.findOccupancyHistory(tenantId, unitId, page, size),
                page,
                size,
                units.countOccupancies(tenantId, unitId));
    }

    @Transactional
    public UnitResponse updateLifecycle(UUID tenantId, UUID unitId, UnitLifecycleState target, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        UnitResponse current = units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        requireVersion(current, expectedVersion);
        if (target == current.lifecycleState()) {
            return current;
        }
        boolean occupied = units.hasActiveOccupancy(tenantId, unitId);
        if ((target == UnitLifecycleState.INACTIVE || target == UnitLifecycleState.ACTIVE) && occupied) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Occupied units cannot change to the requested state");
        }
        if (target == UnitLifecycleState.VACANT && occupied) {
            for (UUID membershipId : units.findActiveOccupantMembershipIds(tenantId, unitId)) {
                memberships.suspendIfApproved(tenantId, membershipId);
            }
            units.endActiveOccupancies(tenantId, unitId);
        }
        units.updateLifecycle(tenantId, unitId, target);
        return requireUnit(tenantId, unitId);
    }

    private static void requireVersion(UnitResponse current, Long expectedVersion) {
        if (expectedVersion == null || current.version() != expectedVersion) {
            throw new StaleVersionException("unit", current.version());
        }
    }

    private UnitResponse requireUnit(UUID tenantId, UUID unitId) {
        return units.findById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
    }
}
