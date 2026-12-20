package com.societix.platform.identity.internal;

import com.societix.platform.web.StaleVersionException;
import com.societix.platform.identity.api.UnitPageResponse;
import com.societix.platform.identity.api.UnitOccupancyHistoryPageResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.data.UnitAdministrationRepository;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.api.BlockRequest;
import com.societix.platform.identity.api.BlockResponse;
import com.societix.platform.identity.api.UnitLabelHistoryResponse;
import com.societix.platform.identity.api.UnitMeterRequest;
import com.societix.platform.identity.api.UnitMeterResponse;
import java.util.List;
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
        if (request.blockId() != null && !units.blockExists(tenantId, request.blockId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Block was not found");
        }
        if (!java.util.Objects.equals(current.blockId(), request.blockId())
                || !current.unitLabel().equals(request.unitLabel())) {
            // Bills issued before the rename keep the label they printed (SOC-18).
            units.recordLabel(tenantId, unitId, current.blockId(), current.unitLabel());
        }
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

    @Transactional(readOnly = true)
    public List<UnitLabelHistoryResponse> labelHistory(UUID tenantId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return units.findLabelHistory(tenantId, unitId);
    }

    @Transactional(readOnly = true)
    public List<UnitMeterResponse> meters(UUID tenantId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return units.findMeters(tenantId, unitId);
    }

    @Transactional
    public List<UnitMeterResponse> addMeter(UUID tenantId, UUID unitId, UnitMeterRequest request) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        try {
            units.insertMeter(tenantId, unitId, request);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This meter is already registered", exception);
        }
        return units.findMeters(tenantId, unitId);
    }

    /** The society's blocks, towers, wings or phases in their sort order (SOC-18). */
    @Transactional(readOnly = true)
    public List<BlockResponse> blocks(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        return units.findBlocks(tenantId);
    }

    @Transactional
    public BlockResponse createBlock(UUID tenantId, BlockRequest request) {
        tenantSql.setTenant(tenantId);
        try {
            return units.insertBlock(tenantId, request);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A block with this name already exists", exception);
        }
    }

    @Transactional(readOnly = true)
    public List<UnitResponse> unitsInBlock(UUID tenantId, UUID blockId) {
        tenantSql.setTenant(tenantId);
        if (!units.blockExists(tenantId, blockId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Block was not found");
        }
        return units.findUnitsInBlock(tenantId, blockId);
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
