package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

/** Outbox event types written by the notification module. */
@Component
class NotificationEventTypes implements EventTypeDeclarations {

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(
                EventTypeDeclaration.consumed(
                        NotificationService.EVENT_TYPE, 1, "platform.notification", NotificationRequestedHandler.HANDLER_KEY),
                EventTypeDeclaration.consumed(
                        NotificationFallbackDispatcher.EVENT_TYPE, 1, "platform.notification", NotificationFallbackDispatcher.HANDLER_KEY));
    }
}
