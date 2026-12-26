package com.societix.copilot.domain;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * One typed parameter of a {@link QueryTemplate}. A value is accepted only if it parses as the type,
 * so no free text from the copilot ever reaches a query; even then it is bound, never concatenated.
 */
public record QueryParameter(String name, Type type, boolean required, List<String> choices) {

    public enum Type { DATE, CHOICE }

    public QueryParameter {
        choices = List.copyOf(choices);
    }

    static QueryParameter date(String name) {
        return new QueryParameter(name, Type.DATE, true, List.of());
    }

    static QueryParameter optionalChoice(String name, List<String> choices) {
        return new QueryParameter(name, Type.CHOICE, false, choices);
    }

    /**
     * The bound value for {@code raw}: a {@link LocalDate} for a date, the exact choice for a choice.
     *
     * @throws IllegalArgumentException when {@code raw} is not a value of this type
     */
    public Object parse(String raw) {
        return switch (type) {
            case DATE -> {
                if (raw == null || !raw.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    throw new IllegalArgumentException(name + " must be a date in the form YYYY-MM-DD");
                }
                try {
                    yield LocalDate.parse(raw);
                } catch (DateTimeParseException invalid) {
                    throw new IllegalArgumentException(name + " must be a date in the form YYYY-MM-DD");
                }
            }
            case CHOICE -> {
                if (!choices.contains(raw)) {
                    throw new IllegalArgumentException(name + " must be one of " + String.join(", ", choices));
                }
                yield raw;
            }
        };
    }
}
