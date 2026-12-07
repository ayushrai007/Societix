package com.societix.platform.notification;

import java.util.UUID;

/**
 * Resolves a resident's WhatsApp destination from the tenant-scoped membership and identity model.
 *
 * <p>{@code residentId} is the SOC-11 identity ID (JWT {@code userId}), not the society membership
 * row ID. Implementations must query within the active tenant-scoped transaction and return an E.164
 * phone number. The outbox event intentionally carries only an identity ID, never phone data.
 */
public interface ResidentContactResolver {

    String resolveWhatsAppNumber(UUID societyId, UUID residentId);
}
