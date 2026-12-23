package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationDeliveryAttempt;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Durable, tenant-scoped channel attempts keyed by the outbox event. */
@Component
class NotificationDeliveryAttemptStore {

    enum Decision {
        START,
        SKIP_FAILED,
        COMPLETE,
        OUTCOME_UNKNOWN
    }

    private record Attempt(int number, String status) {}

    private final JdbcTemplate jdbcTemplate;

    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    NotificationDeliveryAttemptStore(JdbcTemplate jdbcTemplate, OutboxWriter outbox, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
    Decision begin(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        String eventDecision = jdbcTemplate.queryForObject("""
                SELECT CASE
                    WHEN bool_or(status IN ('SENT', 'DELIVERED')) THEN 'COMPLETE'
                    WHEN bool_or(channel_key <> 'in-app' AND status IN ('STARTED', 'UNKNOWN'))
                        THEN 'OUTCOME_UNKNOWN'
                END
                FROM notification_delivery_attempt WHERE tenant_id = ? AND event_id = ?
                """, String.class, societyId, eventId);
        if (eventDecision != null) {
            return Decision.valueOf(eventDecision);
        }

        Attempt latest = latestAttempt(societyId, eventId, channelKey).orElse(new Attempt(0, "RETRYABLE"));
        if ("RETRYABLE".equals(latest.status()) && latest.number() < NotificationDeliveryAttempt.MAX_ATTEMPTS_PER_CHANNEL) {
            int inserted = jdbcTemplate.update("""
                    INSERT INTO notification_delivery_attempt
                        (tenant_id, event_id, channel_key, attempt_number, status)
                    VALUES (?, ?, ?, ?, 'STARTED') ON CONFLICT DO NOTHING
                    """, societyId, eventId, channelKey, latest.number() + 1);
            if (inserted == 1) {
                return Decision.START;
            }
            latest = latestAttempt(societyId, eventId, channelKey).orElseThrow();
        }
        String state = latest.status();
        if ("STARTED".equals(state) && "in-app".equals(channelKey)) {
            return Decision.START;
        }
        return switch (state) {
            case "FAILED", "RETRYABLE" -> Decision.SKIP_FAILED;
            case "SENT", "DELIVERED" -> Decision.COMPLETE;
            default -> Decision.OUTCOME_UNKNOWN;
        };
    }

    private Optional<Attempt> latestAttempt(UUID societyId, UUID eventId, String channelKey) {
        return jdbcTemplate.query("""
                SELECT attempt_number, status FROM notification_delivery_attempt
                WHERE tenant_id = ? AND event_id = ? AND channel_key = ?
                ORDER BY attempt_number DESC LIMIT 1
                """, (row, index) -> new Attempt(row.getInt("attempt_number"), row.getString("status")),
                societyId, eventId, channelKey).stream().findFirst();
    }

    /** Joins the current transaction so inbox persistence and its delivery log commit together. */
    @Transactional
    void markDelivered(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'DELIVERED', delivered_at = now(), "
                        + "updated_at = now() WHERE tenant_id = ? AND event_id = ? AND channel_key = ? "
                        + "AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
    void markSent(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'SENT', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
    void markFailed(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'FAILED', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
    void markRetryable(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'RETRYABLE', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
    void markUnknown(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'UNKNOWN', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void recordWhatsAppStatus(UUID societyId, UUID eventId, String providerStatus) {
        bindTenant(societyId);
        switch (providerStatus) {
            case "sent" -> jdbcTemplate.update(
                    "UPDATE notification_delivery_attempt SET status = 'SENT', updated_at = now() "
                            + "WHERE tenant_id = ? AND event_id = ? AND channel_key = 'whatsapp' "
                            + "AND status IN ('STARTED', 'UNKNOWN')",
                    societyId,
                    eventId);
            case "delivered", "read" -> jdbcTemplate.update(
                    "UPDATE notification_delivery_attempt SET status = 'DELIVERED', delivered_at = now(), "
                            + "updated_at = now() WHERE tenant_id = ? AND event_id = ? "
                            + "AND channel_key = 'whatsapp' AND status IN ('STARTED', 'UNKNOWN', 'SENT')",
                    societyId,
                    eventId);
            case "failed" -> {
                int updated = jdbcTemplate.update(
                        "UPDATE notification_delivery_attempt SET status = 'FAILED', updated_at = now() "
                                + "WHERE tenant_id = ? AND event_id = ? AND channel_key = 'whatsapp' "
                                + "AND status IN ('STARTED', 'UNKNOWN', 'SENT')",
                        societyId,
                        eventId);
                if (updated > 0) {
                    queueSmsFallback(societyId, eventId);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported WhatsApp provider status");
        }
    }

    /** Reconciles a Twilio callback and queues SMS in the same transaction as a new WhatsApp failure. */
    @Transactional(timeout = 10)
    void recordTwilioStatus(UUID societyId, UUID eventId, String channel, String status) {
        bindTenant(societyId);
        Optional<Attempt> attempt = latestAttempt(societyId, eventId, channel);
        if (attempt.isEmpty()) {
            return;
        }
        int updated = jdbcTemplate.update("""
                UPDATE notification_delivery_attempt
                SET status = ?, updated_at = now(),
                    delivered_at = CASE WHEN ? = 'DELIVERED' THEN now() END
                WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND attempt_number = ?
                  AND (status IN ('STARTED', 'UNKNOWN') OR (status = 'SENT' AND ? <> 'SENT'))
                """, status, status, societyId, eventId, channel, attempt.get().number(), status);
        if (updated == 1 && NotificationChannel.WHATSAPP.equals(channel) && "FAILED".equals(status)) {
            queueSmsFallback(societyId, eventId);
        }
    }

    private void queueSmsFallback(UUID societyId, UUID eventId) {
        outbox.append(new OutboxEvent(societyId, NotificationFallbackDispatcher.EVENT_TYPE,
                jsonMapper.createObjectNode().put("notificationEventId", eventId.toString())));
    }

    private void bindTenant(UUID societyId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
        jdbcTemplate.execute("SET LOCAL lock_timeout = '3s'");
    }
}
