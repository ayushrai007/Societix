package com.societix.platform.notification.internal;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Durable, tenant-scoped channel attempts keyed by the outbox event. */
@Component
class NotificationDeliveryAttemptStore {

    enum Decision {
        START,
        SKIP_FAILED,
        COMPLETE,
        OUTCOME_UNKNOWN
    }

    private static final int MAX_ATTEMPTS = 3;

    private record Attempt(int number, String status) {}

    private final JdbcTemplate jdbcTemplate;

    NotificationDeliveryAttemptStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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
        if ("RETRYABLE".equals(latest.status()) && latest.number() < MAX_ATTEMPTS) {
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

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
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
            case "failed" -> jdbcTemplate.update(
                    "UPDATE notification_delivery_attempt SET status = 'FAILED', updated_at = now() "
                            + "WHERE tenant_id = ? AND event_id = ? AND channel_key = 'whatsapp' "
                            + "AND status IN ('STARTED', 'UNKNOWN', 'SENT')",
                    societyId,
                    eventId);
            default -> throw new IllegalArgumentException("Unsupported WhatsApp provider status");
        }
    }

    /** Returns true if a failed callback can resume fallback, including after a callback retry. */
    @Transactional(timeout = 10)
    boolean recordTwilioStatus(UUID societyId, UUID eventId, String channel, String status) {
        bindTenant(societyId);
        Optional<Attempt> attempt = latestAttempt(societyId, eventId, channel);
        if (attempt.isEmpty()) {
            return false;
        }
        jdbcTemplate.update("""
                UPDATE notification_delivery_attempt
                SET status = ?, updated_at = now(),
                    delivered_at = CASE WHEN ? = 'DELIVERED' THEN now() END
                WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND attempt_number = ?
                  AND (status IN ('STARTED', 'UNKNOWN') OR (status = 'SENT' AND ? <> 'SENT'))
                """, status, status, societyId, eventId, channel, attempt.get().number(), status);
        return "FAILED".equals(status)
                && latestAttempt(societyId, eventId, channel).filter(row -> "FAILED".equals(row.status())).isPresent();
    }

    private void bindTenant(UUID societyId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
        jdbcTemplate.execute("SET LOCAL lock_timeout = '3s'");
    }
}
