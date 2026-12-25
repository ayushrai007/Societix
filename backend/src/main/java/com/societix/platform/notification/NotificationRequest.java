package com.societix.platform.notification;

import java.util.Objects;
import java.util.UUID;

/**
 * A request from a module to notify one resident. {@code residentId} is SOC-11's identity ID / JWT
 * {@code userId}; the event never contains the resident's phone number. Message content is kept out
 * of logs.
 *
 * <p>{@code summary} is optional: a short, single-line version of {@code body} for channels that cannot
 * carry the full text (WhatsApp template parameters, SMS). In-app always gets the full {@code body}.
 * When it is null, every channel gets {@code body}. {@code messageClass} decides whether a WhatsApp or
 * SMS send may wait for the end of quiet hours (SOC-33); requests that do not name one are
 * {@link MessageClass#TRANSACTIONAL}. {@code link} is optional: the record the notification is about
 * (SOC-32).
 */
public record NotificationRequest(
        UUID societyId, UUID residentId, String channelKey, String title, String body, String summary,
        MessageClass messageClass, DeepLink link) {

    public NotificationRequest(UUID societyId, UUID residentId, String channelKey, String title, String body) {
        this(societyId, residentId, channelKey, title, body, null, MessageClass.TRANSACTIONAL, null);
    }

    public NotificationRequest(
            UUID societyId, UUID residentId, String channelKey, String title, String body, String summary) {
        this(societyId, residentId, channelKey, title, body, summary, MessageClass.TRANSACTIONAL, null);
    }

    public NotificationRequest(
            UUID societyId, UUID residentId, String channelKey, String title, String body, MessageClass messageClass) {
        this(societyId, residentId, channelKey, title, body, null, messageClass, null);
    }

    public NotificationRequest(
            UUID societyId, UUID residentId, String channelKey, String title, String body, DeepLink link) {
        this(societyId, residentId, channelKey, title, body, null, MessageClass.TRANSACTIONAL, link);
    }

    public NotificationRequest(
            UUID societyId, UUID residentId, String channelKey, String title, String body, String summary,
            MessageClass messageClass) {
        this(societyId, residentId, channelKey, title, body, summary, messageClass, null);
    }

    public NotificationRequest(
            UUID societyId, UUID residentId, String channelKey, String title, String body, String summary,
            DeepLink link) {
        this(societyId, residentId, channelKey, title, body, summary, MessageClass.TRANSACTIONAL, link);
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
        if (summary != null && summary.isBlank()) {
            throw new IllegalArgumentException("summary must not be blank when present");
        }
    }

    tools.jackson.databind.JsonNode toPayload(tools.jackson.databind.json.JsonMapper mapper) {
        tools.jackson.databind.node.ObjectNode payload = mapper.createObjectNode()
                .put("residentId", residentId.toString())
                .put("channelKey", channelKey)
                .put("title", title)
                .put("body", body)
                .put("messageClass", messageClass.name());
        if (summary != null) {
            payload.put("summary", summary);
        }
        if (link != null) {
            payload.put("resourceType", link.resourceType()).put("resourceId", link.resourceId().toString());
        }
        return payload;
    }
}
