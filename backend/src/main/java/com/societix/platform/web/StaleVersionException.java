package com.societix.platform.web;

/** The request's expected version is not the record's current version: {@code 409 SOC-409-STALE-VERSION}. */
public final class StaleVersionException extends RuntimeException {

    public StaleVersionException(String what, long currentVersion) {
        super("The " + what + " has changed; its current version is " + currentVersion);
    }
}
