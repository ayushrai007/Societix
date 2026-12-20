package com.societix.platform.notification;

import java.util.Objects;
import java.util.UUID;

/**
 * A request from a module to notify one resident. {@code residentId} is SOC-11's identity ID / JWT
 * {@code userId}; the event never contains the resident's phone number. Message content is kept out
 * of logs. {@code messageClass} decides whether a WhatsApp or SMS send may wait for the end of quiet
 * hours (SOC-33); requests that do not name one are {@link MessageClass#TRANSACTIONAL}.
 */
public record NotificationRequest(
        UUID societyId, UUID residentId, String channelKey, String title, String body, MessageClass messageClass) {

    public NotificationRequest(UUID societyId, UUID residentId, String channelKey, String title, String body) {
        this(societyId, residentId, channelKey, title, body, MessageClass.TRANSACTIONAL);
    }

    public NotificationRequest {
        Objects.requireNonNull(societyId, "societyId must not be null");
        Objects.requireNonNull(residentId, "residentId must not be null");
        Objects.requireNonNull(channelKey, "channelKey must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(body, "body must not be null");
        Objects.requireNonNull(messageClass, "messageClass must not be null");
        if (channelKey.isBlank() || title.isBlank() || body.isBlank()) {
            throw new IllegalArgumentException("channelKey, title, and body must not be blank");
        }
    }

    tools.jackson.databind.JsonNode toPayload(tools.jackson.databind.json.JsonMapper mapper) {
        return mapper.createObjectNode()
                .put("residentId", residentId.toString())
                .put("channelKey", channelKey)
                .put("title", title)
                .put("body", body)
                .put("messageClass", messageClass.name());
    }
}
