package com.societix.platform.settings;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.Role;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** The finite, typed registry of society settings. Each key has a fixed write role and default. */
public enum SettingKey {
    BILLING_FREQUENCY("billing.frequency", "MONTHLY", text("MONTHLY"), Role.TREASURER,
            value -> value.isString() && value.asString().equals("MONTHLY")),
    BILLING_INVOICE_DAY("billing.invoice_day", "integer 1–31", number(1), Role.TREASURER,
            value -> integerBetween(value, 1, 31)),
    BILLING_DUE_DAY("billing.due_day", "integer 1–31", number(10), Role.TREASURER,
            value -> integerBetween(value, 1, 31)),
    BILLING_START_ON("billing.start_on", "ISO local date or null", absent(), Role.TREASURER,
            SettingKey::optionalDate),
    BILLING_VACANCY_POLICY("billing.vacancy_policy", "EXEMPT or CHARGE", text("EXEMPT"), Role.TREASURER,
            value -> value.isString() && (value.asString().equals("EXEMPT") || value.asString().equals("CHARGE"))),
    BILLING_NOTE_APPROVAL_THRESHOLD("billing.note_approval_threshold_minor", "nonnegative integer paise",
            number(0), Role.TREASURER, value -> integerBetween(value, 0, Long.MAX_VALUE)),
    AMENITY_ADVANCE_DAYS("amenity.default_advance_days", "nonnegative integer days or null",
            absent(), Role.SECRETARY, value -> value.isNull() || integerBetween(value, 0, Integer.MAX_VALUE)),
    /** How a member reaches the grievance officer about personal data (SOC-143): shown in the app. */
    PRIVACY_GRIEVANCE_CONTACT("privacy.grievance_contact", "text of 1 to 200 characters, or null",
            absent(), Role.SECRETARY, value -> value.isNull() || (value.isString()
                    && !value.asString().isBlank() && value.asString().length() <= 200));

    private final String key;
    private final String schema;
    private final JsonNode defaultValue;
    private final Role writeRole;
    private final Predicate<JsonNode> validator;

    SettingKey(String key, String schema, JsonNode defaultValue, Role writeRole, Predicate<JsonNode> validator) {
        this.key = key;
        this.schema = schema;
        this.defaultValue = defaultValue;
        this.writeRole = writeRole;
        this.validator = validator;
    }

    public String key() {
        return key;
    }

    public String schema() {
        return schema;
    }

    public JsonNode defaultValue() {
        return defaultValue.deepCopy();
    }

    public Role writeRole() {
        return writeRole;
    }

    public static SettingKey fromKey(String key) {
        return Arrays.stream(values())
                .filter(setting -> setting.key.equals(key))
                .findFirst()
                .orElseThrow(() -> validation("Unknown society setting key"));
    }

    public void validate(JsonNode value) {
        if (value == null || !validator.test(value)) {
            throw validation("The setting value must match its schema: " + schema);
        }
    }

    private static boolean integerBetween(JsonNode value, long minimum, long maximum) {
        return value.isIntegralNumber() && value.canConvertToLong()
                && value.longValue() >= minimum && value.longValue() <= maximum;
    }

    private static boolean optionalDate(JsonNode value) {
        if (value.isNull()) {
            return true;
        }
        if (!value.isString() || !value.asString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            return false;
        }
        try {
            LocalDate.parse(value.asString());
            return true;
        } catch (DateTimeParseException exception) {
            return false;
        }
    }

    private static JsonNode text(String value) {
        return JsonNodeFactory.instance.stringNode(value);
    }

    private static JsonNode number(long value) {
        return value <= Integer.MAX_VALUE
                ? JsonNodeFactory.instance.numberNode((int) value)
                : JsonNodeFactory.instance.numberNode(value);
    }

    private static JsonNode absent() {
        return JsonNodeFactory.instance.nullNode();
    }

    private static BadRequestException validation(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }
}
