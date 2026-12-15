package com.societix.platform.notification.internal;

import static com.societix.platform.notification.NotificationChannel.SMS;
import static com.societix.platform.notification.NotificationChannel.WHATSAPP;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "societix.notifications.twilio.enabled", havingValue = "true")
class TwilioStatusWebhookController {

    private final TwilioMessagingGateway gateway;
    private final NotificationDeliveryAttemptStore attempts;
    private final NotificationFallbackDispatcher fallback;

    TwilioStatusWebhookController(TwilioMessagingGateway gateway, NotificationDeliveryAttemptStore attempts,
            NotificationFallbackDispatcher fallback) {
        this.gateway = gateway;
        this.attempts = attempts;
        this.fallback = fallback;
    }

    @PostMapping(path = TwilioMessagingGateway.CALLBACK_PATH + "/{channel}/{societyId}/{eventId}",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Void> receive(
            @PathVariable String channel, @PathVariable UUID societyId, @PathVariable UUID eventId,
            @RequestHeader(name = "X-Twilio-Signature", required = false) String signature,
            @RequestBody MultiValueMap<String, String> form) {
        if (!gateway.acceptsCallbacks() || (!SMS.equals(channel) && !WHATSAPP.equals(channel))
                || !validSignature(gateway.callbackUrl(channel, societyId, eventId), form, signature,
                        gateway.authToken())
                || !gateway.matchesAccount(singleValue(form, "AccountSid"))) {
            return ResponseEntity.status(403).build();
        }

        String messageStatus = singleValue(form, "MessageStatus");
        if (!TwilioMessagingGateway.isMessageSid(singleValue(form, "MessageSid")) || messageStatus == null) {
            return ResponseEntity.badRequest().build();
        }
        String status = switch (messageStatus) {
            case "sent" -> "SENT";
            case "delivered", "read" -> "DELIVERED";
            case "failed", "undelivered", "canceled" -> "FAILED";
            default -> null;
        };
        if (status != null && attempts.recordTwilioStatus(societyId, eventId, channel, status)
                && WHATSAPP.equals(channel)) {
            fallback.fallbackAfterWhatsAppFailure(societyId, eventId);
        }
        return ResponseEntity.ok().build();
    }

    private static String singleValue(MultiValueMap<String, String> form, String key) {
        List<String> values = form.get(key);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    static boolean validSignature(String url, MultiValueMap<String, String> form, String signature, String token) {
        if (signature == null) {
            return false;
        }
        StringBuilder signed = new StringBuilder(url);
        // Twilio's Python SDK signs the sorted set of values for each form field.
        form.keySet().stream().sorted().forEach(key ->
                form.get(key).stream().distinct().sorted().forEach(value -> signed.append(key).append(value)));
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(token.getBytes(UTF_8), "HmacSHA1"));
            return MessageDigest.isEqual(
                    mac.doFinal(signed.toString().getBytes(UTF_8)), Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }
}
