package com.societix.treasury.data;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriodRequest;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.domain.PeriodRequestKind;
import com.societix.treasury.domain.PeriodRequestStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Maker-checker requests for period changes. Row-level security scopes every query. */
@Repository
public class AccountingPeriodRequestRepository {

    private static final String SELECT = """
            SELECT id, kind, status, requested_mode, period_id, starts_on, ends_on, financial_year_start,
                   reason, maker_id, requested_at, checker_id, decision_reason,
                   decision_idempotency_key, decided_at
            FROM accounting_period_request
            """;

    private final JdbcTemplate jdbc;

    public AccountingPeriodRequestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** False if the idempotency key is already used in this society. */
    public boolean insert(UUID tenantId, AccountingPeriodRequest request, String idempotencyKey) {
        PeriodChange change = request.change();
        return jdbc.update(
                        """
                        INSERT INTO accounting_period_request(id, tenant_id, kind, requested_mode, period_id,
                            starts_on, ends_on, financial_year_start, reason, maker_id, idempotency_key,
                            requested_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        request.id(),
                        tenantId,
                        change.kind().name(),
                        change.mode() == null ? null : change.mode().name(),
                        change.periodId(),
                        change.startsOn(),
                        change.endsOn(),
                        request.effectiveFrom(),
                        request.reason(),
                        request.makerId(),
                        idempotencyKey,
                        Timestamp.from(request.requestedAt()))
                == 1;
    }

    public Optional<AccountingPeriodRequest> findByIdempotencyKey(String idempotencyKey) {
        return one("WHERE idempotency_key = ?", idempotencyKey);
    }

    public Optional<AccountingPeriodRequest> findById(UUID id) {
        return one("WHERE id = ?", id);
    }

    public Optional<AccountingPeriodRequest> findForUpdate(UUID id) {
        return one("WHERE id = ? FOR UPDATE", id);
    }

    public boolean isDecisionKeyUsed(String idempotencyKey) {
        return jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM accounting_period_request WHERE decision_idempotency_key = ?)",
                Boolean.class,
                idempotencyKey);
    }

    public void saveDecision(AccountingPeriodRequest request) {
        jdbc.update(
                """
                UPDATE accounting_period_request
                SET status = ?, period_id = ?, financial_year_start = ?, checker_id = ?, decision_reason = ?,
                    decision_idempotency_key = ?, decided_at = ?
                WHERE id = ? AND status = 'PENDING'
                """,
                request.status().name(),
                request.periodId(),
                request.effectiveFrom(),
                request.checkerId(),
                request.decisionReason(),
                request.decisionIdempotencyKey(),
                Timestamp.from(request.decidedAt()),
                request.id());
    }

    private Optional<AccountingPeriodRequest> one(String clause, Object argument) {
        return jdbc.query(SELECT + clause, this::map, argument).stream().findFirst();
    }

    private AccountingPeriodRequest map(ResultSet result, int rowNumber) throws SQLException {
        PeriodRequestKind kind = PeriodRequestKind.valueOf(result.getString("kind"));
        String mode = result.getString("requested_mode");
        Long periodId = result.getObject("period_id", Long.class);
        return new AccountingPeriodRequest(
                result.getObject("id", UUID.class),
                new PeriodChange(
                        kind,
                        mode == null ? null : AccountingPeriodMode.valueOf(mode),
                        kind == PeriodRequestKind.MANUAL_EDIT ? periodId : null,
                        result.getObject("starts_on", LocalDate.class),
                        result.getObject("ends_on", LocalDate.class)),
                periodId,
                result.getObject("financial_year_start", LocalDate.class),
                result.getString("reason"),
                PeriodRequestStatus.valueOf(result.getString("status")),
                result.getObject("maker_id", UUID.class),
                AccountingPeriodRepository.instant(result, "requested_at"),
                result.getObject("checker_id", UUID.class),
                result.getString("decision_reason"),
                result.getString("decision_idempotency_key"),
                AccountingPeriodRepository.instant(result, "decided_at"));
    }
}
