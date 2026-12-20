package com.societix;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Registers the event types that outbox tests write, so the writer accepts them (SOC-24). */
@TestConfiguration(proxyBeanMethods = false)
class OutboxTestEventTypes {

    static final String IDEMPOTENT = "societix.test.idempotent";
    static final String RETRY = "societix.test.retry";
    static final String RECEIPT = "societix.test.receipt";
    static final String WRITER = "societix.test.writer";
    static final String AUDIT_ONLY = "societix.test.audit-only";
    /** Declares two consumers; tests install only the first, as a partly configured deployment would. */
    static final String PARTIAL = "societix.test.partial";
    static final String PARTIAL_INSTALLED = "test-partial-installed-v1";
    static final String PARTIAL_MISSING = "test-partial-missing-v1";

    @Bean
    EventTypeDeclarations outboxTestEventTypes() {
        return () -> List.of(
                EventTypeDeclaration.consumed(IDEMPOTENT, 1, "test", "test-recording-handler-v1"),
                EventTypeDeclaration.awaitingConsumer(RETRY, 1, "test"),
                EventTypeDeclaration.awaitingConsumer(RECEIPT, 1, "test"),
                EventTypeDeclaration.awaitingConsumer(WRITER, 1, "test"),
                EventTypeDeclaration.auditOnly(AUDIT_ONLY, 1, "test"),
                EventTypeDeclaration.consumed(PARTIAL, 1, "test", PARTIAL_INSTALLED, PARTIAL_MISSING));
    }
}
