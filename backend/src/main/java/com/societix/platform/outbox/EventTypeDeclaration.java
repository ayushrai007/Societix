package com.societix.platform.outbox;

import java.util.List;
import java.util.Objects;

/**
 * One outbox event type: its contract version, the module that writes it, and how it is delivered.
 *
 * @param eventType the stable type written to {@code outbox.event_type}
 * @param schemaVersion the payload contract version; bump it when a field changes meaning
 * @param ownerModule the module that writes the event and owns its contract
 * @param delivery how the processor treats the event
 * @param consumers the handler keys that consume it; empty unless {@code delivery} is {@link Delivery#CONSUMED}
 */
public record EventTypeDeclaration(
        String eventType, int schemaVersion, String ownerModule, Delivery delivery, List<String> consumers) {

    /** How the outbox processor treats an event type. */
    public enum Delivery {
        /** At least one handler consumes the event; a failing handler retries and then parks it. */
        CONSUMED,
        /** Kept in the outbox as a record only; the processor acknowledges it without a handler. */
        AUDIT_ONLY,
        /**
         * A consumer is required but not built yet. The event retries and is then parked, so it can be
         * replayed once the handler exists. Use this when acknowledging the event would lose work.
         */
        AWAITING_CONSUMER
    }

    public EventTypeDeclaration {
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(ownerModule, "ownerModule must not be null");
        Objects.requireNonNull(delivery, "delivery must not be null");
        consumers = List.copyOf(Objects.requireNonNull(consumers, "consumers must not be null"));
        if (eventType.isBlank() || ownerModule.isBlank()) {
            throw new IllegalArgumentException("eventType and ownerModule must not be blank");
        }
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be at least 1");
        }
        if ((delivery == Delivery.CONSUMED) == consumers.isEmpty()) {
            throw new IllegalArgumentException(
                    "Event type " + eventType + " must list consumers if and only if it is CONSUMED");
        }
    }

    public static EventTypeDeclaration consumed(
            String eventType, int schemaVersion, String ownerModule, String... handlerKeys) {
        return new EventTypeDeclaration(eventType, schemaVersion, ownerModule, Delivery.CONSUMED, List.of(handlerKeys));
    }

    public static EventTypeDeclaration auditOnly(String eventType, int schemaVersion, String ownerModule) {
        return new EventTypeDeclaration(eventType, schemaVersion, ownerModule, Delivery.AUDIT_ONLY, List.of());
    }

    public static EventTypeDeclaration awaitingConsumer(String eventType, int schemaVersion, String ownerModule) {
        return new EventTypeDeclaration(
                eventType, schemaVersion, ownerModule, Delivery.AWAITING_CONSUMER, List.of());
    }
}
