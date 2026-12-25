package com.societix.platform.identity.api;

import java.util.UUID;

public record PhoneRevealResponse(UUID membershipId, String phoneNumber) {}
