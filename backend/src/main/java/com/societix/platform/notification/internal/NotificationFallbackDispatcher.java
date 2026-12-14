package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.outbox.OutboxMessage;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Resumes the notification ladder at SMS when a signed WhatsApp callback reports failure. */
@Component
public class NotificationFallbackDispatcher {

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final NotificationRequestedHandler handler;

    public NotificationFallbackDispatcher(
            JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, NotificationRequestedHandler handler) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.handler = handler;
    }

    @Transactional
    public void fallbackAfterWhatsAppFailure(UUID societyId, UUID eventId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
        Optional<OutboxMessage> message = jdbcTemplate.query(
                        "SELECT id, tenant_id, event_type, payload::text AS payload, created_at "
                                + "FROM outbox WHERE tenant_id = ? AND id = ?",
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
                        eventId)
                .stream()
                .findFirst();
        message.ifPresent(this::dispatchSmsFallback);
    }

    private void dispatchSmsFallback(OutboxMessage message) {
        try {
            handler.fallbackAfterWhatsAppFailure(message);
        } catch (NotificationDeliveryException ignored) {
            // The attempt is durably logged. Retrying a signed callback cannot make an uncertain send safe.
        }
    }
}
