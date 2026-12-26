package com.societix.copilot.internal;

import java.sql.SQLException;
import java.time.Duration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Bounds the database work of a copilot answer stage by the answer's deadline. PostgreSQL's
 * {@code statement_timeout} is set with {@code set_config(..., true)}, so it lasts only for the current
 * transaction and the pooled connection goes back with the server default; it touches no other setting,
 * so {@code app.tenant_id} and RLS read as before. A statement still running (or waiting for a lock) when
 * it expires is cancelled by the server, which a thread interrupt could not do.
 */
@Component
class StatementTimeout {

    /** With less left than this, a stage is not started: it could not finish in time. */
    static final Duration MIN_STAGE_TIME = Duration.ofMillis(10);

    /** PostgreSQL's SQLSTATE for a statement cancelled, by {@code statement_timeout} or otherwise. */
    static final String QUERY_CANCELED = "57014";

    private final JdbcTemplate jdbc;

    StatementTimeout(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Limits every later statement of the current transaction to what is left of {@code deadline},
     * rounded up to whole milliseconds and never more than the deadline itself.
     *
     * @throws QueryTimeoutException when less than {@link #MIN_STAGE_TIME} is left, before any statement
     */
    void limit(Deadline deadline) {
        Duration left = deadline.remaining();
        if (left.compareTo(MIN_STAGE_TIME) < 0) {
            throw expired();
        }
        // Never 0, which would turn the limit off, and never past the int range PostgreSQL accepts.
        long millis = Math.min(Math.max(1, (left.toNanos() + 999_999) / 1_000_000), Integer.MAX_VALUE);
        jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, millis + "ms");
    }

    static QueryTimeoutException expired() {
        return new QueryTimeoutException("The copilot answer deadline left no time for this stage");
    }

    /** Whether {@code failure} is a stage cut off by its deadline, here or by the server. */
    static boolean isTimeout(DataAccessException failure) {
        if (failure instanceof QueryTimeoutException) {
            return true;
        }
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && QUERY_CANCELED.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
