package com.societix.platform.notification.api;

import com.societix.platform.notification.ChannelPreference;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * The resident's preferred channel. {@code isDefault} is true when the resident has not chosen and
 * the platform default applies.
 */
public record NotificationPreferenceResponse(
        String channel, boolean isDefault, Instant updatedAt, List<String> availableChannels) {

    static NotificationPreferenceResponse from(ChannelPreference preference, Set<String> supported) {
        return new NotificationPreferenceResponse(
                preference.channelKey(),
                preference.defaulted(),
                preference.updatedAt(),
                supported.stream().sorted().toList());
    }
}
