package com.societix.platform.notification;

import java.time.Instant;
import java.util.UUID;

/**
 * A resident's first-choice notification channel in one society. {@code defaulted} is true when the
 * resident has not chosen one and the platform default applies; {@code updatedAt} is then null.
 * {@code available} is false when the chosen channel's provider can no longer send; delivery then
 * starts at the next available channel (see {@link ResidentChannelPreferences#firstAvailableChannel}).
 */
public record ChannelPreference(
        UUID residentId, String channelKey, boolean defaulted, Instant updatedAt, boolean available) {}
