package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SocietySettingsIT {
    private static final String PATH = "/api/v1/society/settings";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired TenantSql tenantSql;
    @Autowired SocietyOnboardingService societies;
    @Autowired PhoneNumberProtector phones;
    @Autowired JsonMapper json;
    @Autowired SocietySettings settings;
    @Autowired AuditLog audit;
    @Autowired PostgreSQLContainer postgres;

    private UUID societyA;
    private UUID societyB;
    private Member treasurerA;
    private Member treasurerB;
    private Member secretaryA;

    @BeforeEach
    void setUp() {
        societyA = society();
        societyB = society();
        treasurerA = member(societyA, Role.TREASURER);
        treasurerB = member(societyB, Role.TREASURER);
        secretaryA = member(societyA, Role.SECRETARY);
    }

    @Test
    void defaultsAreVisibleWithVersionZeroAndDoNotCreateAuditRows() throws Exception {
        JsonNode response = json.readTree(mvc.perform(get(PATH).with(token(treasurerA, societyA)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(setting(response, "billing.frequency").get("value").asString()).isEqualTo("MONTHLY");
        assertThat(setting(response, "billing.vacancy_policy").get("value").asString()).isEqualTo("EXEMPT");
        assertThat(setting(response, "billing.vacancy_policy").get("version").asInt()).isZero();
        assertThat(setting(response, "amenity.default_advance_days").get("value").isNull()).isTrue();
        assertThat(response.get("items").valueStream().map(item -> item.get("key").asString()).toList())
                .doesNotContain("gate.visitor_retention_days", "notifications.quiet_hours");
        assertThat(revisions(societyA)).isZero();
        assertThat(settingAuditRows(societyA)).isZero();
        mvc.perform(update(treasurerA, "billing.invoice_day", "1", 0))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0));
        assertThat(revisions(societyA)).isZero();
    }

    @Test
    void changesAreVersionedAuditedAndIdempotentAndHistoricalVersionsRemainReadable() throws Exception {
        String key = "billing.vacancy_policy";
        mvc.perform(update(treasurerA, key, "\"CHARGE\"", 0))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.updatedBy").value(treasurerA.membershipId().toString()));
        mvc.perform(update(treasurerA, key, "\"CHARGE\"", 0))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(update(treasurerA, key, "\"EXEMPT\"", 0))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        mvc.perform(update(treasurerA, key, "\"EXEMPT\"", 1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(update(treasurerA, key, "\"EXEMPT\"", 2))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        assertThat(revisions(societyA)).isEqualTo(2);
        assertThat(settingAuditRows(societyA)).isEqualTo(2);
        assertThat(settings.atVersion(societyA, SettingKey.BILLING_VACANCY_POLICY, 1).orElseThrow().value().asString())
                .isEqualTo("CHARGE");
        assertThat(settings.atVersion(societyA, SettingKey.BILLING_VACANCY_POLICY, 0).orElseThrow().value().asString())
                .isEqualTo("EXEMPT");
        assertThat(settings.atVersion(societyA, SettingKey.BILLING_VACANCY_POLICY, 99)).isEmpty();
        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyA);
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM society_setting s JOIN audit_log a
                    ON a.tenant_id = s.tenant_id AND a.operation_id = s.id
                    WHERE a.action = 'SOCIETY_SETTING_CHANGED'
                    """, Long.class)).isEqualTo(2);
            assertThat(audit.verify(societyA, audit.checkpoint(societyA).orElseThrow()).valid()).isTrue();
        });
    }

    @Test
    void validationAndPerKeyRolesAreEnforced() throws Exception {
        mvc.perform(update(secretaryA, "billing.vacancy_policy", "\"CHARGE\"", 0))
                .andExpect(status().isForbidden());
        mvc.perform(update(treasurerA, "amenity.default_advance_days", "20", 0))
                .andExpect(status().isForbidden());
        mvc.perform(update(secretaryA, "amenity.default_advance_days", "-1", 0))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        mvc.perform(update(treasurerA, "billing.invoice_day", "1.5", 0))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        mvc.perform(update(treasurerA, "unknown.setting", "1", 0))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        mvc.perform(update(secretaryA, "amenity.default_advance_days", "20", 0))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(put(PATH + "/billing.invoice_day").with(token(treasurerA, societyA))
                        .contentType("application/json").content("{\"value\":2,\"expectedVersion\":0.9}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        for (String domainOwnedKey : List.of("gate.visitor_retention_days", "notifications.quiet_hours")) {
            mvc.perform(update(secretaryA, domainOwnedKey, "20", 0))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        assertThat(revisions(societyA)).isOne();
        Member auditor = member(societyA, Role.AUDITOR);
        mvc.perform(get(PATH).with(token(auditor, societyA))).andExpect(status().isOk());
        mvc.perform(update(auditor, "amenity.default_advance_days", "10", 1)).andExpect(status().isForbidden());
        mvc.perform(get(PATH).with(token(member(societyA, Role.OWNER), societyA))).andExpect(status().isForbidden());
    }

    @Test
    void malformedRequestBodiesUseTheStandardValidationError() throws Exception {
        for (String body : List.of("{", "[]", "{\"value\":2}")) {
            mvc.perform(put(PATH + "/billing.invoice_day").with(token(treasurerA, societyA))
                            .contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        assertThat(revisions(societyA)).isZero();
    }

    @Test
    void optionalSettingsCanBeSetAndClearedWithoutChangingEarlierVersions() throws Exception {
        mvc.perform(update(treasurerA, "billing.start_on", "\"2027-01-01\"", 0))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(update(treasurerA, "billing.start_on", "null", 1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        assertThat(settings.current(societyA, SettingKey.BILLING_START_ON).value().isNull()).isTrue();
        assertThat(settings.atVersion(societyA, SettingKey.BILLING_START_ON, 1).orElseThrow().value().asString())
                .isEqualTo("2027-01-01");
        assertThat(settingAuditRows(societyA)).isEqualTo(2);
    }

    @Test
    void societySettingsAreIsolatedForReadsAndWritesAndFailClosedWithoutTenant() throws Exception {
        mvc.perform(update(treasurerA, "billing.vacancy_policy", "\"CHARGE\"", 0)).andExpect(status().isOk());
        JsonNode seenByB = json.readTree(mvc.perform(get(PATH).with(token(treasurerB, societyB)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(setting(seenByB, "billing.vacancy_policy").get("value").asString()).isEqualTo("EXEMPT");
        mvc.perform(put(PATH + "/billing.vacancy_policy").with(token(treasurerA, societyB))
                        .contentType("application/json").content("{\"value\":\"CHARGE\",\"expectedVersion\":0}"))
                .andExpect(status().isForbidden());
        assertThat(revisions(societyB)).isZero();

        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyB);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM society_setting WHERE tenant_id = ?",
                    Long.class, societyA)).isZero();
        });
        assertThatThrownBy(() -> transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyB);
            jdbc.update("""
                    INSERT INTO society_setting (tenant_id, key, version, id, value, updated_by)
                    VALUES (?, 'billing.invoice_day', 1, ?, '3'::jsonb, ?)
                    """, societyA, UUID.randomUUID(), treasurerA.membershipId());
        })).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM society_setting", Long.class)).isZero();
        assertThat(revisions(societyA)).isOne();
    }

    @Test
    void settingsEndpointsRejectMissingOrMalformedIdentityClaims() throws Exception {
        for (String userId : new String[]{null, "invalid-uuid"}) {
            RequestPostProcessor invalid = tokenWithUserId(treasurerA, societyA, userId);
            mvc.perform(get(PATH).with(invalid)).andExpect(status().isForbidden());
            mvc.perform(put(PATH + "/billing.invoice_day").with(invalid)
                            .contentType("application/json").content("{\"value\":2,\"expectedVersion\":0}"))
                    .andExpect(status().isForbidden());
        }
        assertThat(revisions(societyA)).isZero();
    }

    @Test
    void concurrentChangesFromTheSameVersionCanCommitOnlyOneRevision() throws Exception {
        var ready = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> {
                ready.await();
                return mvc.perform(update(treasurerA, "billing.invoice_day", "2", 0))
                        .andReturn().getResponse().getStatus();
            });
            var second = executor.submit(() -> {
                ready.await();
                return mvc.perform(update(treasurerA, "billing.invoice_day", "3", 0))
                        .andReturn().getResponse().getStatus();
            });
            ready.countDown();
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(revisions(societyA)).isOne();
        assertThat(settingAuditRows(societyA)).isOne();
    }

    @Test
    void databaseEnforcesContiguousVersionsAndAuditsEveryRevision() {
        UUID changeId = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyA);
            jdbc.update("""
                    INSERT INTO society_setting (tenant_id, key, version, id, value, updated_by)
                    VALUES (?, 'billing.invoice_day', 1, ?, '2'::jsonb, ?)
                    """, societyA, changeId, treasurerA.membershipId());
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM audit_log WHERE action = 'SOCIETY_SETTING_CHANGED' AND operation_id = ?
                    """, Long.class, changeId)).isOne();
        });
        assertThatThrownBy(() -> transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyA);
            jdbc.update("""
                    INSERT INTO society_setting (tenant_id, key, version, id, value, updated_by)
                    VALUES (?, 'billing.invoice_day', 3, ?, '4'::jsonb, ?)
                    """, societyA, UUID.randomUUID(), treasurerA.membershipId());
        })).isInstanceOf(DataAccessException.class);
        assertThat(revisions(societyA)).isOne();
        assertThat(settingAuditRows(societyA)).isOne();
    }

    @Test
    void settingsRevisionNamesItsResourceWhenAuditMetadataIsAvailable() throws Exception {
        UUID changeId = UUID.randomUUID();
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                // Until SOC-42 merges, add its two resource columns inside this test transaction only.
                // When V32 is present the same assertion executes against its real schema and hash trigger.
                try (var columns = statement.executeQuery("""
                        SELECT count(*) FROM pg_attribute WHERE attrelid = 'public.audit_log'::regclass
                        AND attname IN ('resource_type', 'resource_id') AND NOT attisdropped
                        """)) {
                    columns.next();
                    if (columns.getInt(1) == 0) {
                        statement.execute("ALTER TABLE audit_log ADD COLUMN resource_type text, ADD COLUMN resource_id uuid");
                        statement.execute("GRANT INSERT (resource_type, resource_id) ON audit_log TO societix_app");
                    }
                }
                statement.execute("SET LOCAL ROLE societix_app");
                try (var tenant = connection.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                    tenant.setString(1, societyA.toString());
                    tenant.execute();
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO society_setting (tenant_id, key, version, id, value, updated_by)
                        VALUES (?, 'billing.invoice_day', 1, ?, '2'::jsonb, ?)
                        """)) {
                    insert.setObject(1, societyA);
                    insert.setObject(2, changeId);
                    insert.setObject(3, treasurerA.membershipId());
                    insert.executeUpdate();
                }
                try (var query = connection.prepareStatement("""
                        SELECT resource_type, resource_id FROM audit_log
                        WHERE action = 'SOCIETY_SETTING_CHANGED' AND operation_id = ?
                        """)) {
                    query.setObject(1, changeId);
                    try (var auditRow = query.executeQuery()) {
                        assertThat(auditRow.next()).isTrue();
                        assertThat(auditRow.getString("resource_type")).isEqualTo("society_setting");
                        assertThat(auditRow.getObject("resource_id", UUID.class)).isEqualTo(changeId);
                    }
                }
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void authorizationIsRecheckedWhenTheSettingLockBecomesAvailable() throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> transactions.executeWithoutResult(transaction -> {
                tenantSql.setTenant(societyA);
                jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('societix.setting:' || ? || ':billing.invoice_day', 0))::text",
                        String.class, societyA.toString());
                locked.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new AssertionError("Setting lock was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                var pending = executor.submit(() -> mvc.perform(update(treasurerA, "billing.invoice_day", "2", 0))
                        .andReturn().getResponse().getStatus());
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                                Long.class)).isPositive());
                transactions.executeWithoutResult(transaction -> {
                    tenantSql.setTenant(societyA);
                    jdbc.update("""
                            UPDATE society_membership SET roles = '["OWNER"]'::jsonb,
                                authorization_version = authorization_version + 1 WHERE id = ?
                            """, treasurerA.membershipId());
                });
                release.countDown();
                assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(403);
                holder.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertThat(revisions(societyA)).isZero();
        assertThat(settingAuditRows(societyA)).isZero();
    }

    private static JsonNode setting(JsonNode response, String key) {
        return response.get("items").valueStream().filter(node -> key.equals(node.get("key").asString()))
                .findFirst().orElseThrow();
    }

    private MockHttpServletRequestBuilder update(Member member, String key, String value, long expectedVersion) {
        return put(PATH + "/" + key).with(token(member, member.tenantId()))
                .contentType("application/json")
                .content("{\"value\":" + value + ",\"expectedVersion\":" + expectedVersion + "}");
    }

    private long revisions(UUID tenant) {
        return transactions.execute(transaction -> {
            tenantSql.setTenant(tenant);
            return jdbc.queryForObject("SELECT count(*) FROM society_setting", Long.class);
        });
    }

    private long settingAuditRows(UUID tenant) {
        return transactions.execute(transaction -> {
            tenantSql.setTenant(tenant);
            return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'SOCIETY_SETTING_CHANGED'", Long.class);
        });
    }

    private UUID society() {
        return societies.onboard(new CreateSocietyRequest("Settings " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }

    private Member member(UUID tenant, Role role) {
        UUID identity = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        String firebaseUid = "settings-" + identity;
        jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                identity, firebaseUid, phones.encrypt("+919876543210"));
        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(tenant);
            jdbc.update("""
                    INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, status, roles,
                        authorization_version, display_name)
                    VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', jsonb_build_array(CAST(? AS text)), 1, 'Settings member')
                    """, membership, tenant, identity, role.name());
        });
        return new Member(tenant, identity, membership, firebaseUid, role);
    }

    private static RequestPostProcessor token(Member member, UUID claimedSociety) {
        return tokenWithUserId(member, claimedSociety, member.identityId().toString());
    }

    private static RequestPostProcessor tokenWithUserId(Member member, UUID claimedSociety, String userId) {
        return jwt().jwt(token -> {
                    token.subject(member.firebaseUid())
                            .claim("tenantId", claimedSociety.toString())
                            .claim("authorizationVersion", 1L)
                            .claim("membershipAuthorizationVersion", 1L)
                            .claim("roles", List.of(member.role().name()));
                    if (userId != null) {
                        token.claim("userId", userId);
                    }
                })
                .authorities(new SimpleGrantedAuthority(member.role().authority()));
    }

    private record Member(UUID tenantId, UUID identityId, UUID membershipId, String firebaseUid, Role role) {}
}
