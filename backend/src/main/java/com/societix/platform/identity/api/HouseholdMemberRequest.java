package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.ResidenceRelationship;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Adds an approved member to a unit's household as {@code FAMILY} or {@code CARETAKER} (SOC-17).
 * {@code movedInOn} defaults to today.
 */
public record HouseholdMemberRequest(
        @NotNull UUID membershipId, @NotNull ResidenceRelationship relationship, LocalDate movedInOn) {}
