package com.societix.platform.notification;

import java.util.Objects;
import java.util.UUID;

/**
 * A request from a module to notify one resident. {@code residentId} is SOC-11's identity ID / JWT
 * {@code userId}; the event never contains the resident's phone number. Message content is kept out
 * of logs. {@code link} is optional: the record the notification is about (SOC-32).
 */
public record NotificationRequest(
        UUID societyId, UUID residentId, String channelKey, String title, String body, DeepLink link) {

    public NotificationRequest(UUID societyId, UUID residentId, String channelKey, String title, String body) {
        this(societyId, residentId, channelKey, title, body, null);
    }

    public NotificationRequest {
        Objects.requireNonNull(societyId, "societyId must not be null");
        Objects.requireNonNull(residentId, "residentId must not be null");
        Objects.requireNonNull(channelKey, "channelKey must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(body, "body must not be null");
        if (channelKey.isBlank() || title.isBlank() || body.isBlank()) {
            throw new IllegalArgumentException("channelKey, title, and body must not be blank");
        }
    }

    tools.jackson.databind.JsonNode toPayload(tools.jackson.databind.json.JsonMapper mapper) {
        tools.jackson.databind.node.ObjectNode payload = mapper.createObjectNode()
                .put("residentId", residentId.toString())
                .put("channelKey", channelKey)
                .put("title", title)
                .put("body", body);
        if (link != null) {
            payload.put("resourceType", link.resourceType()).put("resourceId", link.resourceId().toString());
        }
        return payload;
    }
}
