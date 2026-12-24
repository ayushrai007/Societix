package com.societix.platform.identity.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

/** Outbox event types written by the identity module. */
@Component
class IdentityEventTypes implements EventTypeDeclarations {

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(EventTypeDeclaration.consumed(
                MembershipService.CLAIMS_SYNC_EVENT, 1, "platform.identity", FirebaseClaimsSyncHandler.HANDLER_KEY));
    }
}
