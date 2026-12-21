package com.societix.platform.outbox;

import java.util.List;

/**
 * Declares the outbox event types a module writes. Each module that writes events provides one bean;
 * {@link EventTypeRegistry} refuses to write or dispatch a type that no module declares.
 */
public interface EventTypeDeclarations {

    List<EventTypeDeclaration> eventTypes();
}
