package com.societix.platform.identity.api;

import java.util.UUID;

/**
 * The society the person selected (SOC-15). Their Firebase claims are rewritten for it in the
 * background; the client force-refreshes its ID token once {@code GET /onboarding/status} shows the
 * sync done, and only then calls that society's APIs.
 */
public record SelectedSocietyResponse(UUID societyId, UUID membershipId, long authorizationVersion, boolean tokenRefreshRequired) {}
