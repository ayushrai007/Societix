package com.societix.platform.notification.internal;

import static com.societix.platform.notification.NotificationChannel.WHATSAPP;

import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.ResidentContactResolver;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "societix.notifications.twilio.enabled", havingValue = "true")
class TwilioMessagingGateway {

    static final String CALLBACK_PATH = "/webhooks/twilio";
    private static final String WHATSAPP_SANDBOX_SENDER = "+14155238886";
    private static final String SMS_SIMULATION_SENDER = "+15005550006";

    private final ResidentContactResolver contacts;
    private final JsonMapper mapper;
    private final RestClient client;
    private final String accountSid;
    private final String authToken;
    private final String smsFrom;
    private final String whatsappFrom;
    private final String contentSid;
    private final boolean whatsappSandbox;
    private final String publicBaseUrl;
    private final boolean testCredentials;

    TwilioMessagingGateway(
            ResidentContactResolver contacts, JsonMapper mapper, @Qualifier("twilioRestClient") RestClient client,
            @Value("${societix.notifications.twilio.account-sid}") String accountSid,
            @Value("${societix.notifications.twilio.auth-token}") String authToken,
            @Value("${societix.notifications.twilio.sms-from}") String smsFrom,
            @Value("${societix.notifications.twilio.whatsapp-from}") String whatsappFrom,
            @Value("${societix.notifications.twilio.whatsapp-content-sid}") String contentSid,
            @Value("${societix.notifications.twilio.whatsapp-sandbox}") boolean whatsappSandbox,
            @Value("${societix.notifications.twilio.public-base-url}") String publicBaseUrl,
            @Value("${societix.notifications.twilio.test-credentials}") boolean testCredentials) {
        this.contacts = contacts;
        this.mapper = mapper;
        this.accountSid = accountSid;
        this.authToken = authToken;
        this.smsFrom = smsFrom;
        this.whatsappFrom = whatsappFrom;
        this.contentSid = contentSid;
        this.whatsappSandbox = whatsappSandbox;
        this.publicBaseUrl = publicBaseUrl;
        this.testCredentials = testCredentials;
        if (!accountSid.matches("AC[0-9a-fA-F]{32}") || authToken.isBlank()) {
            throw new IllegalStateException("Twilio account SID and auth token are required");
        }
        if (testCredentials && !SMS_SIMULATION_SENDER.equals(smsFrom)) {
            throw new IllegalStateException("Twilio SMS simulation requires sender " + SMS_SIMULATION_SENDER);
        }
        if ((!smsFrom.isEmpty() && !isPhone(smsFrom))
                || (!whatsappFrom.isEmpty() && !isPhone(whatsappFrom))
                || (smsFrom.isEmpty() && whatsappFrom.isEmpty())
                || (testCredentials && !whatsappFrom.isEmpty())
                || (!contentSid.isEmpty() && !contentSid.matches("HX[0-9a-fA-F]{32}"))) {
            throw new IllegalStateException("Invalid Twilio sender or template configuration");
        }
        if (whatsappSandbox && (!WHATSAPP_SANDBOX_SENDER.equals(whatsappFrom) || !contentSid.isEmpty())) {
            throw new IllegalStateException(
                    "Twilio WhatsApp Sandbox requires sender " + WHATSAPP_SANDBOX_SENDER + " and no Content SID");
        }
        if (!whatsappSandbox && !whatsappFrom.isEmpty() && contentSid.isEmpty()) {
            throw new IllegalStateException("Twilio WhatsApp requires an approved template outside the Sandbox");
        }
        if (!testCredentials) {
            URI uri = URI.create(publicBaseUrl);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || !uri.getPath().isEmpty() || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalStateException("Twilio public base URL must be an HTTPS origin without a trailing slash");
            }
        }
        this.client = client;
    }

    void send(String channel, UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        boolean whatsapp = WHATSAPP.equals(channel);
        String from = whatsapp ? whatsappFrom : smsFrom;
        if (from.isEmpty()) {
            throw new NotificationDeliveryException("Twilio sender is not configured for this channel", false);
        }
        String recipient;
        try {
            recipient = contacts.resolveWhatsAppNumber(societyId, residentId);
        } catch (IllegalStateException | IllegalArgumentException exception) {
            throw new NotificationDeliveryException("Resident contact could not be resolved", false);
        }
        if (!isPhone(recipient)) {
            throw new NotificationDeliveryException("Resident contact is missing or invalid", false);
        }

        var form = new LinkedMultiValueMap<String, String>();
        String prefix = whatsapp ? "whatsapp:" : "";
        form.add("From", prefix + from);
        form.add("To", prefix + recipient);
        if (whatsapp && !whatsappSandbox) {
            form.add("ContentSid", contentSid);
            form.add("ContentVariables", mapper.writeValueAsString(Map.of(
                    "1", templateValue(title), "2", templateValue(body))));
        } else {
            form.add("Body", title + "\n" + body);
        }
        if (!testCredentials) {
            // Twilio consumes the retry override before posting to the signed callback URL.
            form.add("StatusCallback", callbackUrl(channel, societyId, eventId) + "#rp=ct,5xx&rc=2");
        }

        try {
            String response = client.post()
                    .uri("/2010-04-01/Accounts/{accountSid}/Messages.json", accountSid)
                    .headers(headers -> headers.setBasicAuth(accountSid, authToken))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(String.class);
            if (response == null || !isMessageSid(mapper.readTree(response).path("sid").asString())) {
                throw unknownOutcome();
            }
        } catch (RestClientResponseException exception) {
            switch (exception.getStatusCode().value()) {
                case 400, 401, 403, 404, 422 ->
                    throw new NotificationDeliveryException("Twilio rejected the message", false);
                case 429 ->
                    throw new NotificationDeliveryException("Twilio rate limited the message", false, true);
                default -> throw unknownOutcome();
            }
        } catch (RestClientException | JacksonException exception) {
            throw unknownOutcome();
        }
    }

    String callbackUrl(String channel, UUID societyId, UUID eventId) {
        return publicBaseUrl + CALLBACK_PATH + "/" + channel + "/" + societyId + "/" + eventId;
    }

    boolean acceptsCallbacks() {
        return !testCredentials;
    }

    boolean matchesAccount(String sid) {
        return accountSid.equals(sid);
    }

    String authToken() {
        return authToken;
    }

    static boolean isMessageSid(String sid) {
        return sid != null && sid.matches("(SM|MM)[0-9a-fA-F]{32}");
    }

    private static String templateValue(String value) {
        return value.replaceAll("(?U)\\s+", " ").strip();
    }

    private static boolean isPhone(String number) {
        return number != null && number.matches("\\+[1-9][0-9]{7,14}");
    }

    private NotificationDeliveryException unknownOutcome() {
        return new NotificationDeliveryException("Twilio delivery outcome is unknown", true);
    }
}
