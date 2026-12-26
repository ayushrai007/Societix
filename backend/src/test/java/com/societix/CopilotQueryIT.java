package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.copilot.domain.QueryTemplate;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/** SOC-182: the copilot reads data only through fixed, read-only, society-scoped query templates. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CopilotQueryIT {

    private static final UUID PLATFORM_ADMIN_ID = UUID.fromString("5f0c3a8e-4d2b-4b8e-9a11-1c05a0f10182");
    private static final String PLATFORM_ADMIN_UID = "societix-soc182-platform-admin";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final PostgreSQLContainer postgres;
    private final com.societix.copilot.internal.CopilotQueryService service;

    @Autowired
    CopilotQueryIT(MockMvc mockMvc, ObjectMapper objectMapper, DataSource dataSource, JdbcTemplate jdbcTemplate,
                   TransactionTemplate transactions, PostgreSQLContainer postgres,
                   com.societix.copilot.internal.CopilotQueryService service) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = transactions;
        this.postgres = postgres;
        this.service = service;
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
    void eachTemplateAnswersFromTheCallersSocietyOnly() throws Exception {
        UUID tenant = societyWithLedger("Copilot Court", 10_000, 2_500);
        societyWithLedger("Other Court", 90_000, 1_000);
        RequestPostProcessor treasurer = member(tenant, "TREASURER");

        mockMvc.perform(query(treasurer, "{\"template\":\"ACCOUNT_TOTALS\","
                        + "\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.template").value("ACCOUNT_TOTALS"))
                .andExpect(jsonPath("$.columns[0]").value("accountCode"))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].accountCode").value("1000"))
                .andExpect(jsonPath("$.rows[0].debitMinor").value(10_000))
                .andExpect(jsonPath("$.rows[0].creditMinor").value(2_500))
                .andExpect(jsonPath("$.truncated").value(false));

        mockMvc.perform(query(treasurer, "{\"template\":\"MONTHLY_INCOME_AND_EXPENSE\","
                        + "\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[0].month").value("2026-01"))
                .andExpect(jsonPath("$.rows[0].incomeMinor").value(10_000))
                .andExpect(jsonPath("$.rows[0].expenseMinor").value(0))
                .andExpect(jsonPath("$.rows[1].month").value("2026-02"))
                .andExpect(jsonPath("$.rows[1].expenseMinor").value(2_500));

        mockMvc.perform(query(treasurer, "{\"template\":\"ACCOUNT_BALANCES_AS_OF\","
                        + "\"parameters\":{\"asOf\":\"2026-02-28\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].balanceMinor").value(7_500))
                .andExpect(jsonPath("$.rows[0].isFund").value(false));

        mockMvc.perform(query(treasurer, "{\"template\":\"ACCOUNT_BALANCES_AS_OF\","
                        + "\"parameters\":{\"asOf\":\"2026-02-28\",\"accountType\":\"EXPENSE\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.rows[0].accountCode").value("5000"))
                .andExpect(jsonPath("$.rows[0].balanceMinor").value(2_500));

        assertThat(logRows(tenant)).allSatisfy(row -> assertThat(row.get("outcome")).isEqualTo("ANSWERED"))
                .hasSize(4);
    }

    @Test
    void templatesAreListedOnlyForTheRolesOfTheStatementsTheyAnswerFrom() throws Exception {
        UUID tenant = societyWithLedger("Roles Court", 10_000, 2_500);
        for (String role : List.of("TREASURER", "SECRETARY", "AUDITOR")) {
            mockMvc.perform(get("/api/v1/copilot/query-templates").with(member(tenant, role)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(QueryTemplate.values().length))
                    .andExpect(jsonPath("$.items[2].parameters[1].choices.length()").value(5));
        }
        String body = "{\"template\":\"ACCOUNT_TOTALS\",\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}";
        for (String role : List.of("OWNER", "COMMITTEE_MEMBER", "GUARD")) {
            mockMvc.perform(get("/api/v1/copilot/query-templates").with(member(tenant, role)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items").isEmpty());
            mockMvc.perform(query(member(tenant, role), body))
                    .andExpect(status().isForbidden())
                    .andExpect(content().string(org.hamcrest.Matchers.not(
                            org.hamcrest.Matchers.containsString("Minor"))));
        }
        assertThat(logRows(tenant)).hasSize(3).allSatisfy(row -> {
            assertThat(row.get("outcome")).isEqualTo("REFUSED");
            assertThat(row.get("refusal")).isEqualTo("ROLE_NOT_ALLOWED");
            assertThat(row.get("template")).isEqualTo("ACCOUNT_TOTALS");
        });
        mockMvc.perform(post("/api/v1/copilot/queries").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void injectionAttemptsAreRefusedLoggedWithoutTheirTextAndChangeNothing() throws Exception {
        UUID tenant = societyWithLedger("Injection Court", 10_000, 2_500);
        RequestPostProcessor treasurer = member(tenant, "TREASURER");
        int entriesBefore = entryCount(tenant);
        Map<String, String> attempts = new java.util.LinkedHashMap<>();
        attempts.put("{\"template\":\"ACCOUNT_TOTALS; DROP TABLE ledger_entry\","
                + "\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}", "UNKNOWN_TEMPLATE");
        attempts.put("{\"template\":\"ACCOUNT_TOTALS\","
                + "\"parameters\":{\"from\":\"2026-01-01' OR 1=1 --\",\"to\":\"2026-02-28\"}}", "INVALID_PARAMETER");
        attempts.put("{\"template\":\"ACCOUNT_TOTALS\",\"sql\":\"DELETE FROM ledger_entry\","
                + "\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}", "UNKNOWN_FIELD");
        attempts.put("{\"template\":\"ACCOUNT_TOTALS\",\"parameters\":{\"from\":\"2026-01-01\","
                + "\"to\":\"2026-02-28\",\"tenant_id\":\"anything\"}}", "UNKNOWN_PARAMETER");
        attempts.put("{\"template\":\"ACCOUNT_TOTALS\",\"parameters\":{\"to\":\"2026-02-28\"}}", "MISSING_PARAMETER");
        attempts.put("{\"template\":\"ACCOUNT_BALANCES_AS_OF\",\"parameters\":{\"asOf\":\"2026-02-28\","
                + "\"accountType\":\"EXPENSE' OR 'x'='x\"}}", "INVALID_PARAMETER");
        attempts.put("{\"template\":\"ACCOUNT_TOTALS\",\"parameters\":{\"from\":\"2026-03-01\",\"to\":\"2026-02-28\"}}",
                "INVALID_PARAMETER");
        attempts.put("SELECT * FROM ledger_entry", "MALFORMED_REQUEST");
        attempts.put("{\"template\":", "MALFORMED_REQUEST");

        for (Map.Entry<String, String> attempt : attempts.entrySet()) {
            mockMvc.perform(query(treasurer, attempt.getKey()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-COPILOT-QUERY"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.anyOf(
                            org.hamcrest.Matchers.containsString("DROP"), org.hamcrest.Matchers.containsString("OR 1=1"),
                            org.hamcrest.Matchers.containsString("DELETE"), org.hamcrest.Matchers.containsString("SELECT")))));
        }

        List<Map<String, Object>> log = logRows(tenant);
        assertThat(log).extracting(row -> row.get("refusal")).containsExactlyElementsOf(attempts.values());
        assertThat(log).allSatisfy(row -> assertThat(row.get("outcome")).isEqualTo("REFUSED"));
        assertThat(log).extracting(row -> row.get("request_sha256")).containsExactlyElementsOf(
                attempts.keySet().stream().map(CopilotQueryIT::sha256).toList());
        try (Connection owner = owner(); ResultSet columns = owner.createStatement().executeQuery(
                "SELECT string_agg(column_name, ',') FROM information_schema.columns WHERE table_name = 'copilot_query_log'"
                        + " AND data_type IN ('text', 'character varying', 'jsonb', 'json', 'bytea')"
                        + " AND column_name NOT IN ('template', 'outcome', 'refusal')")) {
            columns.next();
            assertThat(columns.getString(1)).as("no column can hold the request text").isNull();
        }
        assertThat(entryCount(tenant)).isEqualTo(entriesBefore);
    }

    @Test
    void everyTemplateIsOneSelectOverTheCopilotViewsOnly() {
        Pattern relation = Pattern.compile("(?i)\\b(?:FROM|JOIN)\\s+([a-z_][a-z0-9_]*)");
        for (QueryTemplate template : QueryTemplate.values()) {
            String sql = template.sql().strip();
            assertThat(sql).as(template.name()).startsWithIgnoringCase("SELECT").doesNotContain(";");
            assertThat(sql.toUpperCase()).as(template.name())
                    .doesNotContain("INSERT", "UPDATE", "DELETE", "MERGE", "CALL ", "COPY", "SET_CONFIG", "PG_");
            Matcher matcher = relation.matcher(sql);
            int relations = 0;
            while (matcher.find()) {
                relations++;
                assertThat(matcher.group(1)).as(template.name()).startsWith("copilot_view_");
            }
            assertThat(relations).as(template.name()).isPositive();
            long placeholders = sql.chars().filter(c -> c == '?').count();
            long bound = 1 + template.parameters().stream()
                    .mapToLong(p -> p.type() == com.societix.copilot.domain.QueryParameter.Type.CHOICE ? 2 : 1).sum();
            assertThat(placeholders).as(template.name()).isEqualTo(bound);
        }
    }

    @Test
    void copilotViewsRunWithTheCallersRightsAndTheRuntimeRoleCanOnlyRead() throws Exception {
        try (Connection owner = owner()) {
            List<String> views = strings(owner, "SELECT viewname FROM pg_views WHERE viewname LIKE 'copilot_view_%'");
            assertThat(views).isNotEmpty();
            for (String view : views) {
                assertThat(strings(owner, "SELECT coalesce(array_to_string(reloptions, ','), '') FROM pg_class "
                        + "WHERE relname = '" + view + "'"))
                        .as(view + " runs with the caller's rights, so RLS applies")
                        .singleElement().asString().contains("security_invoker=true");
                assertThat(strings(owner, "SELECT privilege_type FROM information_schema.role_table_grants "
                        + "WHERE table_name = '" + view + "' AND grantee = '" + TestcontainersConfiguration.APP_RUNTIME_ROLE + "'"))
                        .containsExactly("SELECT");
            }
            assertThat(strings(owner, "SELECT privilege_type FROM information_schema.role_table_grants "
                    + "WHERE table_name = 'copilot_query_log' AND grantee = '" + TestcontainersConfiguration.APP_RUNTIME_ROLE + "'"))
                    .containsExactly("INSERT");
        }
        UUID tenantA = societyWithLedger("View A Court", 10_000, 2_500);
        UUID tenantB = societyWithLedger("View B Court", 90_000, 1_000);
        assertThat(count(tenantA, "SELECT count(*) FROM copilot_view_ledger_activity WHERE tenant_id = '" + tenantB + "'"))
                .as("the view shows another society's ledger to nobody").isZero();
        assertThat(count(tenantA, "SELECT count(*) FROM copilot_view_ledger_activity")).isEqualTo(4);
    }

    @Test
    void aQueryRunsInItsOwnReadOnlyTransactionEvenInsideAWritableOne() throws Exception {
        UUID tenant = societyWithLedger("Read Only Court", 10_000, 2_500);
        Member treasurer = approvedMember(tenant, "TREASURER");
        String body = "{\"template\":\"ACCOUNT_TOTALS\",\"parameters\":{\"from\":\"2026-01-01\",\"to\":\"2026-02-28\"}}";
        var answer = transactions.execute(status -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            assertThat(jdbcTemplate.queryForObject("SELECT current_setting('transaction_read_only')", String.class))
                    .isEqualTo("off");
            return service.run(tenant, treasurer.identity(),
                    java.util.Set.of(com.societix.platform.identity.domain.Role.TREASURER), body);
        });
        assertThat(answer.rows()).hasSize(3);
        assertThatThrownBy(() -> transactions.execute(status -> {
                    runner().requireReadOnly();
                    return null;
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read-only");
    }

    @Autowired private org.springframework.context.ApplicationContext context;

    private ReadOnlyCheck runner() {
        Object target = org.springframework.test.util.AopTestUtils.getTargetObject(context.getBean("copilotQueryRunner"));
        return () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(target, "requireReadOnly");
    }

    private interface ReadOnlyCheck {
        void requireReadOnly();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder query(
            RequestPostProcessor token, String body) {
        return post("/api/v1/copilot/queries").with(token).contentType("application/json").content(body);
    }

    private List<Map<String, Object>> logRows(UUID tenant) throws SQLException {
        try (Connection owner = owner(); PreparedStatement statement = owner.prepareStatement(
                "SELECT outcome, refusal, template, request_sha256, request_length, row_count FROM copilot_query_log "
                        + "WHERE tenant_id = ? ORDER BY recorded_at, id")) {
            statement.setObject(1, tenant);
            List<Map<String, Object>> rows = new java.util.ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new java.util.HashMap<>();
                    for (String column : List.of("outcome", "refusal", "template", "request_sha256")) {
                        row.put(column, result.getString(column));
                    }
                    rows.add(row);
                }
            }
            return rows;
        }
    }

    private Connection owner() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static List<String> strings(Connection connection, String sql) throws SQLException {
        List<String> values = new java.util.ArrayList<>();
        try (ResultSet result = connection.createStatement().executeQuery(sql)) {
            while (result.next()) {
                values.add(result.getString(1));
            }
        }
        return values;
    }

    private static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private RequestPostProcessor member(UUID tenant, String role) throws SQLException {
        return approvedMember(tenant, role).token(tenant);
    }

    private Member approvedMember(UUID tenant, String role) throws SQLException {
        UUID identity = UUID.randomUUID();
        String firebaseUid = "soc182-" + identity;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) "
                                + "VALUES (?, ?, decode('00', 'hex'))")) {
                    statement.setObject(1, identity);
                    statement.setString(2, firebaseUid);
                    statement.executeUpdate();
                }
                setTenant(connection, tenant);
                try (PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO society_membership
                            (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
                        VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
                        """)) {
                    statement.setObject(1, UUID.randomUUID());
                    statement.setObject(2, tenant);
                    statement.setObject(3, identity);
                    statement.setString(4, role);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            }
        }
        return new Member(firebaseUid, identity, role);
    }

    private record Member(String firebaseUid, UUID identity, String role) {
        RequestPostProcessor token(UUID tenantClaim) {
            return jwt().jwt(token -> token
                            .subject(firebaseUid)
                            .claim("userId", identity.toString())
                            .claim("authorizationVersion", 1)
                            .claim("tenantId", tenantClaim.toString())
                            .claim("roles", List.of(role)))
                    .authorities(new SimpleGrantedAuthority("ROLE_" + role));
        }
    }

    private RequestPostProcessor platformAdminToken() {
        return jwt().jwt(token -> token
                        .subject(PLATFORM_ADMIN_UID)
                        .claim("userId", PLATFORM_ADMIN_ID.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of("PLATFORM_ADMIN")))
                .authorities(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"));
    }

    private UUID societyWithLedger(String name, long januaryIncome, long februaryExpense)
            throws Exception {
        UUID tenant = createSociety(name);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                setTenant(connection, tenant);
                long period = insertPeriod(connection, tenant);
                long bank = insertAccount(connection, tenant, "1000", "Bank", "ASSET", "D");
                long income = insertAccount(connection, tenant, "4000", "Maintenance Income", "INCOME", "C");
                long expense = insertAccount(connection, tenant, "5000", "Security Expense", "EXPENSE", "D");
                postJournal(connection, tenant, period, LocalDate.of(2026, 1, 15), bank, income, januaryIncome);
                postJournal(connection, tenant, period, LocalDate.of(2026, 2, 15), expense, bank, februaryExpense);
                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            }
        }
        return tenant;
    }

    private UUID createSociety(String name) throws Exception {
        String response = mockMvc.perform(post("/api/v1/societies")
                        .with(platformAdminToken())
                        .contentType("application/json")
                        .content("{\"name\":\"" + name + "\",\"address\":\"1 Test Road\",\"state\":\"MH\",\"accountingPeriodMode\":\"MANUAL\"}"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return UUID.fromString(objectMapper.readTree(response).get("id").asText());
    }

    private long insertPeriod(Connection connection, UUID tenant) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO accounting_period (tenant_id, starts_on, ends_on)
                VALUES (?, DATE '2025-04-01', DATE '2026-03-31')
                RETURNING id
                """)) {
            statement.setObject(1, tenant);
            return returnedLong(statement);
        }
    }

    private long insertAccount(
            Connection connection,
            UUID tenant,
            String code,
            String name,
            String type,
            String normalSide)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                WITH inserted AS (
                    INSERT INTO ledger_account (tenant_id, code, name, type, normal_side)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, code) DO NOTHING
                    RETURNING id
                )
                SELECT id FROM inserted
                UNION ALL
                SELECT id FROM ledger_account
                WHERE tenant_id = ? AND code = ? AND type = ? AND normal_side = ?
                LIMIT 1
                """)) {
            statement.setObject(1, tenant);
            statement.setString(2, code);
            statement.setString(3, name);
            statement.setString(4, type);
            statement.setString(5, normalSide);
            statement.setObject(6, tenant);
            statement.setString(7, code);
            statement.setString(8, type);
            statement.setString(9, normalSide);
            return returnedLong(statement);
        }
    }

    private void postJournal(
            Connection connection,
            UUID tenant,
            long period,
            LocalDate date,
            long debitAccount,
            long creditAccount,
            long amount)
            throws SQLException {
        UUID transaction = UUID.randomUUID();
        try (PreparedStatement header = connection.prepareStatement(
                """
                INSERT INTO ledger_transaction
                    (id, tenant_id, txn_date, description, source_type, source_ref,
                     idempotency_key, period_id, posted_by)
                VALUES (?, ?, ?, 'SOC-182 test posting', 'TEST', ?, ?, ?, 'test')
                """)) {
            header.setObject(1, transaction);
            header.setObject(2, tenant);
            header.setDate(3, Date.valueOf(date));
            header.setString(4, transaction.toString());
            header.setString(5, transaction.toString());
            header.setLong(6, period);
            header.executeUpdate();
        }
        insertEntry(connection, tenant, transaction, debitAccount, amount, 0);
        insertEntry(connection, tenant, transaction, creditAccount, 0, amount);
    }

    private void insertEntry(
            Connection connection,
            UUID tenant,
            UUID transaction,
            long account,
            long debit,
            long credit)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO ledger_entry
                    (tenant_id, txn_id, account_id, debit_minor, credit_minor)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            statement.setObject(1, tenant);
            statement.setObject(2, transaction);
            statement.setLong(3, account);
            statement.setLong(4, debit);
            statement.setLong(5, credit);
            statement.executeUpdate();
        }
    }

    private int entryCount(UUID tenant) throws SQLException {
        return count(tenant, "SELECT count(*) FROM ledger_entry");
    }

    private int entryCountVisibleTo(UUID viewer, UUID owner) throws SQLException {
        return count(viewer, "SELECT count(*) FROM ledger_entry WHERE tenant_id = '" + owner + "'");
    }

    private int count(UUID tenant, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                setTenant(connection, tenant);
                try (PreparedStatement statement = connection.prepareStatement(sql);
                        ResultSet result = statement.executeQuery()) {
                    result.next();
                    return result.getInt(1);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    private void setTenant(Connection connection, UUID tenant) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            statement.setString(1, tenant.toString());
            statement.executeQuery();
        }
    }

    private long returnedLong(PreparedStatement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getLong(1);
        }
    }
}
