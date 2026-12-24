package com.societix.platform.notification.api;

import com.societix.platform.notification.ChannelPreference;
import java.time.Instant;
import java.util.List;

/**
 * The resident's preferred channel. {@code isDefault} is true when the resident has not chosen and the
 * platform default applies. {@code channelAvailable} is false when the chosen channel's provider can no
 * longer send; notices then start at the next available channel. {@code availableChannels} lists the
 * channels that can be chosen now.
 */
public record NotificationPreferenceResponse(
        String channel,
        boolean isDefault,
        boolean channelAvailable,
        Instant updatedAt,
        List<String> availableChannels) {

    static NotificationPreferenceResponse from(ChannelPreference preference, List<String> available) {
        return new NotificationPreferenceResponse(
                preference.channelKey(), preference.defaulted(), preference.available(), preference.updatedAt(), available);
    }
}
