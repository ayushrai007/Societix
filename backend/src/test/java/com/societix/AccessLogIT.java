package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.accesslog.AccessLogCheckpoints;
import com.societix.platform.error.TraceId;
import java.nio.ByteBuffer;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** SOC-144: the access log, its auditor endpoint and the daily checkpoint into the audit chain. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccessLogIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired AccessLog accessLog;
    @Autowired AccessLogCheckpoints checkpoints;
    @Autowired PostgreSQLContainer postgres;
    @Autowired MockMvc mvc;
    @Value("${societix.jobs.zone}") String checkpointZone;

    @Test
    void eachKindOfAccessWritesOneRowWithItsPurposeAndTraceId() throws Exception {
        UUID tenant = society();
        Member treasurer = member(tenant, "TREASURER");
        UUID subject = UUID.randomUUID();
        String trace = "0af7651916cd43dd8448eb211c80319c";
        MDC.put(TraceId.MDC_KEY, trace);
        try {
            for (AccessLog.Kind kind : AccessLog.Kind.values()) {
                inTenant(tenant, () -> {
                    accessLog.record(tenant, treasurer.identity(), kind, "society_membership", subject, "Reason for " + kind);
                    return null;
                });
            }
        } finally {
            MDC.remove(TraceId.MDC_KEY);
        }

        List<Map<String, Object>> rows = inTenant(tenant, () -> jdbc.queryForList(
                "SELECT kind, purpose, trace_id, actor_identity_id, actor_membership_id, subject_id FROM access_log ORDER BY id"));
        assertThat(rows).extracting(row -> row.get("kind")).containsExactly(
                "PHONE_REVEAL", "EXPORT", "DOWNLOAD", "COPILOT_QUERY", "DIRECTORY_SEARCH", "RETAINED_IMPORT_READ");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("trace_id")).isEqualTo(trace);
            assertThat((String) row.get("purpose")).startsWith("Reason for ");
            assertThat(row.get("actor_identity_id")).isEqualTo(treasurer.identity());
            assertThat(row.get("actor_membership_id")).isEqualTo(treasurer.membership());
            assertThat(row.get("subject_id")).isEqualTo(subject);
        });
        assertThatThrownBy(() -> inTenant(tenant, () -> {
                    accessLog.record(tenant, treasurer.identity(), AccessLog.Kind.EXPORT, null, null, " ");
                    return null;
                }))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void downloadingTheAuditCheckpointIsLoggedWithTheRequestsTraceId() throws Exception {
        UUID tenant = society();
        Member auditor = member(tenant, "AUDITOR");
        String trace = mvc.perform(get("/api/v1/audit-log/checkpoint").with(auditor.token()))
                .andReturn().getResponse().getHeader(TraceId.RESPONSE_HEADER);
        Map<String, Object> row = inTenant(tenant, () -> jdbc.queryForMap("SELECT kind, purpose, trace_id FROM access_log"));
        assertThat(row).containsEntry("kind", "DOWNLOAD").containsEntry("trace_id", trace)
                .containsEntry("purpose", "Audit checkpoint download");
    }

    @Test
    void theAccessLogRejectsUpdateDeleteAndTruncateEvenForItsOwner() throws Exception {
        UUID tenant = society();
        Member someone = member(tenant, "SECRETARY");
        inTenant(tenant, () -> {
            accessLog.record(tenant, someone.identity(), AccessLog.Kind.PHONE_REVEAL, null, null, "Gate call");
            return null;
        });
        for (String change : List.of("UPDATE access_log SET purpose = 'changed'", "DELETE FROM access_log",
                "TRUNCATE access_log", "UPDATE access_log_checkpoint SET entry_count = 1")) {
            assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(change)))
                    .rootCause().hasMessageMatching("(?s).*(append-only|permission denied).*");
            try (var owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                    var statement = owner.createStatement()) {
                assertThatThrownBy(() -> statement.execute(change)).hasMessageContaining("append-only");
            }
        }
    }

    @Test
    void onlyAnAuditorReadsTheirSocietysAccessLogInPages() throws Exception {
        UUID tenant = society();
        UUID other = society();
        Member auditor = member(tenant, "AUDITOR");
        Member secretary = member(tenant, "SECRETARY");
        for (int i = 0; i < 3; i++) {
            int n = i;
            inTenant(tenant, () -> {
                accessLog.record(tenant, secretary.identity(), AccessLog.Kind.PHONE_REVEAL, null, null, "Call " + n);
                return null;
            });
        }
        inTenant(other, () -> {
            accessLog.record(other, UUID.randomUUID(), AccessLog.Kind.EXPORT, null, null, "Other society");
            return null;
        });

        String first = mvc.perform(get("/api/v1/access-log?limit=2").with(auditor.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].purpose").value(Matchers.contains("Call 0", "Call 1")))
                .andExpect(jsonPath("$.items[0].actorMembershipId").value(secretary.membership().toString()))
                .andExpect(jsonPath("$.items[0].traceId").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String cursor = new tools.jackson.databind.json.JsonMapper().readTree(first).get("nextCursor").stringValue();
        mvc.perform(get("/api/v1/access-log?limit=2&cursor=" + cursor).with(auditor.token()))
                .andExpect(jsonPath("$.items[*].purpose").value(Matchers.contains("Call 2")))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(get("/api/v1/access-log").with(secretary.token())).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/access-log").with(member(tenant, "TREASURER").token())).andExpect(status().isForbidden());
    }

    @Test
    void eachFinishedDayIsSealedOnceIntoTheAuditChain() throws Exception {
        UUID tenant = society();
        Member secretary = member(tenant, "SECRETARY");
        Member auditor = member(tenant, "AUDITOR");
        ZoneId zone = ZoneId.of(checkpointZone);
        LocalDate day = LocalDate.now(zone).minusDays(3);
        Instant from = day.atStartOfDay(zone).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(zone).toInstant();
        // Put a row near each end of the business day, including the part outside its UTC calendar date.
        try (var owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var insert = owner.prepareStatement("""
                        INSERT INTO access_log (tenant_id, kind, actor_identity_id, actor_membership_id, purpose,
                                                trace_id, recorded_at)
                        VALUES (?, 'DIRECTORY_SEARCH', ?, ?, 'Directory', repeat('0', 32), ?)
                        """)) {
            insert.setObject(1, tenant);
            insert.setObject(2, secretary.identity());
            insert.setObject(3, secretary.membership());
            for (Instant recordedAt : List.of(from.plusSeconds(60), to.minusSeconds(60))) {
                insert.setTimestamp(4, Timestamp.from(recordedAt));
                insert.executeUpdate();
            }
        }
        checkpoints.sealFinishedDays(to);
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(*) FROM access_log_checkpoint", Integer.class))).as("the grace period is active").isZero();

        Instant afterGrace = to.plus(Duration.ofHours(1));
        assertThat(checkpoints.sealFinishedDays(afterGrace)).isGreaterThanOrEqualTo(1);
        assertThat(checkpoints.sealFinishedDays(afterGrace)).as("a sealed day is not sealed again").isZero();

        Map<String, Object> checkpoint = inTenant(tenant, () -> jdbc.queryForMap(
                "SELECT log_date, entry_count, digest, audit_operation_id FROM access_log_checkpoint"));
        assertThat(checkpoint.get("entry_count")).isEqualTo(2);
        byte[] digest = (byte[]) checkpoint.get("digest");
        ByteBuffer half = ByteBuffer.wrap(digest, 0, 16);
        UUID expectedOperation = new UUID(half.getLong(), half.getLong());
        assertThat(checkpoint.get("audit_operation_id")).isEqualTo(expectedOperation);
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM audit_log WHERE action = 'ACCESS_LOG_CHECKPOINT' AND operation_id = ?",
                        Integer.class, expectedOperation)))
                .isEqualTo(1);

        // Recomputing the day's digest matches; changing a row (possible only by lifting the trigger) would not.
        assertThat(checkpoint.get("log_date").toString()).isEqualTo(day.toString());
        assertThat(matchesCheckpointDigest(tenant, digest, from, to))
                .isTrue();
        try (var owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = owner.createStatement()) {
            statement.execute("ALTER TABLE access_log DISABLE TRIGGER access_log_immutable");
            statement.execute("UPDATE access_log SET purpose = 'Something else' WHERE tenant_id = '" + tenant + "'");
            statement.execute("ALTER TABLE access_log ENABLE TRIGGER access_log_immutable");
        }
        assertThat(matchesCheckpointDigest(tenant, digest, from, to))
                .isFalse();

        String chainHead = mvc.perform(get("/api/v1/audit-log/checkpoint").with(auditor.token()))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/v1/audit-log/verification").with(auditor.token())
                        .contentType("application/json").content(chainHead))
                .andExpect(jsonPath("$.valid").value(true));
    }

    /**
     * A write that is still uncommitted when its day is sealed is not left out: the sealer waits for it,
     * then the checkpoint counts it.
     */
    @Test
    void aDayIsNotSealedWhileAWriteForItIsStillUncommitted() throws Exception {
        UUID tenant = society();
        Member secretary = member(tenant, "SECRETARY");
        inTenant(tenant, () -> {
            accessLog.record(tenant, secretary.identity(), AccessLog.Kind.DIRECTORY_SEARCH, null, null, "Committed");
            return null;
        });
        java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch commit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<?> slowWrite = pool.submit(() -> inTenant(tenant, () -> {
                accessLog.record(tenant, secretary.identity(), AccessLog.Kind.PHONE_REVEAL, null, null, "Still open");
                written.countDown();
                try {
                    commit.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(written.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            java.util.concurrent.Future<Integer> sealing =
                    pool.submit(() -> checkpoints.sealFinishedDays(Instant.now().plus(Duration.ofDays(2))));
            Thread.sleep(1_000);
            assertThat(sealing.isDone()).as("the sealer waits for the open write").isFalse();

            commit.countDown();
            slowWrite.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(sealing.get(30, java.util.concurrent.TimeUnit.SECONDS)).isGreaterThanOrEqualTo(1);
        } finally {
            commit.countDown();
            pool.shutdownNow();
        }
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                        "SELECT entry_count FROM access_log_checkpoint", Integer.class)))
                .isEqualTo(2);
    }

    private record Member(UUID identity, UUID membership, RequestPostProcessor token) {}

    private Member member(UUID tenant, String role) {
        UUID identity = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        String uid = "soc144-" + identity;
        jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, decode('00', 'hex'))",
                identity, uid);
        inTenant(tenant, () -> jdbc.update("""
                INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
                VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
                """, membership, tenant, identity, role));
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", tenant.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
        return new Member(identity, membership, token);
    }

    private boolean matchesCheckpointDigest(UUID tenant, byte[] digest, Instant from, Instant to) {
        return inTenant(tenant, () -> {
            jdbc.execute("SET LOCAL TIME ZONE 'UTC'");
            return jdbc.queryForObject("SELECT digest = ? FROM access_log_day_digest(?, ?, ?)",
                    Boolean.class, digest, tenant, Timestamp.from(from), Timestamp.from(to));
        });
    }

    private UUID society() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> jdbc.update(
                "INSERT INTO society (id, tenant_id, name, address, state) VALUES (?, ?, 'Access Log', 'Test address', 'MH')",
                tenant, tenant));
        return tenant;
    }

    private <T> T inTenant(UUID tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return work.get();
        });
    }
}
