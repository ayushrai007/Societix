package com.societix.platform.identity.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Why the Secretary needs the full number. It is stored in the access log (SOC-142). */
public record PhoneRevealRequest(@NotBlank @Size(max = 200) String purpose) {}
