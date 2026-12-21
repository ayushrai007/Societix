package com.societix.platform.outbox;

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Every outbox event type the application may write, collected from each module's declarations (PLT-08). */
@Component
public class EventTypeRegistry {

    private final Map<String, EventTypeDeclaration> byType;

    public EventTypeRegistry(List<EventTypeDeclarations> declarations) {
        this.byType = index(declarations.stream().flatMap(module -> module.eventTypes().stream()).toList());
    }

    public static EventTypeRegistry of(EventTypeDeclarations... declarations) {
        return new EventTypeRegistry(List.of(declarations));
    }

    public Optional<EventTypeDeclaration> find(String eventType) {
        return Optional.ofNullable(byType.get(eventType));
    }

    /** Returns the declaration, or throws so that an unregistered type is never written or dispatched. */
    public EventTypeDeclaration require(String eventType) {
        EventTypeDeclaration declaration = byType.get(eventType);
        if (declaration == null) {
            throw new IllegalArgumentException(
                    "Outbox event type " + eventType + " is not registered; declare it in its module's "
                            + "EventTypeDeclarations and in docs/api/events.md");
        }
        return declaration;
    }

    /** All declarations, sorted by event type. */
    public List<EventTypeDeclaration> all() {
        return byType.values().stream().sorted(Comparator.comparing(EventTypeDeclaration::eventType)).toList();
    }

    private static Map<String, EventTypeDeclaration> index(Collection<EventTypeDeclaration> declarations) {
        Map<String, EventTypeDeclaration> indexed = new LinkedHashMap<>();
        for (EventTypeDeclaration declaration : declarations) {
            if (indexed.putIfAbsent(declaration.eventType(), declaration) != null) {
                throw new IllegalStateException("Outbox event type " + declaration.eventType() + " is declared twice");
            }
        }
        return Map.copyOf(indexed);
    }
}
