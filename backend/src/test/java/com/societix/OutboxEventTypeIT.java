package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclaration.Delivery;
import com.societix.platform.outbox.EventTypeRegistry;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** The registry's delivery rules, run against the real processor and database (SOC-24). */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import({TestcontainersConfiguration.class, OutboxTestEventTypes.class, OutboxEventTypeIT.PartialConsumers.class})
class OutboxEventTypeIT {

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private OutboxEventProcessor processor;

    @Autowired
    private EventTypeRegistry registry;

    @Autowired
    private List<OutboxEventHandler> handlers;

    @Autowired
    private SocietyOnboardingService onboarding;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void anAuditOnlyEventIsAcknowledgedWithoutAHandler() {
        UUID society = createSociety();
        for (String eventType : List.of(
                OutboxTestEventTypes.AUDIT_ONLY,
                "treasury.payout.requested",
                "treasury.payout.approved",
                "treasury.payout.executed")) {
            UUID eventId = append(society, eventType);

            assertThat(processor.process(society, eventId)).isTrue();
            assertThat(state(society, eventId))
                    .containsEntry("processed", true)
                    .containsEntry("attempts", 0)
                    .containsEntry("receipts", 0L);
        }
    }

    @Test
    void theAggregatorHandOffIsConsumedByItsHandler() {
        UUID society = createSociety();
        // A payout that no longer exists, or is no longer submitted, is left alone; the handler still runs.
        UUID eventId = inTenant(society, () -> writer.append(new OutboxEvent(society, "treasury.payout.submitted",
                jsonMapper.createObjectNode().put("payoutId", UUID.randomUUID().toString()))));

        processor.process(society, eventId);
        assertThat(state(society, eventId))
                .containsEntry("processed", true)
                .containsEntry("receipts", 1L);
    }

    /** One of two declared consumers is installed: the event is not acknowledged and the installed one has not run. */
    @Test
    void anEventIsNotProcessedWhileADeclaredConsumerIsMissing() {
        UUID society = createSociety();
        UUID eventId = append(society, OutboxTestEventTypes.PARTIAL);
        PartialConsumers.INSTALLED_RUNS.set(0);

        assertThatThrownBy(() -> processor.process(society, eventId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(OutboxTestEventTypes.PARTIAL_MISSING)
                .hasMessageContaining("not installed");
        assertThat(state(society, eventId))
                .containsEntry("processed", false)
                .containsEntry("receipts", 0L);
        assertThat(PartialConsumers.INSTALLED_RUNS.get()).isZero();
    }

    @Test
    void anUnregisteredTypeIsNeverWritten() {
        UUID society = createSociety();

        assertThatThrownBy(() -> append(society, "billing.invoice.raised"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not registered");
        Integer count = inTenant(society, () -> jdbcTemplate.queryForObject(
                "select count(*) from outbox where event_type = 'billing.invoice.raised'", Integer.class));
        assertThat(count).isZero();
    }

    @Test
    void everyDeclaredConsumerIsARunningHandler() {
        Map<String, List<String>> running = handlers.stream().collect(Collectors.groupingBy(
                OutboxEventHandler::eventType,
                Collectors.mapping(OutboxEventHandler::handlerKey, Collectors.toList())));

        for (EventTypeDeclaration declaration : registry.all()) {
            if (declaration.delivery() == Delivery.CONSUMED && !declaration.ownerModule().equals("test")) {
                assertThat(running.getOrDefault(declaration.eventType(), List.of()))
                        .as("handlers running for %s", declaration.eventType())
                        .containsExactlyInAnyOrderElementsOf(declaration.consumers());
            }
        }
    }

    private UUID createSociety() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Event Type Test " + UUID.randomUUID(), "1 Registry Road, Pune", "MH"));
        return society.getId();
    }

    private UUID append(UUID society, String eventType) {
        return inTenant(society, () -> writer.append(
                new OutboxEvent(society, eventType, jsonMapper.createObjectNode().put("test", true))));
    }

    private Map<String, Object> state(UUID society, UUID eventId) {
        return inTenant(society, () -> jdbcTemplate.queryForMap(
                """
                select processed_at is not null as processed, attempts,
                       (select count(*) from outbox_handler_receipt r where r.event_id = o.id) as receipts
                from outbox o where id = ?
                """,
                eventId));
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }

    /** Installs only the first of {@link OutboxTestEventTypes#PARTIAL}'s two declared consumers. */
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class PartialConsumers {

        static final java.util.concurrent.atomic.AtomicInteger INSTALLED_RUNS = new java.util.concurrent.atomic.AtomicInteger();

        @org.springframework.context.annotation.Bean
        OutboxEventHandler partialInstalledConsumer() {
            return new OutboxEventHandler() {
                @Override
                public String eventType() {
                    return OutboxTestEventTypes.PARTIAL;
                }

                @Override
                public String handlerKey() {
                    return OutboxTestEventTypes.PARTIAL_INSTALLED;
                }

                @Override
                public void handle(com.societix.platform.outbox.OutboxMessage message) {
                    INSTALLED_RUNS.incrementAndGet();
                }
            };
        }
    }
}
