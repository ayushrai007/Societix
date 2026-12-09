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

    private final JdbcTemplate jdbcTemplate;

    NotificationDeliveryAttemptStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    Decision begin(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        Optional<String> completed = jdbcTemplate.query(
                        "SELECT status FROM notification_delivery_attempt "
                                + "WHERE tenant_id = ? AND event_id = ? AND status IN ('SENT', 'DELIVERED') LIMIT 1",
                        (result, row) -> result.getString("status"),
                        societyId,
                        eventId)
                .stream()
                .findFirst();
        if (completed.isPresent()) {
            return Decision.COMPLETE;
        }

        int inserted = jdbcTemplate.update(
                "INSERT INTO notification_delivery_attempt (tenant_id, event_id, channel_key, status) "
                        + "VALUES (?, ?, ?, 'STARTED') ON CONFLICT (tenant_id, event_id, channel_key) DO NOTHING",
                societyId,
                eventId,
                channelKey);
        if (inserted == 1) {
            return Decision.START;
        }
        String state = jdbcTemplate.queryForObject(
                "SELECT status FROM notification_delivery_attempt "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ?",
                String.class,
                societyId,
                eventId,
                channelKey);
        if ("STARTED".equals(state) && "in-app".equals(channelKey)) {
            return Decision.START;
        }
        return switch (state) {
            case "FAILED" -> Decision.SKIP_FAILED;
            case "SENT", "DELIVERED" -> Decision.COMPLETE;
            default -> Decision.OUTCOME_UNKNOWN;
        };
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

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markSent(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'SENT', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markFailed(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'FAILED', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markUnknown(UUID societyId, UUID eventId, String channelKey) {
        bindTenant(societyId);
        jdbcTemplate.update(
                "UPDATE notification_delivery_attempt SET status = 'UNKNOWN', updated_at = now() "
                        + "WHERE tenant_id = ? AND event_id = ? AND channel_key = ? AND status = 'STARTED'",
                societyId,
                eventId,
                channelKey);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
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
                            + "AND channel_key = 'whatsapp' AND status <> 'FAILED'",
                    societyId,
                    eventId);
            case "failed" -> jdbcTemplate.update(
                    "UPDATE notification_delivery_attempt SET status = 'FAILED', updated_at = now() "
                            + "WHERE tenant_id = ? AND event_id = ? AND channel_key = 'whatsapp' "
                            + "AND status NOT IN ('DELIVERED', 'FAILED')",
                    societyId,
                    eventId);
            default -> throw new IllegalArgumentException("Unsupported WhatsApp provider status");
        }
    }

    private void bindTenant(UUID societyId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
    }
}
