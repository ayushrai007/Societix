package com.societix.gate.vehicles;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Matching and importing against a society's vehicle register. Plate readers and tag readers
 * (SOC-124) match with {@link #findActive} and {@link #findByTag}; the import (SOC-201) adds vehicles
 * with {@link #register}. Every call runs in the caller's transaction for that society.
 */
public interface VehicleRegister {

    /** The active vehicle with this registration number, however it is spaced or cased. */
    Optional<KnownVehicle> findActive(UUID tenantId, String registrationNumber);

    /** The active vehicle that currently carries this tag. */
    Optional<KnownVehicle> findByTag(UUID tenantId, TagKind kind, String tagReference);

    /**
     * Registers a vehicle to a unit. Registering a number that is already active on the same unit
     * returns that vehicle.
     *
     * @throws RegistrationInUseException if the number is active on another unit
     * @throws IllegalArgumentException if the number is not 4 to 12 letters and digits
     */
    KnownVehicle register(UUID tenantId, NewVehicle vehicle, UUID registeredByMembershipId);

    /** Upper-case letters and digits only: {@code "mh 12 ab-1234"} becomes {@code "MH12AB1234"}. */
    static String normalise(String registrationNumber) {
        String normalised = registrationNumber == null ? ""
                : registrationNumber.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        if (!normalised.matches("[A-Z0-9]{4,12}")) {
            throw new IllegalArgumentException("A registration number has 4 to 12 letters and digits");
        }
        return normalised;
    }

    /** All but the last four characters hidden, for lists shown to guards. */
    static String mask(String normalisedRegistration) {
        int hidden = normalisedRegistration.length() - 4;
        return "•".repeat(Math.max(hidden, 0)) + normalisedRegistration.substring(Math.max(hidden, 0));
    }

    record NewVehicle(UUID unitId, String registrationNumber, VehicleKind kind, String makeModel,
                      UUID ownerMembershipId) {}

    record KnownVehicle(UUID vehicleId, UUID unitId, VehicleKind kind) {}
}
