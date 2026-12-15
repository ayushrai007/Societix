package com.societix.treasury.data;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.PeriodOrigin;
import com.societix.treasury.domain.PeriodStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Accounting periods, period modes and the append-only period history. Row-level security scopes every query. */
@Repository
public class AccountingPeriodRepository {

    private static final String COLUMNS = """
            id, starts_on, ends_on, financial_year_start, status, origin,
            closing_started_by, closing_started_at, closed_by, closed_at
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final RowMapper<AccountingPeriod> mapper = this::map;

    public AccountingPeriodRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
    }

    /** Null filters are ignored. {@code from} and {@code to} keep every period that overlaps them. */
    public record Filter(LocalDate financialYearStart, PeriodStatus status, LocalDate from, LocalDate to) {}

    /** Keyset page in date order: periods that start after {@code after}. */
    public List<AccountingPeriod> findPage(Filter filter, LocalDate after, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM accounting_period WHERE TRUE");
        MapSqlParameterSource parameters = new MapSqlParameterSource("limit", limit);
        condition(sql, parameters, "financial_year_start = :year", "year", filter.financialYearStart());
        condition(sql, parameters, "status = :status", "status",
                filter.status() == null ? null : filter.status().name());
        condition(sql, parameters, "ends_on >= :from", "from", filter.from());
        condition(sql, parameters, "starts_on <= :to", "to", filter.to());
        condition(sql, parameters, "starts_on > :after", "after", after);
        return namedJdbc.query(sql + " ORDER BY starts_on LIMIT :limit", parameters, mapper);
    }

    private static void condition(
            StringBuilder sql, MapSqlParameterSource parameters, String condition, String name, Object value) {
        if (value != null) {
            sql.append(" AND ").append(condition);
            parameters.addValue(name, value);
        }
    }

    public Optional<AccountingPeriod> findById(long id) {
        return one("WHERE id = ?", id);
    }

    public Optional<AccountingPeriod> findLatest() {
        return one("ORDER BY starts_on DESC LIMIT 1");
    }

    public Optional<AccountingPeriod> findStartingOn(LocalDate startsOn) {
        return one("WHERE starts_on = ?", startsOn);
    }

    /** Locks the period until the posting commits, so its status cannot change underneath it. */
    public Optional<AccountingPeriod> lockForPosting(LocalDate date) {
        return one("WHERE ? BETWEEN starts_on AND ends_on FOR SHARE", date);
    }

    /** Locks a period and the one after it, waiting for postings that are still in progress in either. */
    public void lockForEdit(long periodId) {
        jdbc.query(
                """
                SELECT id FROM accounting_period
                WHERE id = ? OR starts_on = (SELECT ends_on + 1 FROM accounting_period WHERE id = ?)
                ORDER BY starts_on FOR UPDATE
                """,
                result -> {},
                periodId,
                periodId);
    }

    /** Serializes generation and period changes of one society until the transaction ends. */
    public void lockSociety(UUID tenantId) {
        jdbc.query("SELECT lock_accounting_periods(?)", result -> {}, tenantId);
    }

    /** Creates the periods the society is missing as of {@code asOf}; does nothing when repeated. */
    public int ensurePeriods(UUID tenantId, LocalDate asOf) {
        return jdbc.queryForObject("SELECT ensure_accounting_periods(?, ?)", Integer.class, tenantId, asOf);
    }

    public long insertManual(UUID tenantId, LocalDate startsOn, LocalDate endsOn) {
        return jdbc.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on, origin) "
                        + "VALUES (?, ?, ?, 'MANUAL') RETURNING id",
                Long.class,
                tenantId,
                startsOn,
                endsOn);
    }

    public void updateDates(long id, LocalDate startsOn, LocalDate endsOn) {
        jdbc.update("UPDATE accounting_period SET starts_on = ?, ends_on = ? WHERE id = ?", startsOn, endsOn, id);
    }

    public boolean hasPostingOutside(long periodId, LocalDate startsOn, LocalDate endsOn) {
        return jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ledger_transaction "
                        + "WHERE period_id = ? AND txn_date NOT BETWEEN ? AND ?)",
                Boolean.class,
                periodId,
                startsOn,
                endsOn);
    }

    /** The mode for a financial year; a year before the first policy uses the first policy. */
    public AccountingPeriodMode modeFor(UUID tenantId, LocalDate financialYearStart) {
        return AccountingPeriodMode.valueOf(jdbc.queryForObject(
                "SELECT accounting_period_mode(?, ?)", String.class, tenantId, financialYearStart));
    }

    public void insertPolicy(UUID tenantId, LocalDate effectiveFrom, AccountingPeriodMode mode, UUID requestId) {
        jdbc.update(
                "INSERT INTO accounting_period_policy(tenant_id, effective_from, mode, request_id) VALUES (?, ?, ?, ?)",
                tenantId,
                effectiveFrom,
                mode.name(),
                requestId);
    }

    /** One append-only history row. Null {@code actorId} means the system acted. */
    public record Event(
            String action, UUID actorId, Long periodId, UUID requestId, LocalDate financialYearStart,
            String fromStatus, String toStatus, String reason) {}

    public void appendEvent(UUID tenantId, Event event) {
        jdbc.update(
                """
                INSERT INTO accounting_period_event(tenant_id, action, actor_id, period_id, request_id,
                    financial_year_start, from_status, to_status, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId,
                event.action(),
                event.actorId(),
                event.periodId(),
                event.requestId(),
                event.financialYearStart(),
                event.fromStatus(),
                event.toStatus(),
                event.reason());
    }

    /** Records the low-coverage warning; false if this end date was already warned about. */
    public boolean appendCoverageLow(UUID tenantId, AccountingPeriod latest) {
        return jdbc.update(
                        """
                        INSERT INTO accounting_period_event(tenant_id, action, period_id,
                            financial_year_start, covered_until)
                        VALUES (?, 'COVERAGE_LOW', ?, ?, ?)
                        ON CONFLICT (tenant_id, covered_until) WHERE action = 'COVERAGE_LOW' DO NOTHING
                        """,
                        tenantId,
                        latest.id(),
                        latest.financialYearStart(),
                        latest.endsOn())
                == 1;
    }

    /** Society ids only, in id order after {@code after}. Every other query here needs one society's context. */
    public List<UUID> findSocieties(UUID after, int limit) {
        return jdbc.queryForList(
                "SELECT tenant_id FROM accounting_period_tenants(?::uuid, ?)", UUID.class, after, limit);
    }

    private Optional<AccountingPeriod> one(String clause, Object... arguments) {
        return jdbc.query("SELECT " + COLUMNS + " FROM accounting_period " + clause, mapper, arguments).stream()
                .findFirst();
    }

    private AccountingPeriod map(ResultSet result, int rowNumber) throws SQLException {
        return new AccountingPeriod(
                result.getLong("id"),
                result.getObject("starts_on", LocalDate.class),
                result.getObject("ends_on", LocalDate.class),
                result.getObject("financial_year_start", LocalDate.class),
                PeriodStatus.valueOf(result.getString("status")),
                PeriodOrigin.valueOf(result.getString("origin")),
                result.getObject("closing_started_by", UUID.class),
                instant(result, "closing_started_at"),
                result.getObject("closed_by", UUID.class),
                instant(result, "closed_at"));
    }

    static Instant instant(ResultSet result, String column) throws SQLException {
        Timestamp value = result.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
