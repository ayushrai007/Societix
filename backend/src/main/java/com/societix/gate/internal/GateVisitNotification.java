package com.societix.gate.internal;

import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class GateVisitNotification implements OutboxEventHandler {
    static final String EVENT_TYPE = "gate.visit.logged";
    private final NotificationService notifications;

    public GateVisitNotification(NotificationService notifications) {
        this.notifications = notifications;
    }

    @Override
    public String eventType() {
        return EVENT_TYPE;
    }

    @Override
    public String handlerKey() {
        return "gate.visit.notify-resident";
    }

    @Override
    public void handle(OutboxMessage message) {
        if (message.payload().path("firstCheckIn").asBoolean()) {
            UUID resident = UUID.fromString(message.payload().path("residentId").asText());
            notifications.notifyResident(new NotificationRequest(message.societyId(), resident,
                    NotificationChannel.IN_APP, "Visitor waiting",
                    "A visitor has checked in. Open Gate Visits to approve or deny."));
        }
    }
}
