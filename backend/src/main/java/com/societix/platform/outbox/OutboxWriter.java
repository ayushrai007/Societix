package com.societix.platform.outbox;

import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Writes domain events to PostgreSQL in the caller's business transaction. */
@Component
public class OutboxWriter {

    private final JdbcTemplate jdbcTemplate;
    private final EventTypeRegistry eventTypes;

    public OutboxWriter(JdbcTemplate jdbcTemplate, EventTypeRegistry eventTypes) {
        this.jdbcTemplate = jdbcTemplate;
        this.eventTypes = eventTypes;
    }

    /**
     * Appends an event using the active transaction and returns its generated identifier.
     * Requiring an existing transaction prevents accidental out-of-band event writes. An event type
     * that no module has registered is refused, so no event is written without a consumer or an
     * explicit audit-only marker.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(OutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        eventTypes.require(event.eventType());
        UUID eventId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO outbox (id, tenant_id, event_type, payload, next_attempt_at)
                VALUES (?, ?, ?, ?::jsonb, COALESCE(?, now()))
                """,
                eventId,
                event.societyId(),
                event.eventType(),
                event.payload().toString(),
                event.notBefore() == null ? null : java.sql.Timestamp.from(event.notBefore()));
        return eventId;
    }
}
