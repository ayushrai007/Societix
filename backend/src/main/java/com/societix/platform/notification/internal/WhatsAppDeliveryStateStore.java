package com.societix.platform.notification.internal;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores provider submission state independently of the outbox dispatch transaction. In
 * particular, SUBMITTING is committed before the HTTP call and remains visible if that call times
 * out after the provider accepted the message.
 */
@Component
class WhatsAppDeliveryStateStore {

    enum SubmissionDecision {
        SEND,
        WAIT_FOR_PROVIDER_STATUS,
        ALREADY_RESOLVED
    }

    private final JdbcTemplate jdbcTemplate;
    private final NotificationDeliveryAttemptStore notificationAttempts;

    WhatsAppDeliveryStateStore(JdbcTemplate jdbcTemplate, NotificationDeliveryAttemptStore notificationAttempts) {
        this.jdbcTemplate = jdbcTemplate;
        this.notificationAttempts = notificationAttempts;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    Optional<WhatsAppDeliveryState> findState(UUID societyId, UUID eventId) {
        bindTenant(societyId);
        return jdbcTemplate.query(
                        "SELECT state FROM whatsapp_delivery_attempt WHERE tenant_id = ? AND event_id = ?",
                        (resultSet, rowNumber) -> WhatsAppDeliveryState.valueOf(resultSet.getString("state")),
                        societyId,
                        eventId)
                .stream()
                .findFirst();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    SubmissionDecision beginSubmission(UUID societyId, UUID eventId) {
        bindTenant(societyId);
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO whatsapp_delivery_attempt (tenant_id, event_id, state)
                VALUES (?, ?, 'SUBMITTING')
                ON CONFLICT (tenant_id, event_id) DO NOTHING
                """,
                societyId,
                eventId);
        if (inserted == 1) {
            return SubmissionDecision.SEND;
        }

        int reclaimed = jdbcTemplate.update(
                """
                UPDATE whatsapp_delivery_attempt
                SET state = 'SUBMITTING', updated_at = now()
                WHERE tenant_id = ? AND event_id = ? AND state = 'RETRYABLE'
                """,
                societyId,
                eventId);
        if (reclaimed == 1) {
            return SubmissionDecision.SEND;
        }

        String state = jdbcTemplate.queryForObject(
                "SELECT state FROM whatsapp_delivery_attempt WHERE tenant_id = ? AND event_id = ?",
                String.class,
                societyId,
                eventId);
        WhatsAppDeliveryState deliveryState = WhatsAppDeliveryState.valueOf(state);
        return deliveryState.isResolved()
                ? SubmissionDecision.ALREADY_RESOLVED
                : SubmissionDecision.WAIT_FOR_PROVIDER_STATUS;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markAccepted(UUID societyId, UUID eventId, String providerMessageId) {
        bindTenant(societyId);
        jdbcTemplate.update(
                """
                UPDATE whatsapp_delivery_attempt
                SET state = CASE WHEN state = 'SUBMITTING' THEN 'ACCEPTED' ELSE state END,
                    provider_message_id = COALESCE(provider_message_id, ?),
                    updated_at = now()
                WHERE tenant_id = ? AND event_id = ?
                """,
                providerMessageId,
                societyId,
                eventId);
    }

    /** A provider 4xx response is an explicit rejection, so retrying cannot duplicate an accepted send. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markRetryable(UUID societyId, UUID eventId) {
        bindTenant(societyId);
        jdbcTemplate.update(
                """
                UPDATE whatsapp_delivery_attempt
                SET state = 'RETRYABLE', updated_at = now()
                WHERE tenant_id = ? AND event_id = ? AND state = 'SUBMITTING'
                """,
                societyId,
                eventId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void recordProviderStatus(UUID societyId, UUID eventId, String providerMessageId, String providerStatus) {
        bindTenant(societyId);
        WhatsAppDeliveryState newState = switch (providerStatus) {
            case "sent" -> WhatsAppDeliveryState.SENT;
            case "delivered" -> WhatsAppDeliveryState.DELIVERED;
            case "read" -> WhatsAppDeliveryState.READ;
            case "failed" -> WhatsAppDeliveryState.FAILED;
            default -> throw new IllegalArgumentException("Unsupported WhatsApp provider status");
        };
        jdbcTemplate.update(
                """
                UPDATE whatsapp_delivery_attempt
                SET state = CASE
                        WHEN state = 'FAILED' OR state = 'READ' THEN state
                        WHEN state = 'DELIVERED' AND ? IN ('SENT', 'ACCEPTED') THEN state
                        WHEN state = 'SENT' AND ? = 'ACCEPTED' THEN state
                        WHEN ? = 'FAILED' THEN 'FAILED'
                        ELSE ?
                    END,
                    provider_message_id = COALESCE(provider_message_id, ?),
                    updated_at = now()
                WHERE tenant_id = ? AND event_id = ?
                """,
                newState.name(),
                newState.name(),
                newState.name(),
                newState.name(),
                providerMessageId,
                societyId,
                eventId);
        notificationAttempts.recordWhatsAppStatus(societyId, eventId, providerStatus);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    WhatsAppDeliveryState state(UUID societyId, UUID eventId) {
        bindTenant(societyId);
        return WhatsAppDeliveryState.valueOf(jdbcTemplate.queryForObject(
                "SELECT state FROM whatsapp_delivery_attempt WHERE tenant_id = ? AND event_id = ?",
                String.class,
                societyId,
                eventId));
    }

    private void bindTenant(UUID societyId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
    }
}
