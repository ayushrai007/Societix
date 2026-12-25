package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.ObjectMapper;

/** Acceptance-level SOC-105 coverage against PostgreSQL with forced row-level security. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FinancialStatementIT {

    private static final LocalDate FROM = LocalDate.of(2026, 2, 1);
    private static final LocalDate TO = LocalDate.of(2026, 2, 28);

    private static final List<String> STATEMENT_PATHS = List.of(
            "/api/v1/ledger/trial-balance",
            "/api/v1/ledger/reports/pnl",
            "/api/v1/ledger/reports/balance-sheet");
    private static final UUID PLATFORM_ADMIN_ID = UUID.fromString("5f0c3a8e-4d2b-4b8e-9a11-1c05a0f10105");
    private static final String PLATFORM_ADMIN_UID = "societix-soc105-platform-admin";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    FinancialStatementIT(
            MockMvc mockMvc, ObjectMapper objectMapper, DataSource dataSource, JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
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
    void trialBalanceEndpointReturnsEqualDebitAndCreditTotals() throws Exception {
        UUID tenant = societyWithLedger("Trial Court", 10_000, 2_500);

        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", member(tenant, "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("TRIAL_BALANCE"))
                .andExpect(jsonPath("$.from").value("2026-02-01"))
                .andExpect(jsonPath("$.to").value("2026-02-28"))
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500))
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.accounts[0].code").value("1000"))
                .andExpect(jsonPath("$.accounts[0].creditMinor").value(2_500))
                .andExpect(jsonPath("$.accounts[1].code").value("5000"))
                .andExpect(jsonPath("$.accounts[1].debitMinor").value(2_500));
    }

    @Test
    void profitAndLossAndBalanceSheetGenerateForDateRange() throws Exception {
        UUID tenant = societyWithLedger("Statements Court", 10_000, 2_500);
        RequestPostProcessor treasurer = member(tenant, "TREASURER");

        mockMvc.perform(statementGet("/api/v1/ledger/reports/pnl", treasurer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("INCOME_AND_EXPENDITURE"))
                .andExpect(jsonPath("$.income").isEmpty())
                .andExpect(jsonPath("$.expenses[0].code").value("5000"))
                .andExpect(jsonPath("$.totalIncomeMinor").value(0))
                .andExpect(jsonPath("$.totalExpensesMinor").value(2_500))
                .andExpect(jsonPath("$.surplusMinor").value(-2_500));

        mockMvc.perform(statementGet("/api/v1/ledger/reports/balance-sheet", treasurer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("BALANCE_SHEET"))
                .andExpect(jsonPath("$.assets[0].code").value("1000"))
                .andExpect(jsonPath("$.assets[0].openingBalanceMinor").value(10_000))
                .andExpect(jsonPath("$.assets[0].movementMinor").value(-2_500))
                .andExpect(jsonPath("$.assets[0].closingBalanceMinor").value(7_500))
                .andExpect(jsonPath("$.equity[0].code").value("RETAINED-SURPLUS"))
                .andExpect(jsonPath("$.equity[0].openingBalanceMinor").value(10_000))
                .andExpect(jsonPath("$.equity[0].movementMinor").value(-2_500))
                .andExpect(jsonPath("$.equity[0].closingBalanceMinor").value(7_500))
                .andExpect(jsonPath("$.totalAssetsMinor").value(7_500))
                .andExpect(jsonPath("$.totalLiabilitiesAndEquityMinor").value(7_500))
                .andExpect(jsonPath("$.balanced").value(true));
    }

    @Test
    void reportsAreReadOnlyAndTenantScoped() throws Exception {
        UUID tenantA = societyWithLedger("Tenant A Court", 10_000, 2_500);
        UUID tenantB = societyWithLedger("Tenant B Court", 90_000, 1_000);
        int tenantAEntriesBefore = entryCount(tenantA);
        int tenantBEntriesBefore = entryCount(tenantB);

        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", member(tenantA, "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500));
        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", member(tenantB, "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(1_000))
                .andExpect(jsonPath("$.totalCreditMinor").value(1_000));

        assertThat(entryCount(tenantA)).isEqualTo(tenantAEntriesBefore);
        assertThat(entryCount(tenantB)).isEqualTo(tenantBEntriesBefore);
        assertThat(entryCountVisibleTo(tenantA, tenantB)).isZero();

        mockMvc.perform(get("/api/v1/ledger/trial-balance")
                        .param("from", FROM.toString())
                        .param("to", TO.toString()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void memberOfTenantACannotReadTenantBStatements() throws Exception {
        UUID tenantA = societyWithLedger("Attacker Court", 10_000, 2_500);
        UUID tenantB = societyWithLedger("Victim Court", 90_000, 1_000);
        Member treasurerOfA = approvedMember(tenantA, "TREASURER");

        for (String path : STATEMENT_PATHS) {
            mockMvc.perform(statementGet(path, treasurerOfA.token(tenantB)))
                    .andExpect(status().isForbidden())
                    .andExpect(content().string(not(containsString("Minor"))));
        }

        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", treasurerOfA.token(tenantA))
                        .header("X-Tenant-Id", tenantB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500));
        mockMvc.perform(statementGet("/api/v1/ledger/reports/balance-sheet", treasurerOfA.token(tenantA))
                        .header("X-Tenant-Id", tenantB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAssetsMinor").value(7_500));
    }

    @Test
    void statementRequestsAreBoundToTheVerifiedTokenSocietyAndCannotBeRetargeted() throws Exception {
        UUID tenantA = societyWithLedger("Bound Court", 10_000, 2_500);
        UUID tenantB = societyWithLedger("Target Court", 90_000, 1_000);
        RequestPostProcessor treasurerOfA = member(tenantA, "TREASURER");
        String retargetingBody = "{\"tenantId\":\"" + tenantB + "\",\"societyId\":\"" + tenantB + "\"}";

        mockMvc.perform(retargeted("/api/v1/ledger/trial-balance", treasurerOfA, tenantB, retargetingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500));
        mockMvc.perform(retargeted("/api/v1/ledger/reports/pnl", treasurerOfA, tenantB, retargetingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalExpensesMinor").value(2_500));
        mockMvc.perform(retargeted("/api/v1/ledger/reports/balance-sheet", treasurerOfA, tenantB, retargetingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAssetsMinor").value(7_500));
    }

    @Test
    void onlyTreasurerSecretaryAndAuditorCanReadStatements() throws Exception {
        UUID tenant = societyWithLedger("Roles Court", 10_000, 2_500);

        for (String role : List.of("TREASURER", "SECRETARY", "AUDITOR")) {
            RequestPostProcessor reader = member(tenant, role);
            for (String path : STATEMENT_PATHS) {
                mockMvc.perform(statementGet(path, reader)).andExpect(status().isOk());
            }
        }
        for (String role : List.of("OWNER", "TENANT", "GUARD", "COMMITTEE_MEMBER")) {
            RequestPostProcessor denied = member(tenant, role);
            for (String path : STATEMENT_PATHS) {
                mockMvc.perform(statementGet(path, denied)).andExpect(status().isForbidden());
            }
        }
        for (String path : STATEMENT_PATHS) {
            mockMvc.perform(statementGet(path, platformAdminToken())).andExpect(status().isForbidden());
        }
    }

    @Test
    void reversedDateRangeReturnsProblemJson() throws Exception {
        UUID tenant = societyWithLedger("Date Court", 10_000, 2_500);

        mockMvc.perform(get("/api/v1/ledger/reports/pnl")
                        .with(member(tenant, "TREASURER"))
                        .param("from", "2026-03-01")
                        .param("to", "2026-02-28"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("https://errors.societix.dev/validation"))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-FINANCIAL-STATEMENT"));
    }

    private MockHttpServletRequestBuilder statementGet(String path, RequestPostProcessor token) {
        return get(path)
                .with(token)
                .param("from", FROM.toString())
                .param("to", TO.toString());
    }

    /** A statement request whose query parameters and body all name {@code otherTenant}. */
    private MockHttpServletRequestBuilder retargeted(
            String path, RequestPostProcessor token, UUID otherTenant, String body) {
        return statementGet(path, token)
                .param("tenantId", otherTenant.toString())
                .param("societyId", otherTenant.toString())
                .contentType("application/json")
                .content(body);
    }

    private RequestPostProcessor member(UUID tenant, String role) throws SQLException {
        return approvedMember(tenant, role).token(tenant);
    }

    private Member approvedMember(UUID tenant, String role) throws SQLException {
        UUID identity = UUID.randomUUID();
        String firebaseUid = "soc105-" + identity;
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
                            (id, tenant_id, identity_id, display_name, membership_type, status, roles, authorization_version)
                        VALUES (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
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
                VALUES (?, ?, ?, 'SOC-105 test posting', 'TEST', ?, ?, ?, 'test')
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
