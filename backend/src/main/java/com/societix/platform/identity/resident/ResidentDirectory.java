package com.societix.platform.identity.resident;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Approved resident routing read from SOC-14 under the caller's tenant transaction. */
public interface ResidentDirectory {
    List<Unit> units(UUID tenantId, UUID after);
    List<Occupant> occupants(UUID tenantId, UUID unitId);
    Optional<UUID> activeOccupancy(UUID tenantId, UUID residentId);

    record Unit(UUID unitId, String label, String wing, String floor, String routingVersion) {}
    record Occupant(UUID occupancyId, UUID residentId, String routingVersion) {}
}
