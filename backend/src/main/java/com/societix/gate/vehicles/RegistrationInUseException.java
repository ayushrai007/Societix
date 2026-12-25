package com.societix.gate.vehicles;

/** The registration number is active on another unit of the society. */
public final class RegistrationInUseException extends RuntimeException {

    public RegistrationInUseException() {
        super("This registration number is already registered to another unit");
    }
}
