package com.societix.platform.identity.internal;

import com.societix.platform.web.StaleVersionException;
import com.societix.platform.identity.api.UnitPageResponse;
import com.societix.platform.identity.api.UnitOccupancyHistoryPageResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.data.UnitAdministrationRepository;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.api.AddUnitOwnerRequest;
import com.societix.platform.identity.api.HouseholdMemberRequest;
import com.societix.platform.identity.api.UnitOwnerResponse;
import com.societix.platform.identity.api.UnitResidentResponse;
import com.societix.platform.identity.domain.ResidenceRelationship;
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
            // Vacating ends residence only. Owners keep their ownership and membership; a resident is
            // suspended only when they no longer live in, look after or own any unit (SOC-17).
            List<UUID> occupants = units.findActiveOccupantMembershipIds(tenantId, unitId);
            units.endActiveOccupancies(tenantId, unitId);
            for (UUID membershipId : occupants) {
                if (!units.hasActiveRelationship(tenantId, membershipId)) {
                    memberships.suspendIfApproved(tenantId, membershipId);
                }
            }
        }
        units.updateLifecycle(tenantId, unitId, target);
        return requireUnit(tenantId, unitId);
    }

    /** The unit's current owners and their shares (SOC-17). */
    @Transactional(readOnly = true)
    public List<UnitOwnerResponse> owners(UUID tenantId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return units.findActiveOwners(tenantId, unitId);
    }

    /** Who currently lives in or looks after the unit (SOC-17). */
    @Transactional(readOnly = true)
    public List<UnitResidentResponse> residents(UUID tenantId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return units.findActiveResidents(tenantId, unitId);
    }

    /** Records that an approved member owns the unit, alone or with co-owners (SOC-17). */
    @Transactional
    public List<UnitOwnerResponse> addOwner(UUID tenantId, UUID unitId, AddUnitOwnerRequest request) {
        tenantSql.setTenant(tenantId);
        units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        requireApprovedResident(tenantId, request.membershipId());
        try {
            units.insertOwnership(tenantId, unitId, request.membershipId(), request.shareBasisPoints(), request.startsOn());
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "The member already owns this unit, or the shares would exceed 10000", exception);
        }
        return units.findActiveOwners(tenantId, unitId);
    }

    /** Adds an approved member to the unit's household as family or caretaker (SOC-17). */
    @Transactional
    public List<UnitResidentResponse> addHouseholdMember(UUID tenantId, UUID unitId, HouseholdMemberRequest request) {
        if (request.relationship() != ResidenceRelationship.FAMILY
                && request.relationship() != ResidenceRelationship.CARETAKER) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A household member is FAMILY or CARETAKER");
        }
        tenantSql.setTenant(tenantId);
        UnitResponse unit = units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        if (unit.lifecycleState() == UnitLifecycleState.INACTIVE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive units cannot receive occupancy");
        }
        requireApprovedResident(tenantId, request.membershipId());
        try {
            units.insertOccupancy(tenantId, unitId, request.membershipId(), request.relationship(), request.movedInOn());
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The member already lives in this unit", exception);
        }
        if (unit.lifecycleState() == UnitLifecycleState.VACANT) {
            units.updateLifecycle(tenantId, unitId, UnitLifecycleState.ACTIVE);
        }
        return units.findActiveResidents(tenantId, unitId);
    }

    private void requireApprovedResident(UUID tenantId, UUID membershipId) {
        if (!units.isApprovedResident(tenantId, membershipId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Approved resident membership was not found");
        }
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
