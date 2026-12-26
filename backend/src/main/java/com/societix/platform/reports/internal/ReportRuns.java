package com.societix.platform.reports.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.files.StoredFiles.DownloadGrant;
import com.societix.platform.files.StoredFiles.OwnerRecord;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.reports.ReportDefinition;
import com.societix.platform.reports.ReportFormat;
import com.societix.platform.reports.ReportTable;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Report runs (SOC-25, RPT-01): a report prepared in the background as a file. A caller asks for a
 * run and gets its status link at once. A dedicated worker reads the report from one
 * snapshot of the society's data, writes the file through the private file service, and marks the
 * run READY. The file is downloaded only through the run, by its requester, whose role is checked
 * again each time. Parameters and report rows are never logged.
 */
@Service
public class ReportRuns {

    /** A run that keeps failing is marked FAILED after this many tries. */
    static final int MAX_ATTEMPTS = 3;
    private static final Logger LOGGER = LoggerFactory.getLogger(ReportRuns.class);
    private static final String OWNER_TYPE = "report_run";
    private static final TypeReference<TreeMap<String, String>> PARAMETERS = new TypeReference<>() {};
    private static final String SELECT_RUN = """
            SELECT id, report_type, format, parameters::text AS parameters, status, attempt, as_of, created_at,
                finished_at, expires_at, file_id, file_sha256, error_code, requested_by
            FROM report_run WHERE tenant_id = ? AND id = ?
            """;
    private static final String CLAIM = """
            UPDATE report_run SET status = 'RUNNING', attempt = attempt + 1,
                next_attempt_at = clock_timestamp() + interval '5 seconds'
            WHERE tenant_id = ? AND id = ? AND status IN ('QUEUED', 'RUNNING')
                AND next_attempt_at <= now() AND attempt < ?
            RETURNING id, report_type, format, parameters::text AS parameters, status, attempt, as_of, created_at,
                finished_at, expires_at, file_id, file_sha256, error_code, requested_by
            """;
    private static final String MARK_READY = """
            UPDATE report_run SET status = 'READY', as_of = ?, file_id = ?, file_sha256 = ?,
                expires_at = CAST(? AS timestamptz), finished_at = clock_timestamp()
            WHERE tenant_id = ? AND id = ? AND status = 'RUNNING'
            """;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final Map<String, ReportDefinition> definitions;
    private final StoredFiles files;
    private final JsonMapper jsonMapper;
    private final AccessLog accessLog;
    /** Its own transaction, so progress is kept even when the worker's transaction rolls back. */
    private final TransactionTemplate separately;
    /** One read-only snapshot, so every row of a report is as of the same moment. */
    private final TransactionTemplate snapshot;
    private final int snapshotTimeoutSeconds;

    ReportRuns(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, List<ReportDefinition> definitions,
               StoredFiles files, JsonMapper jsonMapper, AccessLog accessLog,
               PlatformTransactionManager manager,
               @Value("${societix.reports.snapshot-timeout-seconds:60}") int snapshotTimeoutSeconds) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.definitions = definitions.stream().collect(Collectors.toUnmodifiableMap(ReportDefinition::type,
                Function.identity()));
        this.files = files;
        this.jsonMapper = jsonMapper;
        this.accessLog = accessLog;
        this.separately = new TransactionTemplate(manager);
        this.separately.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.snapshot = new TransactionTemplate(manager);
        this.snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        if (snapshotTimeoutSeconds < 1) {
            throw new IllegalArgumentException("societix.reports.snapshot-timeout-seconds must be positive");
        }
        this.snapshotTimeoutSeconds = snapshotTimeoutSeconds;
        this.snapshot.setTimeout(snapshotTimeoutSeconds);
    }

    public enum Status { QUEUED, RUNNING, READY, FAILED, EXPIRED }

    /** {@code asOf}, {@code expiresAt} and {@code fileSha256} are set once the file is ready. */
    public record Run(UUID id, String reportType, ReportFormat format, Map<String, String> parameters, Status status,
                      int attempt, Instant asOf, Instant createdAt, Instant finishedAt, Instant expiresAt,
                      String fileSha256, String errorCode) {}

    private record Row(Run run, UUID fileId, UUID requestedBy) {}

    /** What one snapshot read: the rows, and the names printed in the file. */
    private record Produced(ReportTable table, ReportRenderer.Stamp stamp) {}

    /** The report types a caller with {@code roles} may run, by name. */
    public List<String> typesFor(Set<Role> roles) {
        return definitions.values().stream().filter(definition -> allowed(definition, roles))
                .map(ReportDefinition::type).sorted().toList();
    }

    /** Records a run and hands it to the worker. The parameters are checked now and never change. */
    @Transactional
    public Run request(UUID tenant, UUID identity, Set<Role> roles, String reportType, ReportFormat format,
                       Map<String, String> parameters) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        ReportDefinition definition = definitions.get(reportType);
        if (definition == null) {
            throw new BadRequestException("Validation failed", "reportType is not a report that can be run", null);
        }
        requireRole(definition, roles);
        Map<String, String> fixed = new TreeMap<>(definition.parameters(parameters == null ? Map.of() : parameters));
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO report_run (tenant_id, id, report_type, format, parameters, requested_by)"
                + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)", tenant, id, definition.type(), format.name(),
                jsonMapper.writeValueAsString(fixed), member);
        // Who asked for which export, kept even if the file is never downloaded.
        accessLog.record(tenant, identity, AccessLog.Kind.EXPORT, OWNER_TYPE, id, "Report run " + definition.type());
        return mine(tenant, member, id).run();
    }

    /** The requester's own run. Anyone else gets 404, so a run id reveals nothing. */
    @Transactional
    public Run get(UUID tenant, UUID identity, UUID runId) {
        tenantSql.setTenant(tenant);
        return mine(tenant, member(tenant, identity), runId).run();
    }

    /**
     * A five-minute download link for the requester's own run. The caller's role is checked again
     * now, because it may have changed since the run was requested. The grant is logged.
     */
    @Transactional
    public DownloadGrant download(UUID tenant, UUID identity, Set<Role> roles, UUID runId) {
        tenantSql.setTenant(tenant);
        Row row = mine(tenant, member(tenant, identity), runId);
        ReportDefinition definition = definitions.get(row.run().reportType());
        if (definition == null) {
            throw new AccessDeniedException("This report can no longer be downloaded");
        }
        requireRole(definition, roles);
        if (row.run().status() != Status.READY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, switch (row.run().status()) {
                case EXPIRED -> "The report file has expired; run the report again";
                case FAILED -> "The report run failed; run the report again";
                default -> "The report is not ready yet";
            });
        }
        return files.grant(tenant, row.fileId(), new OwnerRecord(OWNER_TYPE, runId));
    }

    /**
     * Claims a due run and prepares it under a tenant-scoped lock. The committed attempt count
     * lets the next poll recover an interrupted run after its retry delay.
     */
    @Transactional
    public void execute(UUID tenant, UUID runId) {
        tenantSql.setTenant(tenant);
        boolean locked = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))", Boolean.class,
                "societix.report-run:" + tenant + ":" + runId));
        if (!locked) {
            return;
        }
        List<Row> claimed = separately.execute(status -> {
            tenantSql.setTenant(tenant);
            return jdbc.query(CLAIM, this::row, tenant, runId, MAX_ATTEMPTS);
        });
        if (claimed.isEmpty()) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM report_run WHERE tenant_id = ? AND id = ?
                        AND status = 'RUNNING' AND attempt >= ? AND next_attempt_at <= now())
                    """, Boolean.class, tenant, runId, MAX_ATTEMPTS))) {
                fail(tenant, runId, "GENERATION_FAILED");
            }
            return;
        }
        Row row = claimed.getFirst();
        try {
            ReportDefinition definition = definitions.get(row.run().reportType());
            if (definition == null) {
                fail(tenant, runId, "UNKNOWN_REPORT");
                return;
            }
            Produced produced = snapshot.execute(status -> read(tenant, definition, row));
            byte[] content = ReportRenderer.render(row.run().format(), produced.stamp(), produced.table());
            StoredFiles.Stored stored = files.store(tenant, FilePurpose.REPORT_EXPORT, row.run().format().contentType(),
                    content, row.requestedBy());
            OwnerRecord owner = new OwnerRecord(OWNER_TYPE, runId);
            files.attach(tenant, stored.fileId(), FilePurpose.REPORT_EXPORT, owner, row.requestedBy());
            Instant expiresAt = files.expiresAt(tenant, stored.fileId(), owner);
            jdbc.update(MARK_READY, Timestamp.from(produced.stamp().asOf()), stored.fileId(), stored.sha256(),
                    Timestamp.from(expiresAt), tenant, runId);
        } catch (ReportRenderer.TooLarge _) {
            fail(tenant, runId, "TOO_LARGE");
        } catch (BadRequestException _) {
            // The stored parameters cannot be run, for example a range that is too long. Trying again cannot help.
            fail(tenant, runId, "INVALID_PARAMETERS");
        } catch (RuntimeException exception) {
            if (row.run().attempt() < MAX_ATTEMPTS) {
                throw exception;
            }
            LOGGER.atWarn().addKeyValue("runId", runId).addKeyValue("error", exception.getClass().getSimpleName())
                    .log("Report run failed");
            fail(tenant, runId, "GENERATION_FAILED");
        }
    }

    private Produced read(UUID tenant, ReportDefinition definition, Row row) {
        tenantSql.setTenant(tenant);
        jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class,
                snapshotTimeoutSeconds + "s");
        // The start of this snapshot: what the file's "as of" means.
        Instant asOf = jdbc.query("SELECT now()", (result, index) -> result.getTimestamp(1).toInstant()).getFirst();
        String society = jdbc.queryForObject("SELECT name FROM society WHERE id = ?", String.class, tenant);
        String requester = jdbc.queryForObject("SELECT display_name FROM society_membership WHERE tenant_id = ? AND id = ?",
                String.class, tenant, row.requestedBy());
        ReportTable table = definition.produce(tenant, row.run().parameters());
        return new Produced(table,
                new ReportRenderer.Stamp(society, definition.title(), asOf, requester, row.run().parameters()));
    }

    private void fail(UUID tenant, UUID runId, String errorCode) {
        separately.executeWithoutResult(status -> {
            tenantSql.setTenant(tenant);
            jdbc.update("UPDATE report_run SET status = 'FAILED', error_code = ?, finished_at = clock_timestamp()"
                    + " WHERE tenant_id = ? AND id = ? AND status = 'RUNNING'", errorCode, tenant, runId);
        });
    }

    /** The member's own run, marked EXPIRED first if its file's time has passed. */
    private Row mine(UUID tenant, UUID member, UUID runId) {
        jdbc.update("UPDATE report_run SET status = 'EXPIRED' WHERE tenant_id = ? AND id = ? AND status = 'READY'"
                + " AND expires_at <= clock_timestamp()", tenant, runId);
        return jdbc.query(SELECT_RUN, this::row, tenant, runId).stream()
                .filter(row -> row.requestedBy().equals(member)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Report run was not found"));
    }

    private static void requireRole(ReportDefinition definition, Set<Role> roles) {
        if (!allowed(definition, roles)) {
            throw new AccessDeniedException("Your role may not run this report");
        }
    }

    private static boolean allowed(ReportDefinition definition, Set<Role> roles) {
        return !Collections.disjoint(definition.roles(), roles);
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private Row row(ResultSet rs, int index) throws SQLException {
        Run run = new Run(rs.getObject("id", UUID.class), rs.getString("report_type"),
                ReportFormat.valueOf(rs.getString("format")),
                Collections.unmodifiableMap(jsonMapper.readValue(rs.getString("parameters"), PARAMETERS)),
                Status.valueOf(rs.getString("status")), rs.getInt("attempt"), instant(rs, "as_of"),
                instant(rs, "created_at"), instant(rs, "finished_at"), instant(rs, "expires_at"),
                rs.getString("file_sha256"), rs.getString("error_code"));
        return new Row(run, rs.getObject("file_id", UUID.class), rs.getObject("requested_by", UUID.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
