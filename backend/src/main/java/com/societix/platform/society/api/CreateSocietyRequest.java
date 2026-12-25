package com.societix.platform.society.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code accountingPeriodMode} is optional; the onboarding service defaults it to {@code MONTHLY}.
 *
 * @param timezone the society's IANA time zone, such as {@code Asia/Kolkata}; optional, and
 *     {@code Asia/Kolkata} when left out (SOC-23)
 */
public record CreateSocietyRequest(
        @NotBlank @Size(max = 200) String name,
        @NotBlank @Size(max = 1000) String address,
        @NotBlank @Pattern(regexp = "[A-Z]{2}") String state,
        @Pattern(regexp = "MONTHLY|ANNUAL|MANUAL") String accountingPeriodMode,
        @Size(max = 64) String timezone) {

    public static final String DEFAULT_TIMEZONE = "Asia/Kolkata";

    public CreateSocietyRequest(String name, String address, String state) {
        this(name, address, state, null, null);
    }

    public CreateSocietyRequest(String name, String address, String state, String accountingPeriodMode) {
        this(name, address, state, accountingPeriodMode, null);
    }

    /** The zone to store: the requested one, or the default. */
    public String timezoneOrDefault() {
        return timezone == null || timezone.isBlank() ? DEFAULT_TIMEZONE : timezone;
    }
}
