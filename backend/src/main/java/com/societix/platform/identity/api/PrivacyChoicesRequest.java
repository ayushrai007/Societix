package com.societix.platform.identity.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** {@code directoryPhone}: {@code HIDDEN} keeps the phone out of the resident directory; {@code MEMBERS} shows it. */
public record PrivacyChoicesRequest(@NotNull @Pattern(regexp = "HIDDEN|MEMBERS") String directoryPhone) {}
