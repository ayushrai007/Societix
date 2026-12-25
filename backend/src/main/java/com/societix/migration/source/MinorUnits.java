package com.societix.migration.source;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

/** Converts decimal rupee amounts to exact paise. Never rounds: more than two decimals is rejected. */
final class MinorUnits {

    private static final Pattern PLAIN = Pattern.compile("[+-]?\\d+(\\.\\d+)?");
    private static final Pattern GROUPED = Pattern.compile("[+-]?\\d{1,3}(,\\d{2,3})*(\\.\\d+)?");

    private MinorUnits() {
    }

    /** Parses a plain decimal such as {@code -1500.50}. Empty if it is not one or has more than 2 decimals. */
    static Optional<Long> parse(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String value = text.strip();
        if (!PLAIN.matcher(value).matches()) {
            return Optional.empty();
        }
        return of(new BigDecimal(value));
    }

    /** Like {@link #parse} but also accepts digit grouping such as {@code 1,50,000.00}. */
    static Optional<Long> parseGrouped(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String value = text.strip();
        if (GROUPED.matcher(value).matches()) {
            value = value.replace(",", "");
        }
        return parse(value);
    }

    static Optional<Long> of(BigDecimal amount) {
        BigDecimal normalised = amount.stripTrailingZeros();
        if (normalised.scale() > 2) {
            return Optional.empty();
        }
        try {
            return Optional.of(amount.movePointRight(2).longValueExact());
        } catch (ArithmeticException tooLarge) {
            return Optional.empty();
        }
    }
}
