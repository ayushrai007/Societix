package com.societix;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** SOC-43 readiness group, against the real database and Redis, with Firebase Admin not required. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ReadinessIT {

    private static final UUID PLATFORM_ADMIN_ID = UUID.fromString("8db74fbb-b015-40d4-818c-0f4ab3524e1b");
    private static final String PLATFORM_ADMIN_UID = "societix-it-platform-admin";

    static RequestPostProcessor platformAdmin() {
        return jwt().jwt(token -> token
                        .subject(PLATFORM_ADMIN_UID)
                        .claim("userId", PLATFORM_ADMIN_ID.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", java.util.List.of("PLATFORM_ADMIN")))
                .authorities(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"));
    }

    static void ensurePlatformAdmin(JdbcTemplate jdbcTemplate) {
        jdbcTemplate.update(
                "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, decode('00', 'hex')) "
                        + "ON CONFLICT (id) DO NOTHING",
                PLATFORM_ADMIN_ID,
                PLATFORM_ADMIN_UID);
        jdbcTemplate.update(
                "INSERT INTO platform_admin_account (identity_id, status, authorization_version) VALUES (?, 'ACTIVE', 1) "
                        + "ON CONFLICT (identity_id) DO UPDATE SET status = 'ACTIVE', authorization_version = 1",
                PLATFORM_ADMIN_ID);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Flyway flyway;

    @BeforeEach
    void admin() {
        ensurePlatformAdmin(jdbcTemplate);
    }

    @Test
    void readinessShowsUnavailableProvidersButStaysInTraffic() throws Exception {
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.components").doesNotExist());
        mockMvc.perform(get("/actuator/health/readiness").with(platformAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.migrations.status").value("UP"))
                .andExpect(jsonPath("$.components.migrations.details.pending").value(0))
                .andExpect(jsonPath("$.components.redis.status").value("UP"))
                .andExpect(jsonPath("$.components.db.status").value("UP"))
                .andExpect(jsonPath("$.components.firebaseAdmin.status").value("UP"))
                .andExpect(jsonPath("$.components.notificationProviders.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.components.notificationProviders.details.in-app").value("UP"))
                .andExpect(jsonPath("$.components.notificationProviders.details.whatsapp").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.components.notificationProviders.details.sms").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.components.outboxLag").exists());
    }

    @Test
    void livenessAndTheOverallHealthIgnoreProviderStates() throws Exception {
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void anOldDueOutboxEventMakesReadinessDegradedNotDown() throws Exception {
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        UUID society = UUID.randomUUID();
        owner.update("INSERT INTO society (id, tenant_id, name, address, state) VALUES (?, ?, 'Lag Test', '1 Road', 'MH')",
                society, society);
        UUID event = UUID.randomUUID();
        owner.update(
                "INSERT INTO outbox (id, tenant_id, event_type, payload, created_at, next_attempt_at) "
                        + "VALUES (?, ?, 'societix.test.lag', '{}'::jsonb, ?, ?)",
                event, society,
                Timestamp.from(Instant.now().minus(2, ChronoUnit.HOURS)),
                Timestamp.from(Instant.now().minus(2, ChronoUnit.HOURS)));
        try {
            mockMvc.perform(get("/actuator/health/readiness").with(platformAdmin()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.components.outboxLag.status").value("DEGRADED"))
                    .andExpect(jsonPath("$.components.outboxLag.details.thresholdSeconds").value(300));
        } finally {
            owner.update("UPDATE outbox SET processed_at = now() WHERE id = ?", event);
        }
    }
}
