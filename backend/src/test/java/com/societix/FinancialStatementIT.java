package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/** Acceptance-level SOC-105 coverage against PostgreSQL with forced row-level security. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FinancialStatementIT {

    private static final LocalDate FROM = LocalDate.of(2026, 2, 1);
    private static final LocalDate TO = LocalDate.of(2026, 2, 28);

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final DataSource dataSource;

    @Autowired
    FinancialStatementIT(MockMvc mockMvc, ObjectMapper objectMapper, DataSource dataSource) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.dataSource = dataSource;
    }

    @Test
    void trialBalanceEndpointReturnsEqualDebitAndCreditTotals() throws Exception {
        UUID tenant = societyWithLedger("Trial Court", 10_000, 2_500);

        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", tenant))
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

        mockMvc.perform(statementGet("/api/v1/ledger/reports/pnl", tenant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("PROFIT_AND_LOSS"))
                .andExpect(jsonPath("$.income").isEmpty())
                .andExpect(jsonPath("$.expenses[0].code").value("5000"))
                .andExpect(jsonPath("$.totalIncomeMinor").value(0))
                .andExpect(jsonPath("$.totalExpensesMinor").value(2_500))
                .andExpect(jsonPath("$.surplusMinor").value(-2_500));

        mockMvc.perform(statementGet("/api/v1/ledger/reports/balance-sheet", tenant))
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

        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", tenantA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500));
        mockMvc.perform(statementGet("/api/v1/ledger/trial-balance", tenantB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDebitMinor").value(1_000))
                .andExpect(jsonPath("$.totalCreditMinor").value(1_000));

        assertThat(entryCount(tenantA)).isEqualTo(tenantAEntriesBefore);
        assertThat(entryCount(tenantB)).isEqualTo(tenantBEntriesBefore);
        assertThat(entryCountVisibleTo(tenantA, tenantB)).isZero();

        mockMvc.perform(get("/api/v1/ledger/trial-balance")
                        .param("from", FROM.toString())
                        .param("to", TO.toString()))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/ledger/trial-balance")
                        .header("X-Tenant-Id", "not-a-uuid")
                        .param("from", FROM.toString())
                        .param("to", TO.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-400-FINANCIAL-STATEMENT"));
    }

    @Test
    void reversedDateRangeReturnsProblemJson() throws Exception {
        UUID tenant = societyWithLedger("Date Court", 10_000, 2_500);

        mockMvc.perform(get("/api/v1/ledger/reports/pnl")
                        .header("X-Tenant-Id", tenant)
                        .param("from", "2026-03-01")
                        .param("to", "2026-02-28"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("https://errors.societix.dev/financial-statement-request"))
                .andExpect(jsonPath("$.code").value("SOC-400-FINANCIAL-STATEMENT"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder statementGet(
            String path, UUID tenant) {
        return get(path)
                .header("X-Tenant-Id", tenant)
                .param("from", FROM.toString())
                .param("to", TO.toString());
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
                        .header("X-Admin-Role", "PLATFORM_ADMIN")
                        .contentType("application/json")
                        .content("{\"name\":\"" + name + "\",\"address\":\"1 Test Road\",\"state\":\"MH\"}"))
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
                VALUES (?, DATE '2026-01-01', DATE '2026-12-31')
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
                INSERT INTO ledger_account (tenant_id, code, name, type, normal_side)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """)) {
            statement.setObject(1, tenant);
            statement.setString(2, code);
            statement.setString(3, name);
            statement.setString(4, type);
            statement.setString(5, normalSide);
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
