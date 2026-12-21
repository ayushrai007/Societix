package com.societix;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** SOC-43: readiness is DOWN when Firebase Admin is required and not configured. */
@SpringBootTest(properties = {
    "societix.outbox.poller.enabled=false",
    "societix.health.firebase-admin-required=true"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FirebaseAdminReadinessIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void readinessIsDownWithoutFirebaseAdmin() throws Exception {
        ReadinessIT.ensurePlatformAdmin(jdbcTemplate);
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
        mockMvc.perform(get("/actuator/health/readiness").with(ReadinessIT.platformAdmin()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.components.firebaseAdmin.status").value("DOWN"))
                .andExpect(jsonPath("$.components.firebaseAdmin.details.firebaseAdmin").value("not configured"));
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
