package com.societix.platform.identity.domain;

/**
 * The relationship a resident applies with (SOC-14, widened by SOC-17). An {@code OWNER} application
 * records ownership and residence; the others record residence only. Family members and caretakers
 * apply to an existing unit.
 */
public enum UnitRelationship {
    OWNER(ResidenceRelationship.OWNER_RESIDENT),
    TENANT(ResidenceRelationship.TENANT),
    FAMILY(ResidenceRelationship.FAMILY),
    CARETAKER(ResidenceRelationship.CARETAKER);

    private final ResidenceRelationship residence;

    UnitRelationship(ResidenceRelationship residence) {
        this.residence = residence;
    }

    public ResidenceRelationship residence() {
        return residence;
    }

    /** Family members and caretakers join a unit that already exists; they cannot propose one. */
    public boolean needsExistingUnit() {
        return this == FAMILY || this == CARETAKER;
    }
}
