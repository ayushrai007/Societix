package com.societix.platform.identity.api;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * The caller's privacy choices in the request society, and every change to them, newest first (SOC-142).
 * {@code directoryPhone} is {@code HIDDEN} (the default) or {@code MEMBERS}.
 */
public record PrivacyChoicesResponse(String directoryPhone, List<Change> history) {

    public record Change(String choice, String value, OffsetDateTime recordedAt) {}
}
