package com.societix.gate.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class GateEventTypes implements EventTypeDeclarations {
    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(EventTypeDeclaration.consumed("gate.visit.logged", 1, "gate", "gate.visit.notify-resident"));
    }
}
