package com.societix.platform.settings;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Read settings from a tenant-bound transaction. Consumers can pin the version they used. */
public interface SocietySettings {

    Value current(UUID tenantId, SettingKey key);

    Optional<Value> atVersion(UUID tenantId, SettingKey key, long version);

    record Value(String key, JsonNode value, long version, UUID updatedBy, Instant updatedAt) {}
}
