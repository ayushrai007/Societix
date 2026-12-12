package com.societix.platform.notification;

import java.time.Instant;
import java.util.UUID;

/**
 * A resident's first-choice notification channel in one society. {@code defaulted} is true when the
 * resident has not chosen one and the platform default applies; {@code updatedAt} is then null.
 */
public record ChannelPreference(UUID residentId, String channelKey, boolean defaulted, Instant updatedAt) {}
