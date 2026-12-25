package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.identity.internal.FirebaseClaimsClient;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-13 acceptance tests: the society comes from the verified sign-in token on every request, and
 * PostgreSQL row-level security applies per request.
 *
 * <p>Requests go through the real security filter chain (including {@code MembershipAuthorizationFilter},
 * which checks each token against current membership rows) into the real PostgreSQL Testcontainer as
 * the non-superuser runtime role. The probe endpoints below run unfiltered SQL with no tenant code of
 * their own, so any isolation they show comes from the per-request binding and RLS, not from a
 * {@code WHERE tenant_id = ?} clause. The pool holds a single connection so every request and every
 * check reuses the same physical connection, which makes a context leak observable.
 *
 * <ul>
 *   <li>"a request for society A returns zero rows from society B" —
 *       {@link #requestForSocietyAReturnsZeroRowsFromSocietyB()} and
 *       {@link #societyAEndpointsCannotReadOrChangeSocietyBMembers()}</li>
 *   <li>"a query with no society set returns zero rows (fail-closed)" —
 *       {@link #requestWithoutAVerifiedSocietyReturnsZeroTenantRows()}</li>
 *   <li>"an automated test proving cross-society reads are blocked" — this class, run by
 *       {@code ./mvnw verify} in CI</li>
 *   <li>A society in the request path or body cannot override the verified token —
 *       {@link #societyInRequestPathCannotOverrideVerifiedToken()} and
 *       {@link #societyInRequestBodyCannotOverrideVerifiedToken()}</li>
 *   <li>Society context does not leak across requests or pooled connections —
 *       {@link #societyContextDoesNotLeakAcrossRequestsOrPooledConnections()}</li>
 *   <li>Platform-administrator operations still target the society they name —
 *       {@link #platformAdminWithOwnSocietyCanStillOperateOnTheSocietyItNames()}</li>
 * </ul>
 */
@SpringBootTest(properties = {
    "societix.outbox.poller.enabled=false",
    "spring.datasource.hikari.maximum-pool-size=1"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, RequestTenantIsolationIT.TenantProbeController.class})
class RequestTenantIsolationIT {

    private static final String PROBE = "/api/v1/test/tenancy";

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final TenantSql tenantSql;
    private final SocietyOnboardingService societies;
    private final PhoneNumberProtector phoneNumbers;
    private final JsonMapper jsonMapper;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    private UUID societyA;
    private UUID societyB;
    private Member secretaryA;
    private Member secretaryB;

    @Autowired
    RequestTenantIsolationIT(
            MockMvc mockMvc,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            TenantSql tenantSql,
            SocietyOnboardingService societies,
            PhoneNumberProtector phoneNumbers,
            JsonMapper jsonMapper) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
        this.tenantSql = tenantSql;
        this.societies = societies;
        this.phoneNumbers = phoneNumbers;
        this.jsonMapper = jsonMapper;
    }

    @BeforeEach
    void createTwoSocietiesWithOneSecretaryEach() {
        org.mockito.Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
        societyA = createSociety("Aster Court");
        societyB = createSociety("Birch Court");
        secretaryA = createApprovedMember(societyA, "secretary-a");
        secretaryB = createApprovedMember(societyB, "secretary-b");
    }

    @Test
    void requestForSocietyAReturnsZeroRowsFromSocietyB() throws Exception {
        JsonNode seenByA = probe(get(PROBE + "/unfiltered").with(secretaryToken(secretaryA)));

        assertThat(seenByA.get("tenant").asString()).isEqualTo(societyA.toString());
        assertThat(ids(seenByA, "membershipIds")).contains(secretaryA.membershipId()).doesNotContain(secretaryB.membershipId());
        assertThat(ids(seenByA, "societyIds")).containsExactly(societyA);

        JsonNode seenByB = probe(get(PROBE + "/unfiltered").with(secretaryToken(secretaryB)));

        assertThat(ids(seenByB, "membershipIds")).contains(secretaryB.membershipId()).doesNotContain(secretaryA.membershipId());
        assertThat(ids(seenByB, "societyIds")).containsExactly(societyB);
    }

    @Test
    void societyAEndpointsCannotReadOrChangeSocietyBMembers() throws Exception {
        String members = mockMvc.perform(get("/api/v1/memberships").with(secretaryToken(secretaryA)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(members).contains(secretaryA.membershipId().toString())
                .doesNotContain(secretaryB.membershipId().toString());

        mockMvc.perform(put("/api/v1/memberships/{membershipId}/suspension", secretaryB.membershipId())
                        .with(secretaryToken(secretaryA))
                        .contentType("application/json")
                        .content("{\"suspended\":true,\"expectedVersion\":1}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));

        assertThat(membershipStatus(societyB, secretaryB.membershipId())).isEqualTo("APPROVED");
    }

    @Test
    void requestWithoutAVerifiedSocietyReturnsZeroTenantRows() throws Exception {
        Member admin = createPlatformAdmin("operator-without-society");

        JsonNode seen = probe(get(PROBE + "/unfiltered").with(platformAdminToken(admin, null)));

        assertThat(seen.get("tenant").asString()).isEmpty();
        assertThat(ids(seen, "membershipIds")).isEmpty();
        assertThat(ids(seen, "societyIds")).isEmpty();
    }

    @Test
    void societyInRequestPathCannotOverrideVerifiedToken() throws Exception {
        mockMvc.perform(get(PROBE + "/societies/{societyId}/memberships", societyB).with(secretaryToken(secretaryA)))
                .andExpect(status().isForbidden());

        JsonNode own = probe(get(PROBE + "/societies/{societyId}/memberships", societyA)
                .with(secretaryToken(secretaryA)));
        assertThat(ids(own, "membershipIds")).contains(secretaryA.membershipId());
    }

    @Test
    void societyInRequestBodyCannotOverrideVerifiedToken() throws Exception {
        mockMvc.perform(post(PROBE + "/memberships/query")
                        .with(secretaryToken(secretaryA))
                        .contentType("application/json")
                        .content("{\"societyId\":\"" + societyB + "\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void societyContextDoesNotLeakAcrossRequestsOrPooledConnections() throws Exception {
        JsonNode first = probe(get(PROBE + "/unfiltered").with(secretaryToken(secretaryA)));
        assertThat(RequestTenantContext.current()).isEmpty();

        JsonNode second = probe(get(PROBE + "/unfiltered").with(secretaryToken(secretaryB)));
        assertThat(RequestTenantContext.current()).isEmpty();
        assertThat(second.get("pid").asLong()).isEqualTo(first.get("pid").asLong());
        assertThat(second.get("tenant").asString()).isEqualTo(societyB.toString());
        assertThat(ids(second, "membershipIds")).doesNotContain(secretaryA.membershipId());

        mockMvc.perform(get(PROBE + "/societies/{societyId}/memberships", societyB).with(secretaryToken(secretaryA)))
                .andExpect(status().isForbidden());
        assertThat(RequestTenantContext.current()).isEmpty();

        Map<String, Object> afterRequests = transactions.execute(transaction -> jdbcTemplate.queryForMap(
                """
                SELECT pg_backend_pid() AS pid,
                       coalesce(current_setting('app.tenant_id', true), '') AS tenant,
                       (SELECT count(*) FROM society_membership) AS memberships
                """));
        assertThat(((Number) afterRequests.get("pid")).longValue()).isEqualTo(first.get("pid").asLong());
        assertThat(afterRequests.get("tenant")).isEqualTo("");
        assertThat(((Number) afterRequests.get("memberships")).longValue()).isZero();
    }

    @Test
    void platformAdminWithOwnSocietyCanStillOperateOnTheSocietyItNames() throws Exception {
        Member admin = createPlatformAdmin("operator-with-society");
        createApprovedMembership(societyA, admin);
        UUID applicant = createPendingResident(societyB, "first-secretary-candidate");

        String candidates = mockMvc.perform(get("/api/v1/societies/{societyId}/first-secretary-candidates", societyB)
                        .with(platformAdminToken(admin, societyA)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(candidates).contains(applicant.toString());
    }

    private JsonNode probe(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return jsonMapper.readTree(body);
    }

    private static List<UUID> ids(JsonNode node, String field) {
        return node.get(field).valueStream().map(id -> UUID.fromString(id.asString())).toList();
    }

    private UUID createSociety(String name) {
        return societies.onboard(new CreateSocietyRequest(name + " " + UUID.randomUUID(), "1 Test Road", "MH"))
                .getId();
    }

    private Member createIdentity(String label) {
        UUID identityId = UUID.randomUUID();
        String firebaseUid = label + "-" + identityId;
        jdbcTemplate.update(
                "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                identityId,
                firebaseUid,
                phoneNumbers.encrypt("+919876543210"));
        return new Member(identityId, firebaseUid, null, null);
    }

    private Member createApprovedMember(UUID societyId, String label) {
        return createApprovedMembership(societyId, createIdentity(label));
    }

    private Member createApprovedMembership(UUID societyId, Member identity) {
        UUID membershipId = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyId);
            jdbcTemplate.update(
                    """
                    INSERT INTO society_membership
                        (id, tenant_id, identity_id, display_name, membership_type, status, roles, authorization_version)
                    VALUES (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', '["SECRETARY"]'::jsonb, 1)
                    """,
                    membershipId,
                    societyId,
                    identity.identityId());
        });
        return new Member(identity.identityId(), identity.firebaseUid(), societyId, membershipId);
    }

    private UUID createPendingResident(UUID societyId, String label) {
        Member identity = createIdentity(label);
        UUID membershipId = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            tenantSql.setTenant(societyId);
            jdbcTemplate.update(
                    "INSERT INTO society_membership (id, tenant_id, identity_id, display_name, membership_type) VALUES (?, ?, ?, 'Test Member', 'RESIDENT')",
                    membershipId,
                    societyId,
                    identity.identityId());
        });
        return membershipId;
    }

    private Member createPlatformAdmin(String label) {
        Member identity = createIdentity(label);
        jdbcTemplate.update(
                "INSERT INTO platform_admin_account (identity_id, status, authorization_version) VALUES (?, 'ACTIVE', 1)",
                identity.identityId());
        return identity;
    }

    private String membershipStatus(UUID societyId, UUID membershipId) {
        return transactions.execute(transaction -> {
            tenantSql.setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT status FROM society_membership WHERE id = ?", String.class, membershipId);
        });
    }

    private static RequestPostProcessor secretaryToken(Member member) {
        return jwt().jwt(token -> token.subject(member.firebaseUid())
                        .claim("userId", member.identityId().toString())
                        .claim("tenantId", member.societyId().toString())
                        .claim("authorizationVersion", 1L)
                        .claim("membershipAuthorizationVersion", 1L)
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new SimpleGrantedAuthority(Role.SECRETARY.authority()));
    }

    private static RequestPostProcessor platformAdminToken(Member admin, UUID ownSociety) {
        return jwt().jwt(token -> {
                    token.subject(admin.firebaseUid())
                            .claim("userId", admin.identityId().toString())
                            .claim("authorizationVersion", 1L);
                    if (ownSociety == null) {
                        token.claim("roles", List.of(Role.PLATFORM_ADMIN.name()));
                    } else {
                        token.claim("tenantId", ownSociety.toString())
                                .claim("membershipAuthorizationVersion", 1L)
                                .claim("roles", List.of(Role.PLATFORM_ADMIN.name(), Role.SECRETARY.name()));
                    }
                })
                .authorities(ownSociety == null
                        ? new SimpleGrantedAuthority[] {new SimpleGrantedAuthority(Role.PLATFORM_ADMIN.authority())}
                        : new SimpleGrantedAuthority[] {
                            new SimpleGrantedAuthority(Role.PLATFORM_ADMIN.authority()),
                            new SimpleGrantedAuthority(Role.SECRETARY.authority())
                        });
    }

    /** A test identity; society and membership are set once it holds an approved membership. */
    private record Member(UUID identityId, String firebaseUid, UUID societyId, UUID membershipId) {}

    /**
     * Test-only endpoints that read tenant tables without any tenant filtering of their own, so the
     * results show exactly what the per-request binding and RLS allow.
     */
    @RestController
    static class TenantProbeController {

        private final JdbcTemplate jdbcTemplate;
        private final TransactionTemplate transactions;
        private final TenantSql tenantSql;

        TenantProbeController(
                JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager, TenantSql tenantSql) {
            this.jdbcTemplate = jdbcTemplate;
            this.transactions = new TransactionTemplate(transactionManager);
            this.tenantSql = tenantSql;
        }

        @GetMapping(PROBE + "/unfiltered")
        Map<String, Object> unfiltered() {
            return transactions.execute(transaction -> snapshot());
        }

        @GetMapping(PROBE + "/societies/{societyId}/memberships")
        Map<String, Object> forPathSociety(@PathVariable UUID societyId) {
            return transactions.execute(transaction -> {
                tenantSql.setTenant(societyId);
                return snapshot();
            });
        }

        @PostMapping(PROBE + "/memberships/query")
        Map<String, Object> forBodySociety(@RequestBody SocietyQuery query) {
            return transactions.execute(transaction -> {
                tenantSql.setTenant(query.societyId());
                return snapshot();
            });
        }

        private Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("pid", jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
            result.put("tenant", jdbcTemplate.queryForObject(
                    "SELECT coalesce(current_setting('app.tenant_id', true), '')", String.class));
            result.put("membershipIds", jdbcTemplate.queryForList("SELECT id FROM society_membership", UUID.class));
            result.put("societyIds", jdbcTemplate.queryForList("SELECT id FROM society", UUID.class));
            return result;
        }

        record SocietyQuery(UUID societyId) {}
    }

}
