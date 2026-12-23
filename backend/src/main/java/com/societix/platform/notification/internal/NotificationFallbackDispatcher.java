package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Resumes the notification ladder at SMS when a signed WhatsApp callback reports failure. */
@Component
public class NotificationFallbackDispatcher implements OutboxEventHandler {

    static final String EVENT_TYPE = "notification.sms-fallback.requested";

    static final String HANDLER_KEY = "platform-notification-sms-fallback-v1";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final NotificationRequestedHandler handler;

    public NotificationFallbackDispatcher(
            JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, NotificationRequestedHandler handler) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.handler = handler;
    }

    @Override
    public String eventType() {
        return EVENT_TYPE;
    }

    @Override
    public String handlerKey() {
        return HANDLER_KEY;
    }

    @Override
    public void handle(OutboxMessage message) {
        UUID eventId = UUID.fromString(message.payload().required("notificationEventId").stringValue());
        // Dispatch with the original event ID for attempt history, callbacks and deduplication.
        OutboxMessage original = originalRequest(message.societyId(), eventId)
                .orElseThrow(() -> new IllegalStateException("Original notification request was not found"));
        handler.fallbackAfterWhatsAppFailure(original);
    }

    private Optional<OutboxMessage> originalRequest(UUID societyId, UUID eventId) {
        return jdbcTemplate.query(
                        "SELECT id, tenant_id, event_type, payload::text AS payload, created_at "
                                + "FROM outbox WHERE tenant_id = ? AND id = ? AND event_type = ?",
                        (result, rowNumber) -> {
                            try {
                                JsonNode payload = jsonMapper.readTree(result.getString("payload"));
                                Timestamp createdAt = result.getTimestamp("created_at");
                                return new OutboxMessage(
                                        result.getObject("id", UUID.class),
                                        result.getObject("tenant_id", UUID.class),
                                        result.getString("event_type"),
                                        payload,
                                        createdAt.toInstant());
                            } catch (JacksonException exception) {
                                throw new IllegalStateException("Notification outbox payload is invalid");
                            }
                        },
                        societyId,
                        eventId,
                        NotificationService.EVENT_TYPE)
                .stream()
                .findFirst();
    }
}
