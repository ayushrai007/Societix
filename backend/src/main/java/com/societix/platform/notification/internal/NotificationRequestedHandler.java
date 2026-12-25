package com.societix.platform.notification.internal;

import com.societix.platform.notification.DeepLink;
import com.societix.platform.notification.MessageClass;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxDeferral;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/** Converts an outbox request into channel deliveries. */
@Component
public class NotificationRequestedHandler implements OutboxEventHandler {

    static final String HANDLER_KEY = "platform-notification-requested-v1";
    private final Map<String, NotificationChannel> channelsByKey;
    private final NotificationDeliveryAttemptStore attempts;
    private final QuietHours quietHours;

    @Autowired
    NotificationRequestedHandler(
            List<NotificationChannel> channels, NotificationDeliveryAttemptStore attempts, QuietHours quietHours) {
        this.channelsByKey = channels.stream().collect(Collectors.toUnmodifiableMap(
                NotificationChannel::channelKey, Function.identity()));
        this.attempts = attempts;
        this.quietHours = quietHours;
    }

    /** Without quiet hours: every send goes at once. */
    NotificationRequestedHandler(List<NotificationChannel> channels, NotificationDeliveryAttemptStore attempts) {
        this(channels, attempts, null);
    }

    @Override
    public String eventType() {
        return NotificationService.EVENT_TYPE;
    }

    @Override
    public String handlerKey() {
        return HANDLER_KEY;
    }

    @Override
    public void handle(OutboxMessage message) {
        String channelKey = message.payload().required("channelKey").stringValue();
        dispatchStartingAt(message, channelKey, true);
    }

    /** The SMS fallback after a failed WhatsApp callback; the caller has already applied quiet hours. */
    void fallbackAfterWhatsAppFailure(OutboxMessage message) {
        dispatchStartingAt(message, NotificationChannel.SMS, false);
    }

    private void dispatchStartingAt(OutboxMessage message, String channelKey, boolean fromOutbox) {
        // A fallback held over quiet hours is a new outbox event, but it delivers the original notification:
        // its attempts and the provider's dedupe key use the original event, so a late callback's immediate
        // fallback and the deferred one claim the same SMS attempt and only one is ever sent.
        UUID notificationId = message.payload().hasNonNull("fallbackOf")
                ? UUID.fromString(message.payload().required("fallbackOf").stringValue())
                : message.id();
        UUID residentId = UUID.fromString(message.payload().required("residentId").stringValue());
        String title = message.payload().required("title").stringValue();
        String body = message.payload().required("body").stringValue();
        String summary = message.payload().has("summary") ? message.payload().get("summary").stringValue() : null;
        DeepLink link = message.payload().hasNonNull("resourceType")
                ? new DeepLink(
                        message.payload().required("resourceType").stringValue(),
                        UUID.fromString(message.payload().required("resourceId").stringValue()))
                : null;
        if (!NotificationChannel.ESCALATION_ORDER.contains(channelKey) || !channelsByKey.containsKey(channelKey)) {
            throw new IllegalArgumentException("Unknown notification channel in outbox event");
        }

        MessageClass messageClass = message.payload().hasNonNull("messageClass")
                ? MessageClass.valueOf(message.payload().required("messageClass").stringValue())
                : MessageClass.TRANSACTIONAL;
        List<String> route = NotificationChannel.routeFrom(channelKey);
        for (String nextChannel : route) {
            if (quietHours != null && fromOutbox) {
                // Checked again at dispatch: a retry or an escalation must not message a resident at night.
                Optional<Instant> holdUntil = quietHours.holdUntil(message.societyId(), messageClass, nextChannel);
                if (holdUntil.isPresent()) {
                    throw new OutboxDeferral(holdUntil.get());
                }
            }
            NotificationDeliveryAttemptStore.Decision decision =
                    attempts.begin(message.societyId(), notificationId, nextChannel);
            if (decision == NotificationDeliveryAttemptStore.Decision.COMPLETE) {
                return;
            }
            if (decision == NotificationDeliveryAttemptStore.Decision.SKIP_FAILED) {
                continue;
            }
            if (decision == NotificationDeliveryAttemptStore.Decision.OUTCOME_UNKNOWN) {
                throw new NotificationDeliveryException(
                        "Notification delivery outcome is unknown; duplicate send suppressed", true);
            }

            try {
                // In-app shows the full text; other channels get the short summary when the producer gave one.
                String channelBody = summary == null || NotificationChannel.IN_APP.equals(nextChannel) ? body : summary;
                NotificationChannel channel = channelsByKey.get(nextChannel);
                if (link == null) {
                    channel.send(message.societyId(), residentId, title, channelBody, notificationId);
                } else {
                    channel.send(message.societyId(), residentId, title, channelBody, notificationId, link);
                }
            } catch (NotificationDeliveryException failure) {
                if (failure.outcomeUnknown()) {
                    attempts.markUnknown(message.societyId(), notificationId, nextChannel);
                    throw failure;
                }
                if (failure.retryable()) {
                    attempts.markRetryable(message.societyId(), notificationId, nextChannel);
                } else {
                    attempts.markFailed(message.societyId(), notificationId, nextChannel);
                }
                continue;
            } catch (DataAccessException failure) {
                if (NotificationChannel.IN_APP.equals(nextChannel)) {
                    // The real adapter has already rolled back its savepoint.
                    attempts.markRetryable(message.societyId(), notificationId, nextChannel);
                    continue;
                }
                attempts.markUnknown(message.societyId(), notificationId, nextChannel);
                throw new NotificationDeliveryException("Notification delivery outcome is unknown", true);
            } catch (RuntimeException failure) {
                attempts.markUnknown(message.societyId(), notificationId, nextChannel);
                throw new IllegalStateException(
                        "Notification delivery outcome is unknown; duplicate send suppressed");
            }
            if (NotificationChannel.IN_APP.equals(nextChannel)) {
                attempts.markDelivered(message.societyId(), notificationId, nextChannel);
            } else {
                attempts.markSent(message.societyId(), notificationId, nextChannel);
            }
            return;
        }
        throw new NotificationDeliveryException("All notification channels failed", false);
    }
}
