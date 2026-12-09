package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.ResidentContactResolver;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.net.SocketTimeoutException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Verifies the provider-accepted/response-lost boundary using persistent PostgreSQL state and RLS. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class WhatsAppCloudApiDeliveryIT {

    private final SocietyOnboardingService onboarding;
    private final WhatsAppDeliveryStateStore stateStore;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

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
