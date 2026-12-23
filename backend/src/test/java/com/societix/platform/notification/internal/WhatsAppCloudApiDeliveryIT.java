package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.outbox.EventTypeRegistry;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.outbox.internal.OutboxFailureRecorder;
import com.societix.platform.notification.ResidentContactResolver;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.net.SocketTimeoutException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Verifies the provider-accepted/response-lost boundary using persistent PostgreSQL state and RLS. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(20)
class WhatsAppCloudApiDeliveryIT {

    private final SocietyOnboardingService onboarding;
    private final WhatsAppDeliveryStateStore stateStore;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

    @Autowired private InAppNotificationChannel inApp;
    @Autowired private SmsNotificationChannel sms;
    @Autowired private NotificationDeliveryAttemptStore attempts;
    @Autowired private OutboxWriter outbox;
    @Autowired private OutboxFailureRecorder failureRecorder;
    @Autowired private ResidentContactResolver contacts;
    @Autowired private PhoneNumberProtector phoneNumberProtector;

    @Autowired
    WhatsAppCloudApiDeliveryIT(
            SocietyOnboardingService onboarding,
            WhatsAppDeliveryStateStore stateStore,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.onboarding = onboarding;
        this.stateStore = stateStore;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Test
    void acceptedPostWithLostResponseIsNotSentAgainAndCallbackResolvesIt() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "WhatsApp ambiguous delivery " + UUID.randomUUID(), "5 Notification Road, Pune", "MH"));
        UUID residentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        AtomicInteger providerAcceptedRequests = new AtomicInteger();
        RestClient.Builder restClientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restClientBuilder).build();
        server.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andExpect(method(HttpMethod.POST))
                // Matching the request models Meta accepting it before the response is lost.
                .andExpect(request -> providerAcceptedRequests.incrementAndGet())
                .andRespond(withException(new SocketTimeoutException("response timed out after acceptance")));

        WhatsAppCloudApiGateway gateway = new WhatsAppCloudApiGateway(
                (requestedSociety, requestedResident) -> {
                    assertThat(requestedSociety).isEqualTo(society.getId());
                    assertThat(requestedResident).isEqualTo(residentId);
                    return "+919876543210";
                },
                stateStore,
                jsonMapper,
                restClientBuilder.build(),
                "v27.0",
                "123456789",
                "test-token",
                "societix_notice",
                "en_US");

        RuntimeException firstFailure = attemptInTenant(society.getId(), () ->
                gateway.send(society.getId(), residentId, "Title", "Body", eventId));
        assertThat(firstFailure).isInstanceOf(NotificationDeliveryException.class)
                .hasMessage("WhatsApp Cloud API delivery outcome is unknown");
        assertThat(stateInTenant(society.getId(), eventId)).isEqualTo(WhatsAppDeliveryState.SUBMITTING);

        RuntimeException retryFailure = attemptInTenant(society.getId(), () ->
                gateway.send(society.getId(), residentId, "Title", "Body", eventId));
        assertThat(retryFailure).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate send suppressed");
        assertThat(providerAcceptedRequests).hasValue(1);

        stateStore.recordProviderStatus(society.getId(), eventId, "wamid.accepted-123", "delivered");
        assertThat(stateInTenant(society.getId(), eventId)).isEqualTo(WhatsAppDeliveryState.DELIVERED);
        assertThat(attemptInTenant(society.getId(), () ->
                        gateway.send(society.getId(), residentId, "Title", "Body", eventId)))
                .isNull();
        assertThat(providerAcceptedRequests).hasValue(1);
        server.verify();
    }

    @Test
    void deliveryStateIsIsolatedByTenantForReadsAndWrites() {
        Society societyA = onboarding.onboard(new CreateSocietyRequest(
                "WhatsApp state tenant A " + UUID.randomUUID(), "5 Notification Road, Pune", "MH"));
        Society societyB = onboarding.onboard(new CreateSocietyRequest(
                "WhatsApp state tenant B " + UUID.randomUUID(), "6 Notification Road, Pune", "MH"));
        UUID eventId = UUID.randomUUID();

        WhatsAppDeliveryStateStore.SubmissionDecision initialDecision = transactions.execute(status -> {
                    bindTenant(societyA.getId());
                    return stateStore.beginSubmission(societyA.getId(), eventId);
                });
        assertThat(initialDecision).isEqualTo(WhatsAppDeliveryStateStore.SubmissionDecision.SEND);
        Integer visibleToTenantB = transactions.execute(status -> {
                    bindTenant(societyB.getId());
                    return jdbcTemplate.queryForObject(
                            "select count(*) from whatsapp_delivery_attempt where event_id = ?",
                            Integer.class,
                            eventId);
                });
        assertThat(visibleToTenantB).isZero();
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                    bindTenant(societyB.getId());
                    jdbcTemplate.update(
                            "insert into whatsapp_delivery_attempt (tenant_id, event_id, state) values (?, ?, 'SUBMITTING')",
                            societyA.getId(),
                            UUID.randomUUID());
                }))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));
    }

    @Test
    void inboxConstraintFailureRollsBackToSavepointAndSendsWhatsAppOnce() {
        UUID tenant = testTenant("Inbox savepoint");
        UUID event = enqueue(tenant, "in-app", "");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer provider = MockRestServiceServer.bindTo(builder).build();
        provider.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andRespond(withSuccess("{\"messages\":[{\"id\":\"wamid.fallback\"}]}", MediaType.APPLICATION_JSON));

        OutboxEventProcessor processor = processorFor(builder.build());
        assertThat(process(tenant, event, processor)).isTrue();
        assertThat(process(tenant, event, processor)).isFalse();
        assertThat(states(tenant, event)).containsExactly("in-app:RETRYABLE", "whatsapp:SENT");
        Integer inboxRows = transactions.execute(status -> {
            bindTenant(tenant);
            return jdbcTemplate.queryForObject("SELECT count(*) FROM resident_notification WHERE event_id = ?",
                    Integer.class, event);
        });
        assertThat(inboxRows).isZero();
        provider.verify();
    }

    @Test
    void rateLimitRetriesAfterFallbackFailsAndReceiptsPreserveFirstDeliveryTime() {
        UUID tenant = testTenant("WhatsApp retry");
        UUID event = enqueue(tenant, "whatsapp", "Notice");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer provider = MockRestServiceServer.bindTo(builder).build();
        provider.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        provider.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andRespond(withSuccess("{\"messages\":[{\"id\":\"wamid.retry\"}]}", MediaType.APPLICATION_JSON));

        OutboxEventProcessor processor = processorFor(builder.build());
        assertThatThrownBy(() -> process(tenant, event, processor))
                .isInstanceOf(NotificationDeliveryException.class).hasMessage("All notification channels failed");
        assertThat(states(tenant, event)).containsExactly("sms:FAILED", "whatsapp:RETRYABLE");
        assertThat(process(tenant, event, processor)).isTrue();
        assertThat(process(tenant, event, processor)).isFalse();

        stateStore.recordProviderStatus(tenant, event, "wamid.retry", "delivered");
        OffsetDateTime firstDelivered = deliveredAt(tenant, event);
        assertThat(firstDelivered).isNotNull();
        stateStore.recordProviderStatus(tenant, event, "wamid.retry", "delivered");
        stateStore.recordProviderStatus(tenant, event, "wamid.retry", "read");
        assertThat(deliveredAt(tenant, event)).isEqualTo(firstDelivered);
        assertThat(states(tenant, event)).containsExactly("sms:FAILED", "whatsapp:RETRYABLE", "whatsapp:DELIVERED");
        provider.verify();
    }

    @Test
    void twilioFailureRetriesRateLimitedSmsAndIgnoresDuplicateAndForeignCallbacks() throws Exception {
        UUID tenant = testTenant("Twilio callback tenant");
        UUID other = testTenant("Unrelated callback tenant");
        UUID event = enqueue(tenant, "whatsapp", "Notice");
        var builder = RestClient.builder().baseUrl("https://api.twilio.com");
        var provider = MockRestServiceServer.bindTo(builder).build();
        String account = "AC" + "0".repeat(32);
        String endpoint = "https://api.twilio.com/2010-04-01/Accounts/" + account + "/Messages.json";
        provider.expect(requestTo(endpoint))
                .andRespond(withSuccess("{\"sid\":\"SM" + "1".repeat(32) + "\"}", MediaType.APPLICATION_JSON));
        String smsCallback = "https://example.com/webhooks/twilio/sms/" + tenant + "/" + event
                + "#rp=ct,5xx&rc=2";
        provider.expect(requestTo(endpoint)).andExpect(content().formDataContains(
                        Map.of("StatusCallback", smsCallback)))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        provider.expect(requestTo(endpoint)).andExpect(content().formDataContains(
                        Map.of("StatusCallback", smsCallback)))
                .andRespond(withSuccess("{\"sid\":\"SM" + "2".repeat(32) + "\"}", MediaType.APPLICATION_JSON));
        var gateway = new TwilioMessagingGateway((society, resident) -> "+919876543210", jsonMapper,
                builder.build(), account, "test-token", "+15005550006", "+14155238886", "HX" + "0".repeat(32),
                false, "https://example.com", false);
        var config = new TwilioMessagingConfiguration();
        var handler = new NotificationRequestedHandler(List.of(inApp,
                new WhatsAppNotificationChannel(config.twilioWhatsAppGateway(gateway, false)),
                new SmsNotificationChannel(config.twilioSmsGateway(gateway))), attempts);
        var dispatcher = new NotificationFallbackDispatcher(jdbcTemplate, jsonMapper, handler);
        var processor = new OutboxEventProcessor(jdbcTemplate, jsonMapper, EventTypeRegistry.of(new NotificationEventTypes()), List.of(handler, dispatcher));
        var webhook = new TwilioStatusWebhookController(gateway, attempts);

        assertThat(process(tenant, event, processor)).isTrue();
        sendTwilioFailure(webhook, gateway, account, other, event);
        assertThat(fallbackIds(other)).isEmpty();
        assertThat(states(tenant, event)).containsExactly("whatsapp:SENT");

        transactions.executeWithoutResult(status -> {
            attempts.recordTwilioStatus(tenant, event, "whatsapp", "FAILED");
            status.setRollbackOnly();
        });
        assertThat(states(tenant, event)).containsExactly("whatsapp:SENT");
        assertThat(fallbackIds(tenant)).isEmpty();

        sendTwilioFailure(webhook, gateway, account, tenant, event);
        sendTwilioFailure(webhook, gateway, account, tenant, event);
        assertThat(fallbackIds(tenant)).hasSize(1);
        assertThat(states(tenant, event)).containsExactly("whatsapp:FAILED");
        UUID fallback = fallbackIds(tenant).getFirst();
        assertThatThrownBy(() -> process(tenant, fallback, processor))
                .isInstanceOf(NotificationDeliveryException.class);
        failureRecorder.recordFailure(tenant, fallback);
        assertThat(states(tenant, event)).containsExactly("sms:RETRYABLE", "whatsapp:FAILED");
        assertThat(inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "SELECT attempts = 1 AND next_attempt_at > created_at FROM outbox WHERE id = ?",
                Boolean.class, fallback))).isTrue();

        inTenant(tenant, () -> jdbcTemplate.update("UPDATE outbox SET next_attempt_at = now() WHERE id = ?", fallback));
        assertThat(process(tenant, fallback, processor)).isTrue();
        sendTwilioFailure(webhook, gateway, account, tenant, event);
        assertThat(fallbackIds(tenant)).containsExactly(fallback);
        assertThat(process(tenant, fallback, processor)).isFalse();
        assertThat(states(tenant, event)).containsExactly("sms:RETRYABLE", "sms:SENT", "whatsapp:FAILED");
        attempts.recordTwilioStatus(tenant, event, "sms", "DELIVERED");
        OffsetDateTime delivered = deliveredAt(tenant, event);
        attempts.recordTwilioStatus(tenant, event, "sms", "DELIVERED");
        attempts.recordTwilioStatus(tenant, event, "sms", "SENT");
        attempts.recordTwilioStatus(tenant, event, "sms", "FAILED");
        attempts.recordTwilioStatus(tenant, event, "whatsapp", "DELIVERED");
        assertThat(delivered).isNotNull().isEqualTo(deliveredAt(tenant, event));
        assertThat(states(tenant, event)).containsExactly("sms:RETRYABLE", "sms:DELIVERED", "whatsapp:FAILED");
        provider.verify();
    }

    @Test
    void metaFailureAlsoQueuesOneFallbackForAnSmsProvider() {
        UUID tenant = testTenant("Meta callback tenant");
        UUID event = enqueue(tenant, "whatsapp", "Notice");
        assertThat(attempts.begin(tenant, event, "whatsapp"))
                .isEqualTo(NotificationDeliveryAttemptStore.Decision.START);
        attempts.markSent(tenant, event, "whatsapp");
        assertThat(stateStore.beginSubmission(tenant, event))
                .isEqualTo(WhatsAppDeliveryStateStore.SubmissionDecision.SEND);
        stateStore.markAccepted(tenant, event, "wamid.accepted");
        stateStore.recordProviderStatus(tenant, event, "wamid.accepted", "failed");
        stateStore.recordProviderStatus(tenant, event, "wamid.accepted", "failed");

        var handler = new NotificationRequestedHandler(List.of(sms), attempts);
        var dispatcher = new NotificationFallbackDispatcher(jdbcTemplate, jsonMapper, handler);
        var processor = new OutboxEventProcessor(jdbcTemplate, jsonMapper, EventTypeRegistry.of(new NotificationEventTypes()), List.of(dispatcher));
        assertThat(fallbackIds(tenant)).hasSize(1);
        assertThatThrownBy(() -> process(tenant, fallbackIds(tenant).getFirst(), processor))
                .isInstanceOf(NotificationDeliveryException.class);
        assertThat(states(tenant, event)).containsExactly("sms:FAILED", "whatsapp:FAILED");
    }

    private void sendTwilioFailure(TwilioStatusWebhookController webhook, TwilioMessagingGateway gateway,
            String account, UUID tenant, UUID event) throws Exception {
        String messageSid = "SM" + "1".repeat(32);
        var form = new LinkedMultiValueMap<String, String>();
        form.add("AccountSid", account);
        form.add("MessageSid", messageSid);
        form.add("MessageStatus", "failed");
        String signature = TwilioStatusWebhookControllerTest.sign("test-token",
                gateway.callbackUrl("whatsapp", tenant, event)
                        + "AccountSid" + account + "MessageSid" + messageSid + "MessageStatusfailed");
        assertThat(webhook.receive("whatsapp", tenant, event, signature, form).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private List<UUID> fallbackIds(UUID tenant) {
        return inTenant(tenant, () -> jdbcTemplate.queryForList(
                "SELECT id FROM outbox WHERE event_type = ?", UUID.class, NotificationFallbackDispatcher.EVENT_TYPE));
    }

    private <T> T inTenant(UUID tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            bindTenant(tenant);
            return work.get();
        });
    }

    @Test
    void twilioPendingResidentFailsAndOutboxTransactionCommits() {
        UUID tenant = testTenant("Twilio pending member tenant");
        UUID resident = UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            bindTenant(tenant);
            jdbcTemplate.update(
                    "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                    resident, "twilio-test-" + resident, phoneNumberProtector.encrypt("+919876543210"));
            jdbcTemplate.update("""
                    INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, status)
                    VALUES (?, ?, ?, 'RESIDENT', 'PENDING')
                    """, UUID.randomUUID(), tenant, resident);
        });
        UUID event = enqueue(tenant, "whatsapp", "Pending resident", resident);
        var builder = RestClient.builder().baseUrl("https://api.twilio.com");
        var provider = MockRestServiceServer.bindTo(builder).build();
        var gateway = new TwilioMessagingGateway(contacts, jsonMapper, builder.build(),
                "AC" + "0".repeat(32), "test-token", "", "+14155238886", "HX" + "0".repeat(32),
                false, "https://example.com", false);
        var twilioWhatsApp = new WhatsAppNotificationChannel(
                new TwilioMessagingConfiguration().twilioWhatsAppGateway(gateway, false));
        var acceptingSms = new SmsNotificationChannel(org.mockito.Mockito.mock(SmsGateway.class));
        var handler = new NotificationRequestedHandler(List.of(twilioWhatsApp, acceptingSms), attempts);
        var processor = new OutboxEventProcessor(jdbcTemplate, jsonMapper, EventTypeRegistry.of(new NotificationEventTypes()), List.of(handler));

        assertThat(process(tenant, event, processor)).isTrue();
        assertThat(states(tenant, event)).containsExactly("sms:SENT", "whatsapp:FAILED");
        assertThat(process(tenant, event, processor)).isFalse();
        provider.verify();
    }

    private UUID testTenant(String name) {
        return onboarding.onboard(new CreateSocietyRequest(name, "5 Notification Road, Pune", "MH")).getId();
    }

    private UUID enqueue(UUID tenant, String channel, String title) {
        return enqueue(tenant, channel, title, UUID.randomUUID());
    }

    private UUID enqueue(UUID tenant, String channel, String title, UUID resident) {
        return transactions.execute(status -> {
            bindTenant(tenant);
            return outbox.append(new OutboxEvent(tenant, NotificationService.EVENT_TYPE,
                    jsonMapper.createObjectNode().put("channelKey", channel).put("title", title)
                            .put("body", "Test notice").put("residentId", resident.toString())));
        });
    }

    private OutboxEventProcessor processorFor(RestClient restClient) {
        var gateway = new WhatsAppCloudApiGateway((tenant, resident) -> "+919876543210", stateStore,
                jsonMapper, restClient, "v27.0", "123456789", "test-token", "societix_notice", "en_US");
        return new OutboxEventProcessor(jdbcTemplate, jsonMapper, EventTypeRegistry.of(new NotificationEventTypes()), List.of(
                new NotificationRequestedHandler(List.of(inApp, new WhatsAppNotificationChannel(gateway), sms), attempts)));
    }

    private boolean process(UUID tenant, UUID event, OutboxEventProcessor processor) {
        return Boolean.TRUE.equals(transactions.execute(status -> processor.process(tenant, event)));
    }

    private List<String> states(UUID tenant, UUID event) {
        return transactions.execute(status -> {
            bindTenant(tenant);
            return jdbcTemplate.queryForList("""
                    SELECT channel_key || ':' || status FROM notification_delivery_attempt
                    WHERE event_id = ? ORDER BY channel_key, attempt_number
                    """, String.class, event);
        });
    }

    private OffsetDateTime deliveredAt(UUID tenant, UUID event) {
        return transactions.execute(status -> {
            bindTenant(tenant);
            return jdbcTemplate.queryForObject("""
                    SELECT delivered_at FROM notification_delivery_attempt
                    WHERE event_id = ? AND status = 'DELIVERED'
                    """, (row, index) -> row.getObject(1, OffsetDateTime.class), event);
        });
    }

    private RuntimeException attemptInTenant(UUID societyId, Runnable work) {
        return transactions.execute(status -> {
            bindTenant(societyId);
            try {
                work.run();
                return null;
            } catch (RuntimeException exception) {
                status.setRollbackOnly();
                return exception;
            }
        });
    }

    private WhatsAppDeliveryState stateInTenant(UUID societyId, UUID eventId) {
        return transactions.execute(status -> {
            bindTenant(societyId);
            return stateStore.state(societyId, eventId);
        });
    }

    private void bindTenant(UUID societyId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
    }
}
