package com.societix.platform.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class RequestTenantContextTest {

    private static final UUID SOCIETY_A = UUID.fromString("825bf83f-2189-43f2-b089-6fb275112d45");
    private static final UUID SOCIETY_B = UUID.fromString("0b7c1e44-55a3-4b2f-9a43-1c7d7f0f2b6e");

    @AfterEach
    void noBindingSurvivesATest() {
        assertThat(RequestTenantContext.current()).isEmpty();
    }

    @Test
    void bindingIsVisibleUntilClosedAndThenRemoved() {
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThat(RequestTenantContext.current()).contains(SOCIETY_A);
            assertThat(RequestTenantContext.require()).isEqualTo(SOCIETY_A);
        }
        assertThat(RequestTenantContext.current()).isEmpty();
    }

    @Test
    void missingSocietyIsDeniedWhenRequired() {
        assertThatThrownBy(RequestTenantContext::require).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void aSecondSocietyCannotBeBoundOverTheFirst() {
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThatThrownBy(() -> RequestTenantContext.bind(SOCIETY_B)).isInstanceOf(IllegalStateException.class);
            assertThat(RequestTenantContext.current()).contains(SOCIETY_A);
        }
    }

    @Test
    void nullSocietyCannotBeBound() {
        assertThatThrownBy(() -> RequestTenantContext.bind(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void bindingDoesNotReachOtherThreads() throws Exception {
        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(SOCIETY_A)) {
            assertThat(CompletableFuture.supplyAsync(RequestTenantContext::current).get()).isEmpty();
        }
    }
}
