package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.data.SocietyRepository;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * SOC-10 acceptance tests against the real PostgreSQL Testcontainer.
 *
 * <p>Every database check here goes through the application's own datasource, which connects as
 * the runtime role (not a superuser, no BYPASSRLS, not the table owner). No test switches role,
 * so the isolation they prove is the isolation the running application gets.
 *
 * <ul>
 *   <li>"can create a society via an admin endpoint" — {@link #adminCanCreateSocietyViaEndpoint()}</li>
 *   <li>"society has id, name, address, state" — {@link #createdSocietyContainsIdNameAddressAndState()}</li>
 *   <li>"invalid input uses problem+json" — {@link #invalidSocietyRequestReturnsProblemJson()}</li>
 *   <li>"society A cannot read society B" — {@link #societyRowsAreIsolatedByTenantRls()}</li>
 *   <li>"society A cannot write society B" — {@link #societyCannotWriteAnotherTenantsRow()}</li>
 *   <li>"a query without tenant context fails closed for the application's runtime role" —
 *       {@link #untenantedQueryFailsClosedForTheApplicationRuntimeRole()}</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SocietyOnboardingIT {

    private static final UUID PLATFORM_ADMIN_ID = UUID.fromString("8db74fbb-b015-40d4-818c-0f4ab3524e1b");
    private static final String PLATFORM_ADMIN_UID = "societix-it-platform-admin";

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final DataSource dataSource;
    private final SocietyRepository societies;

    @Autowired
    SocietyOnboardingIT(
            MockMvc mockMvc, JdbcTemplate jdbcTemplate, DataSource dataSource, SocietyRepository societies) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.dataSource = dataSource;
        this.societies = societies;
    }

    @BeforeEach
    void ensureCurrentPlatformAdminExists() {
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

    @Test
    void adminCanCreateSocietyViaEndpoint() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("""
                                {"name":"Maple Residency","address":"12 MG Road, Pune","state":"MH"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.matchesPattern("/api/v1/societies/[0-9a-f-]+")));
    }

    @Test
    void createdSocietyContainsIdNameAddressAndState() throws Exception {
        String response = mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("""
                                {"name":"Lakeview Heights","address":"88 Residency Road, Bengaluru","state":"KA"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.name").value("Lakeview Heights"))
                .andExpect(jsonPath("$.address").value("88 Residency Road, Bengaluru"))
                .andExpect(jsonPath("$.state").value("KA"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        UUID id = responseId(response);
        assertThat(countAsTenant(
                        id,
                        "select count(*) from society where id = '" + id
                                + "' and name = 'Lakeview Heights' and address = '88 Residency Road, Bengaluru'"
                                + " and state = 'KA'"))
                .isEqualTo(1);
    }

    @Test
    void aSocietyStoresItsTimeZoneAndDefaultsToKolkata() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("""
                                {"name":"Harbour View","address":"3 Marine Drive, Mumbai","state":"MH"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.timezone").value("Asia/Kolkata"));
        String response = mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("""
                                {"name":"Gulf Towers","address":"9 Creek Road, Dubai","state":"DU",
                                 "timezone":"Asia/Dubai"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.timezone").value("Asia/Dubai"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        UUID id = responseId(response);
        assertThat(countAsTenant(id, "select count(*) from society where id = '" + id + "' and timezone = 'Asia/Dubai'"))
                .isEqualTo(1);
    }

    @Test
    void anUnknownOrFixedOffsetTimeZoneIsRejected() throws Exception {
        for (String timezone : java.util.List.of("Mars/Olympus", "+05:30", "UTC", "IST")) {
            mockMvc.perform(post("/api/v1/societies")
                            .with(platformAdminToken())
                            .contentType("application/json")
                            .content("{\"name\":\"Bad Zone\",\"address\":\"1 Road\",\"state\":\"MH\",\"timezone\":\""
                                    + timezone + "\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
    }

    @Test
    void invalidSocietyRequestReturnsProblemJson() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("""
                                {"name":"","address":"","state":"Maharashtra"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("https://errors.societix.dev/validation"))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.errors").isArray());
    }

    @Test
    void accountingPeriodModeIsOptionalAndValidated() throws Exception {
        String request = "{\"name\":\"Period Mode Society\",\"address\":\"1 Test Road\",\"state\":\"MH\"%s}";
        for (String[] choice : new String[][] {
            {"", "MONTHLY"}, {",\"accountingPeriodMode\":null", "MONTHLY"}, {",\"accountingPeriodMode\":\"ANNUAL\"", "ANNUAL"}
        }) {
            String response = mockMvc.perform(post("/api/v1/societies")
                            .with(platformAdminToken())
                            .contentType("application/json")
                            .content(request.formatted(choice[0])))
                    .andExpect(status().isCreated())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(countAsTenant(
                            responseId(response),
                            "select count(*) from accounting_period_policy where mode = '" + choice[1] + "'"))
                    .isEqualTo(1);
        }

        mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content(request.formatted(",\"accountingPeriodMode\":\"WEEKLY\"")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
    }

    @Test
    void callerControlledAdminRoleHeaderDoesNotAuthorizeSocietyCreation() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .header("X-Admin-Role", "PLATFORM_ADMIN")
                        .contentType("application/json")
                        .content("""
                                {"name":"Spoofed Society","address":"No access","state":"MH"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void malformedBearerTokenDoesNotAuthorizeSocietyCreation() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .header("Authorization", "Bearer not-a-valid-jwt")
                        .contentType("application/json")
                        .content("""
                                {"name":"Invalid Token Society","address":"No access","state":"MH"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatedNonPlatformAdminCannotCreateSociety() throws Exception {
        mockMvc.perform(post("/api/v1/societies")
                        .with(jwt().jwt(token -> token
                                .subject("societix-it-resident")
                                .claim("userId", UUID.randomUUID().toString())
                                .claim("authorizationVersion", 1)
                                .claim("roles", java.util.List.of("OWNER")))
                                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                                        "ROLE_OWNER")))
                        .header("X-Admin-Role", "PLATFORM_ADMIN")
                        .contentType("application/json")
                        .content("""
                                {"name":"Unauthorized Society","address":"No access","state":"MH"}
                                """))
                .andExpect(status().isForbidden());
    }

    @Test
    void societyRowsAreIsolatedByTenantRls() throws Exception {
        UUID societyA = createSociety("Aster Court", "1 A Road, Mumbai", "MH");
        UUID societyB = createSociety("Birch Court", "2 B Road, Mumbai", "MH");

        Integer visibleFromA = countAsTenant(societyA, "select count(*) from society");
        Integer otherTenantFromA = countAsTenant(societyA, "select count(*) from society where id = '" + societyB + "'");
        Integer visibleWithoutTenant = countAsTenant(null, "select count(*) from society");
        Integer visibleWithInvalidTenant = countAsTenant("not-a-uuid", "select count(*) from society");

        assertThat(visibleFromA).isEqualTo(1);
        assertThat(otherTenantFromA).isZero();
        assertThat(visibleWithoutTenant).isZero();
        assertThat(visibleWithInvalidTenant).isZero();
    }

    @Test
    void societyCannotWriteAnotherTenantsRow() throws Exception {
        UUID societyA = createSociety("Cedar Court", "3 C Road, Mumbai", "MH");
        UUID societyB = UUID.randomUUID();

        assertThatThrownBy(() -> executeAsTenant(
                        societyA,
                        "insert into society (id, tenant_id, name, address, state) values ('"
                                + societyB
                                + "', '"
                                + societyB
                                + "', 'Dahlia Court', '4 D Road, Mumbai', 'MH')"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("row-level security policy");

        // Tenant B's own context would see the row if the insert had been persisted.
        assertThat(countAsTenant(societyB, "select count(*) from society where id = '" + societyB + "'"))
                .isZero();
    }

    @Test
    void untenantedQueryFailsClosedForTheApplicationRuntimeRole() throws Exception {
        UUID societyA = createSociety("Elm Court", "5 E Road, Mumbai", "MH");
        UUID societyB = createSociety("Fir Court", "6 F Road, Mumbai", "MH");

        // The application's datasource really is the restricted runtime role, so RLS applies to it.
        Map<String, Object> role = jdbcTemplate.queryForMap("""
                select current_user as name, r.rolsuper, r.rolbypassrls,
                       (select tableowner from pg_tables where tablename = 'society') as society_owner
                from pg_roles r
                where r.rolname = current_user
                """);
        assertThat(role).containsEntry("name", TestcontainersConfiguration.APP_RUNTIME_ROLE);
        assertThat(role).containsEntry("rolsuper", false);
        assertThat(role).containsEntry("rolbypassrls", false);
        assertThat(role.get("society_owner")).isNotEqualTo(TestcontainersConfiguration.APP_RUNTIME_ROLE);

        // Both rows exist and each is visible to its own tenant ...
        assertThat(countAsTenant(societyA, "select count(*) from society where id = '" + societyA + "'"))
                .isEqualTo(1);
        assertThat(countAsTenant(societyB, "select count(*) from society where id = '" + societyB + "'"))
                .isEqualTo(1);

        // ... but the application's queries with no tenant context see nothing at all.
        assertThat(jdbcTemplate.queryForObject("select count(*) from society", Integer.class)).isZero();
        assertThat(societies.findAll()).isEmpty();
        assertThat(societies.findById(societyA)).isEmpty();
        assertThat(societies.count()).isZero();
    }

    private UUID createSociety(String name, String address, String state) throws Exception {
        String response = mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("{\"name\":\"" + name + "\",\"address\":\"" + address + "\",\"state\":\"" + state + "\"}"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return responseId(response);
    }

    private UUID responseId(String response) {
        return UUID.fromString(response.replaceFirst(".*\\\"id\\\":\\\"([^\\\"]+)\\\".*", "$1"));
    }

    // ---- SOC-54: GET /api/v1/societies/{id} --------------------------------------------------------

    @Test
    void platformAdminCanReadAnySociety() throws Exception {
        UUID id = createdSociety("Admin Read");
        mockMvc.perform(get("/api/v1/societies/" + id).with(platformAdminToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.name").value(org.hamcrest.Matchers.startsWith("Admin Read")))
                .andExpect(jsonPath("$.state").value("MH"));
    }

    @Test
    void memberCanReadOwnSocietyOnly() throws Exception {
        UUID own = createdSociety("Member Own");
        UUID other = createdSociety("Member Other");
        UUID identity = approvedMember(own);

        mockMvc.perform(get("/api/v1/societies/" + own).with(memberToken(identity, own)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(own.toString()));
        // Another society that exists answers exactly like one that does not.
        mockMvc.perform(get("/api/v1/societies/" + other).with(memberToken(identity, own)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"));
        mockMvc.perform(get("/api/v1/societies/" + UUID.randomUUID()).with(memberToken(identity, own)))
                .andExpect(status().isNotFound());
    }

    @Test
    void unknownSocietyIsNotFoundForPlatformAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/societies/" + UUID.randomUUID()).with(platformAdminToken()))
                .andExpect(status().isNotFound());
    }

    @Test
    void anonymousCallerCannotReadASociety() throws Exception {
        mockMvc.perform(get("/api/v1/societies/" + UUID.randomUUID())).andExpect(status().isUnauthorized());
    }

    private UUID createdSociety(String name) throws Exception {
        // The Location of this 201 is followed by LocationFollower for every test that creates one.
        String response = mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("{\"name\":\"" + name + " " + UUID.randomUUID() + "\",\"address\":\"1 Test Road\","
                                + "\"state\":\"MH\"}"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return responseId(response);
    }

    /** An approved resident of {@code societyId}; returns the identity id the token carries. */
    private UUID approvedMember(UUID societyId) throws Exception {
        UUID identity = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, decode('00', 'hex'))",
                identity,
                "soc54-" + identity);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            setTenant(statement, societyId);
            statement.execute("INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, status, "
                    + "roles, authorization_version) VALUES ('" + UUID.randomUUID() + "', '" + societyId + "', '"
                    + identity + "', 'RESIDENT', 'APPROVED', '[\"OWNER\"]'::jsonb, 1)");
            connection.commit();
        }
        return identity;
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor memberToken(
            UUID identity, UUID societyId) {
        return jwt().jwt(token -> token
                        .subject("soc54-" + identity)
                        .claim("userId", identity.toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", 1L)
                        .claim("membershipAuthorizationVersion", 1L)
                        .claim("roles", java.util.List.of("OWNER")))
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_OWNER"));
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor platformAdminToken() {
        return jwt().jwt(token -> token
                        .subject(PLATFORM_ADMIN_UID)
                        .claim("userId", PLATFORM_ADMIN_ID.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", java.util.List.of("PLATFORM_ADMIN")))
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        "ROLE_PLATFORM_ADMIN"));
    }

    /** Runs a count query on an application connection, inside a transaction scoped to {@code tenantId}. */
    private Integer countAsTenant(Object tenantId, String query) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                setTenant(statement, tenantId);
                try (var result = statement.executeQuery(query)) {
                    result.next();
                    return result.getInt(1);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    /** Runs a write on an application connection, inside a transaction scoped to {@code tenantId}. */
    private void executeAsTenant(UUID tenantId, String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                setTenant(statement, tenantId);
                statement.executeUpdate(sql);
                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    private void setTenant(Statement statement, Object tenantId) throws SQLException {
        String value = tenantId == null ? "" : tenantId.toString();
        statement.execute("select set_config('app.tenant_id', '" + value + "', true)");
    }
}
