package com.societix;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/** An unhealthy application answers 503 on every health endpoint, not 200 (SOC-43). */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, HealthDownIT.SwitchableHealth.class})
class HealthDownIT {

    @Autowired
    private MockMvc mockMvc;

    @AfterEach
    void healthy() {
        SwitchableHealth.STATUS.set(Status.UP);
    }

    @Test
    void downAndOutOfServiceAnswer503() throws Exception {
        for (Status status : new Status[] {Status.DOWN, Status.OUT_OF_SERVICE}) {
            SwitchableHealth.STATUS.set(status);
            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value(status.getCode()));
            mockMvc.perform(get("/health"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value(status.getCode()));
        }
        // Liveness only looks at the application's own state, so the process is not restarted for this.
        mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    }

    @Test
    void upAnswers200() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SwitchableHealth {

        static final AtomicReference<Status> STATUS = new AtomicReference<>(Status.UP);

        @Bean
        HealthIndicator switchableHealth() {
            return () -> Health.status(STATUS.get()).build();
        }
    }
}
