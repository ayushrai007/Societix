package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitRelationship;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record UnitApplicationRequest(UUID unitId, @Valid ProposedUnitDetails proposedUnit, @NotNull UnitRelationship relationship) {

    public boolean hasExactlyOneUnitSelection() {
        return (unitId == null) != (proposedUnit == null);
    }
}
