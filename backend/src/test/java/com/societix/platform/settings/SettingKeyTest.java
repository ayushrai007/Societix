package com.societix.platform.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.BadRequestException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SettingKeyTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void everyRegisteredDefaultConformsToItsSchema() {
        for (SettingKey key : SettingKey.values()) {
            key.validate(key.defaultValue());
            assertThat(SettingKey.fromKey(key.key())).isSameAs(key);
        }
    }

    @Test
    void refusesWrongTypesRangesAndUnknownKeys() {
        invalid(SettingKey.BILLING_INVOICE_DAY, "1.5");
        invalid(SettingKey.BILLING_INVOICE_DAY, "0");
        invalid(SettingKey.BILLING_DUE_DAY, "32");
        invalid(SettingKey.BILLING_FREQUENCY, "\"QUARTERLY\"");
        invalid(SettingKey.BILLING_VACANCY_POLICY, "true");
        invalid(SettingKey.BILLING_START_ON, "\"2027-02-29\"");
        invalid(SettingKey.BILLING_NOTE_APPROVAL_THRESHOLD, "-1");
        invalid(SettingKey.AMENITY_ADVANCE_DAYS, "-1");
        invalid(SettingKey.PROCUREMENT_MIN_QUOTATIONS, "0");
        invalid(SettingKey.PROCUREMENT_MIN_QUOTATIONS, "11");
        invalid(SettingKey.PROCUREMENT_MIN_QUOTATIONS, "null");
        assertThatThrownBy(() -> SettingKey.fromKey("unregistered"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SettingKey.fromKey("gate.visitor_retention_days"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SettingKey.fromKey("notifications.quiet_hours"))
                .isInstanceOf(BadRequestException.class);
    }

    private void invalid(SettingKey key, String value) {
        assertThatThrownBy(() -> key.validate(json.readTree(value)))
                .isInstanceOf(BadRequestException.class);
    }
}
