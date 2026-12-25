package com.societix.platform.notification.internal;

import com.societix.platform.notification.MessageClass;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import com.societix.platform.outbox.OutboxWriter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Resumes the notification ladder at SMS when a signed WhatsApp callback reports failure. The callback
 * records a {@code notification.sms-fallback.requested} event; this handler sends the SMS, or during
 * quiet hours holds it as a new SMS request due when they end (SOC-33).
 */
@Component
public class NotificationFallbackDispatcher implements OutboxEventHandler {

    static final String EVENT_TYPE = "notification.sms-fallback.requested";

    static final String HANDLER_KEY = "platform-notification-sms-fallback-v1";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final NotificationRequestedHandler handler;
    private final QuietHours quietHours;
    private final OutboxWriter outboxWriter;

    @Autowired
    public NotificationFallbackDispatcher(
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            NotificationRequestedHandler handler,
            QuietHours quietHours,
            OutboxWriter outboxWriter) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.handler = handler;
        this.quietHours = quietHours;
        this.outboxWriter = outboxWriter;
    }

    /** Without quiet hours: the fallback SMS goes at once. */
    public NotificationFallbackDispatcher(
            JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, NotificationRequestedHandler handler) {
        this(jdbcTemplate, jsonMapper, handler, null, null);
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
        dispatchSmsFallback(original);
    }

    /**
     * Runs the fallback for one notification at once, in the caller's society, as the queued event
     * would. A failed send stays recorded on its attempt; unlike the queued event, nothing retries it.
     */
    @Transactional
    public void fallbackAfterWhatsAppFailure(UUID societyId, UUID eventId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
        try {
            originalRequest(societyId, eventId).ifPresent(this::dispatchSmsFallback);
        } catch (NotificationDeliveryException ignored) {
            // The attempt is durably logged.
        }
    }

    private void dispatchSmsFallback(OutboxMessage original) {
        if (quietHours != null && holdForQuietHours(original)) {
            return;
        }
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

    /**
     * During quiet hours a held message's SMS fallback is not sent at night: it becomes a new
     * {@code notification.requested} event for SMS, due when quiet hours end, marked with the event it
     * replaces so a repeated callback adds nothing (SOC-33).
     */
    private boolean holdForQuietHours(OutboxMessage message) {
        MessageClass messageClass = message.payload().hasNonNull("messageClass")
                ? MessageClass.valueOf(message.payload().required("messageClass").stringValue())
                : MessageClass.TRANSACTIONAL;
        Optional<Instant> until = quietHours.holdUntil(message.societyId(), messageClass, NotificationChannel.SMS);
        if (until.isEmpty()) {
            return false;
        }
        Boolean stillUndelivered = jdbcTemplate.queryForObject(
                """
                SELECT NOT coalesce(bool_or(status IN ('SENT', 'DELIVERED')), false)
                       AND coalesce(bool_or(channel_key = 'whatsapp' AND status = 'FAILED'), false)
                FROM notification_delivery_attempt WHERE tenant_id = ? AND event_id = ?
                """,
                Boolean.class, message.societyId(), message.id());
        if (!Boolean.TRUE.equals(stillUndelivered)) {
            return true;
        }
        jdbcTemplate.queryForList(
                "SELECT id FROM outbox WHERE tenant_id = ? AND id = ? FOR UPDATE",
                UUID.class, message.societyId(), message.id());
        Integer existing = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox WHERE tenant_id = ? AND event_type = ? AND payload->>'fallbackOf' = ?",
                Integer.class, message.societyId(), NotificationService.EVENT_TYPE, message.id().toString());
        if (existing == 0) {
            ObjectNode payload = ((ObjectNode) message.payload().deepCopy())
                    .put("channelKey", NotificationChannel.SMS)
                    .put("fallbackOf", message.id().toString());
            outboxWriter.append(new OutboxEvent(message.societyId(), NotificationService.EVENT_TYPE, payload, until.get()));
        }
        return true;
    }
}
