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
import com.societix.platform.identity.api.AddUnitOwnerRequest;
import com.societix.platform.identity.api.HouseholdMemberRequest;
import com.societix.platform.identity.api.OwnershipSharesRequest;
import com.societix.platform.identity.api.UnitOwnerResponse;
import com.societix.platform.identity.api.UnitOwnersResponse;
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
            // Vacating ends residence only. Owners keep their ownership and membership; a resident is
            // suspended only when they no longer live in, look after or own any unit (SOC-17).
            List<UUID> occupants = units.findActiveOccupantMembershipIds(tenantId, unitId);
            units.lockMemberships(tenantId, occupants);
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

    /** The unit's current owners and their shares, with the allocation's version (SOC-17). */
    @Transactional(readOnly = true)
    public UnitOwnersResponse owners(UUID tenantId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        requireUnit(tenantId, unitId);
        return ownersOf(tenantId, unitId);
    }

    private UnitOwnersResponse ownersOf(UUID tenantId, UUID unitId) {
        return units.findOwnersWithVersion(tenantId, unitId);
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
    public UnitOwnersResponse addOwner(UUID tenantId, UUID unitId, AddUnitOwnerRequest request) {
        tenantSql.setTenant(tenantId);
        units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        units.lockMemberships(tenantId, List.of(request.membershipId()));
        requireApprovedResident(tenantId, request.membershipId());
        if (units.findActiveOwners(tenantId, unitId).stream().anyMatch(owner -> owner.shareBasisPoints() == null)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A current owner's share is unknown; record the shares with PUT /owners/shares first");
        }
        java.time.LocalDate startsOn = request.startsOn() == null ? today() : request.startsOn();
        requireNotBeforeLatestOwnership(tenantId, unitId, startsOn);
        try {
            units.insertOwnership(tenantId, unitId, request.membershipId(), request.shareBasisPoints(), startsOn);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "The member already owns this unit, or the shares would exceed 10000", exception);
        }
        return ownersOf(tenantId, unitId);
    }

    /**
     * The Secretary confirms an ownership that V27 inferred from the member's stay before SOC-17: its
     * dates and share stay as they are and it becomes verified, so the owner may vote (SOC-19). Wrong
     * shares are corrected with {@link #setOwnershipShares}. Confirming twice changes nothing; a member
     * who owns no part of the unit now or later gets 404.
     */
    @Transactional
    public UnitOwnersResponse confirmOwnership(UUID tenantId, UUID unitId, UUID membershipId, String confirmedBy) {
        tenantSql.setTenant(tenantId);
        units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        if (units.confirmLegacyOwnership(tenantId, unitId, membershipId, confirmedBy) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "The member does not own this unit");
        }
        return ownersOf(tenantId, unitId);
    }

    /**
     * Records the unit's ownership shares from {@code effectiveFrom} (SOC-17). The request names every
     * current owner once. Their active rows end on {@code effectiveFrom} and new rows with the given
     * shares start that day, so earlier shares, known or unknown, stay as history.
     */
    @Transactional
    public UnitOwnersResponse setOwnershipShares(UUID tenantId, UUID unitId, OwnershipSharesRequest request) {
        tenantSql.setTenant(tenantId);
        units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        java.util.Map<UUID, Integer> shares = new java.util.LinkedHashMap<>();
        for (OwnershipSharesRequest.Share share : request.shares()) {
            if (shares.put(share.membershipId(), share.shareBasisPoints()) != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Each owner is named once");
            }
        }
        if (shares.values().stream().mapToLong(Integer::longValue).sum() > 10000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The shares add up to more than 10000");
        }
        java.util.Set<UUID> current = units.findActiveOwners(tenantId, unitId).stream()
                .map(UnitOwnerResponse::membershipId)
                .collect(java.util.stream.Collectors.toSet());
        if (!current.equals(shares.keySet())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "The shares must name exactly the unit's current owners");
        }
        List<UnitOwnerResponse> owners = units.findActiveOwners(tenantId, unitId);
        boolean unchanged = owners.stream()
                .allMatch(owner -> java.util.Objects.equals(owner.shareBasisPoints(), shares.get(owner.membershipId())));
        if (unchanged) {
            // A retry, or the shares already in force: nothing changes and no history is added.
            return ownersOf(tenantId, unitId);
        }
        long version = units.ownershipVersion(tenantId, unitId);
        if (request.expectedVersion() != version) {
            // An older allocation sent again must not overwrite a newer one (SOC-50).
            throw new StaleVersionException("unit's ownership", version);
        }
        requireNotBeforeLatestOwnership(tenantId, unitId, request.effectiveFrom());
        units.endActiveOwnerships(tenantId, unitId, request.effectiveFrom());
        try {
            shares.forEach((membershipId, share) ->
                    units.insertOwnership(tenantId, unitId, membershipId, share, request.effectiveFrom()));
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "The shares would take the unit above 10000 on some day", exception);
        }
        return ownersOf(tenantId, unitId);
    }

    /**
     * An ownership change starts no earlier than the unit's latest ownership row, so it never reaches
     * back under an allocation recorded later, or one scheduled for a later day.
     */
    private void requireNotBeforeLatestOwnership(UUID tenantId, UUID unitId, java.time.LocalDate startsOn) {
        java.time.LocalDate latestStart = units.latestOwnershipStart(tenantId, unitId);
        if (latestStart != null && startsOn.isBefore(latestStart)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The ownership change cannot start before the unit's latest ownership change on " + latestStart);
        }
    }

    /** Today in the society's calendar. Every society so far is in Asia/Kolkata (SOC-23 adds its own). */
    private static java.time.LocalDate today() {
        return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
    }

    /**
     * Adds a member to the unit's household as family or caretaker (SOC-17). A pending resident whose
     * membership request asked for this unit and relationship is approved here with the given roles;
     * an approved member joins the household as before.
     */
    @Transactional
    public List<UnitResidentResponse> addHouseholdMember(
            UUID tenantId, UUID unitId, HouseholdMemberRequest request, String approverFirebaseUid) {
        if (request.relationship() != ResidenceRelationship.FAMILY
                && request.relationship() != ResidenceRelationship.CARETAKER) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A household member is FAMILY or CARETAKER");
        }
        if (request.movedInOn() != null && request.movedInOn().isAfter(today())) {
            // A stay that starts later would count as a current one; scheduled move-ins are not supported.
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "movedInOn cannot be in the future");
        }
        tenantSql.setTenant(tenantId);
        if (units.isPendingResident(tenantId, request.membershipId())) {
            if (request.roles() == null || request.roles().isEmpty()) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "Approving a pending household member needs roles");
            }
            memberships.approveHouseholdMember(tenantId, request.membershipId(), unitId, request.relationship(),
                    request.roles(), approverFirebaseUid, request.movedInOn());
            return units.findActiveResidents(tenantId, unitId);
        }
        if (request.roles() != null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Roles are given only when approving a pending household member");
        }
        UnitResponse unit = units.lockById(tenantId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        if (unit.lifecycleState() == UnitLifecycleState.INACTIVE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive units cannot receive occupancy");
        }
        units.lockMemberships(tenantId, List.of(request.membershipId()));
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
