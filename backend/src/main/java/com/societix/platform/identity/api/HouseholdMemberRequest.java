package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.ResidenceRelationship;
import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/**
 * Adds a member to a unit's household as {@code FAMILY} or {@code CARETAKER} (SOC-17). The member is
 * either approved already, or a pending resident whose membership request asked for this unit and
 * relationship; a pending member is approved with {@code roles}, which only that case takes.
 * {@code movedInOn} defaults to today.
 */
public record HouseholdMemberRequest(
        @NotNull UUID membershipId,
        @NotNull ResidenceRelationship relationship,
        LocalDate movedInOn,
        Set<Role> roles) {

    public HouseholdMemberRequest(UUID membershipId, ResidenceRelationship relationship, LocalDate movedInOn) {
        this(membershipId, relationship, movedInOn, null);
    }
}
