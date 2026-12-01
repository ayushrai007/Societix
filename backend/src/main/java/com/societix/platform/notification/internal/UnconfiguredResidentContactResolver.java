package com.societix.platform.notification.internal;

import com.societix.platform.notification.ResidentContactResolver;
import java.util.UUID;

/** Fails closed if no tenant-scoped resident contact resolver is registered. */
class UnconfiguredResidentContactResolver implements ResidentContactResolver {

    @Override
    public String resolveWhatsAppNumber(UUID societyId, UUID residentId) {
        throw new IllegalStateException("Resident WhatsApp contact lookup is not configured");
    }
}
