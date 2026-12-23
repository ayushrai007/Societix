package com.societix.platform.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * SOC-160 unit coverage for channel availability: which channels a resident may choose, and where
 * delivery starts when the preferred provider can no longer send.
 */
class ResidentChannelPreferencesTest {

    @Test
    void routeStartsAtTheGivenChannelAndFollowsTheEscalationOrder() {
        assertThat(NotificationChannel.routeFrom("in-app")).containsExactly("in-app", "whatsapp", "sms");
        assertThat(NotificationChannel.routeFrom("whatsapp")).containsExactly("whatsapp", "sms");
        assertThat(NotificationChannel.routeFrom("sms")).containsExactly("sms");
        assertThatThrownBy(() -> NotificationChannel.routeFrom("pigeon")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyChannelsThatCanSendAreOffered() {
        ResidentChannelPreferences preferences = preferences(true, false, false);

        assertThat(preferences.availableChannels()).containsExactly("in-app");
        assertThat(preferences.supportedChannels()).containsExactlyInAnyOrder("in-app", "whatsapp", "sms");
        assertThat(preferences.isAvailable("sms")).isFalse();
    }

    @Test
    void availablePreferenceIsUsedAsIs() {
        assertThat(preferences(true, true, false).firstAvailableChannel("whatsapp")).isEqualTo("whatsapp");
    }

    @Test
    void unavailablePreferenceMovesToTheNextAvailableChannelOnItsRoute() {
        assertThat(preferences(true, false, true).firstAvailableChannel("whatsapp")).isEqualTo("sms");
    }

    @Test
    void unavailablePreferenceWithNothingLeftOnItsRouteFallsBackToTheFirstAvailableChannel() {
        assertThat(preferences(true, false, false).firstAvailableChannel("whatsapp")).isEqualTo("in-app");
        assertThat(preferences(true, false, false).firstAvailableChannel("sms")).isEqualTo("in-app");
    }

    @Test
    void noChannelAbleToSendIsAnError() {
        assertThatThrownBy(() -> preferences(false, false, false).firstAvailableChannel("in-app"))
                .isInstanceOf(IllegalStateException.class);
    }

    private static ResidentChannelPreferences preferences(boolean inApp, boolean whatsApp, boolean sms) {
        return new ResidentChannelPreferences(
                null,
                null,
                null,
                List.of(channel("in-app", inApp), channel("whatsapp", whatsApp), channel("sms", sms)));
    }

    private static NotificationChannel channel(String key, boolean available) {
        return new NotificationChannel() {
            @Override
            public String channelKey() {
                return key;
            }

            @Override
            public boolean available() {
                return available;
            }

            @Override
            public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {}
        };
    }
}
