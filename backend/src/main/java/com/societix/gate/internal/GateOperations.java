package com.societix.gate.internal;

import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Category;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.Device;
import com.societix.gate.api.GateController.Fallback;
import com.societix.gate.api.GateController.Shift;
import com.societix.gate.api.GateController.State;
import com.societix.gate.api.GateController.TimeoutAction;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.api.GateController.PushResult;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.resident.ResidentDirectory;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GateOperations {
    private static final String OPERATIONS = """
            SELECT operation.cursor, operation.operation_id, operation.visit_id, operation.unit_id, operation.kind,
                operation.hlc, visit.category, %1$s AS redact_at, coalesce(policy.retention_days, 30) AS retention_days,
                CASE WHEN (%1$s) > clock_timestamp() THEN operation.visitor_name END AS visitor_name
            FROM gate_operation operation JOIN gate_visit visit
                ON visit.tenant_id = operation.tenant_id AND visit.id = operation.visit_id
            LEFT JOIN gate_policy policy ON policy.tenant_id = visit.tenant_id
            """.formatted(GateVisits.REDACT_AT);
    private static final RowMapper<Operation> MAP = (row, index) -> new Operation(
            row.getString("cursor"), row.getString("operation_id"), row.getObject("visit_id", UUID.class),
            row.getObject("unit_id", UUID.class), row.getString("kind"), row.getString("visitor_name"),
            row.getString("hlc"), Category.valueOf(row.getString("category")), GateVisits.time(row, "redact_at"),
            row.getInt("retention_days"));
    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;
    private final JsonMapper json;
    private final ResidentDirectory residents;
    private final GateVisits visits;
    private final AuditLog audit;
    private final MeterRegistry meters;

    public GateOperations(JdbcTemplate jdbc, OutboxWriter outbox, JsonMapper json, ResidentDirectory residents,
                          GateVisits visits, AuditLog audit, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.json = json;
        this.residents = residents;
        this.visits = visits;
        this.audit = audit;
        this.meters = meters;
    }

    @Transactional
    public PushResult push(UUID tenant, UUID uploadingGuard, Push batch) {
        serializeWrites(jdbc, tenant);
        UUID entryPoint = verifyDevice(tenant, batch.deviceId(), batch.deviceKey(), null);
        return pushVerified(tenant, uploadingGuard, batch, entryPoint);
    }

    @Transactional
    public PushResult pushFromGuard(UUID tenant, UUID guard, Instant authenticatedAt, Push batch) {
        serializeWrites(jdbc, tenant);
        UUID entryPoint = verifyDevice(tenant, batch.deviceId(), batch.deviceKey(), null);
        visits.startShift(tenant, guard, batch.deviceId(), entryPoint, authenticatedAt);
        return pushVerified(tenant, guard, batch, entryPoint);
    }

    private PushResult pushVerified(UUID tenant, UUID uploadingGuard, Push batch, UUID entryPoint) {
        Instant now = Instant.now();
        int retention = visits.retentionDays(tenant);
        visits.advanceDue(tenant, now);
        var accepted = new ArrayList<String>();
        var rejected = new ArrayList<String>();
        for (CheckIn operation : batch.operations()) {
            (saveCheckIn(tenant, uploadingGuard, batch.deviceId(), entryPoint, operation, now, retention)
                    ? accepted : rejected).add(operation.operationId());
        }
        visits.advanceDue(tenant, now);
        return new PushResult(accepted, rejected);
    }

    @Transactional
    public Shift startShift(UUID tenant, UUID guard, Instant authenticatedAt, Device device) {
        serializeWrites(jdbc, tenant);
        UUID entryPoint = verifyDevice(tenant, device.deviceId(), device.deviceKey(), device.entryPointId());
        return visits.startShift(tenant, guard, device.deviceId(), entryPoint, authenticatedAt);
    }

    /** The entry point of a tablet that proved its device key; used by worker passcode entries (SOC-125). */
    UUID verifiedEntryPoint(UUID tenant, UUID device, String key) {
        return verifyDevice(tenant, device, key, null);
    }

    private UUID verifyDevice(UUID tenant, UUID device, String key, UUID requestedEntryPoint) {
        byte[] keyHash = jdbc.queryForObject("SELECT sha256(decode(?, 'hex'))", byte[].class, key);
        var registered = registeredDevice(tenant, device);
        if (registered == null) {
            UUID entry = requestedEntryPoint == null ? visits.defaultEntryPoint(tenant) : requestedEntryPoint;
            if (!visits.entryPointExists(tenant, entry)) {
                throw GateVisits.badRequest("Unknown gate entry point");
            }
            jdbc.update("""
                    INSERT INTO gate_device (tenant_id, device_id, entry_point_id, key_hash) VALUES (?, ?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, tenant, device, entry, keyHash);
            registered = registeredDevice(tenant, device);
        }
        if (registered == null || !MessageDigest.isEqual(keyHash, registered.keyHash())
                || (requestedEntryPoint != null && !requestedEntryPoint.equals(registered.entryPoint()))) {
            throw new AccessDeniedException("Invalid gate device credentials or entry point");
        }
        return registered.entryPoint();
    }

    private record RegisteredDevice(UUID entryPoint, byte[] keyHash) {}

    private RegisteredDevice registeredDevice(UUID tenant, UUID device) {
        return jdbc.query("SELECT entry_point_id, key_hash FROM gate_device WHERE tenant_id = ? AND device_id = ?",
                (row, index) -> new RegisteredDevice(GateVisits.id(row, "entry_point_id"), row.getBytes("key_hash")),
                tenant, device).stream().findFirst().orElse(null);
    }

    private boolean saveCheckIn(UUID tenant, UUID uploadingGuard, UUID device, UUID entryPoint,
                                CheckIn candidate, Instant now, int retention) {
        if (!candidate.operationId().startsWith(device + ":")
                || (candidate.retryOf() != null && (!candidate.retryOf().startsWith(device + ":")
                        || candidate.retryOf().equals(candidate.operationId())))) {
            return false;
        }
        if (candidate.personalDataExpired() ? candidate.visitorName() != null
                : candidate.visitorName() == null || candidate.visitorName().isBlank()) {
            return false;
        }
        Instant captured = Instant.ofEpochMilli(Long.parseLong(candidate.hlc().substring(0, 13)));
        boolean expired = candidate.personalDataExpired() || !captured.plus(retention, ChronoUnit.DAYS).isAfter(now);
        var replay = jdbc.query("""
                SELECT operation.kind = 'CHECK_IN' AND operation.visit_id = ? AND operation.unit_id = ?
                    AND operation.routing_version = ? AND operation.hlc = ? AND operation.captured_by = ?
                    AND operation.retry_of IS NOT DISTINCT FROM ? AND visit.category = ?
                    AND (? OR operation.personal_data_expired_at IS NOT NULL OR operation.visitor_name = ?)
                FROM gate_operation operation JOIN gate_visit visit
                    ON visit.tenant_id = operation.tenant_id AND visit.id = operation.visit_id
                WHERE operation.tenant_id = ? AND operation.operation_id = ?
                """, (row, index) -> row.getBoolean(1), candidate.visitId(), candidate.unitId(), candidate.routingVersion(),
                candidate.hlc(), candidate.capturedBy(), candidate.retryOf(), candidate.category().name(), expired,
                candidate.visitorName(), tenant, candidate.operationId());
        if (!replay.isEmpty()) {
            if (replay.getFirst() && expired) {
                int erased = visits.purge(tenant, now, candidate.operationId());
                if (erased != 0) {
                    audit.append(tenant, AuditLog.Action.DATA_DELETED, UUID.randomUUID());
                }
            }
            return replay.getFirst();
        }
        if (!candidate.personalDataExpired() && captured.isAfter(now.plusSeconds(300))) {
            return false;
        }
        var visit = visits.state(tenant, candidate.visitId());
        if (visit != null && (visit.workerVisit() || !visit.unit().equals(candidate.unitId())
                || visit.category() != candidate.category())) {
            return false;
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_unit WHERE tenant_id = ? AND id = ?)",
                Boolean.class, tenant, candidate.unitId()))) {
            return false;
        }
        var occupants = expired ? List.<ResidentDirectory.Occupant>of() : residents.occupants(tenant, candidate.unitId());
        if (!expired && (occupants.isEmpty() || !occupants.getFirst().routingVersion().equals(candidate.routingVersion())
                || (visit != null && !sameRecipientSnapshot(tenant, candidate.visitId(), occupants)))) {
            return false;
        }

        Instant arrival = captured.isAfter(now) ? now : captured;
        boolean askHost = visit == null && visits.createArrival(tenant, candidate.visitId(), candidate.unitId(),
                entryPoint, device, candidate.category(), arrival, now, expired);
        jdbc.update("""
                INSERT INTO gate_operation (
                    tenant_id, operation_id, visit_id, unit_id, routing_version, kind, visitor_name, hlc,
                    recorded_by, captured_by, device_id, retry_of, personal_data_expired_at)
                VALUES (?, ?, ?, ?, ?, 'CHECK_IN', ?, ?, ?, ?, ?, ?, ?)
                """, tenant, candidate.operationId(), candidate.visitId(), candidate.unitId(), candidate.routingVersion(),
                expired ? null : candidate.visitorName(), candidate.hlc(), uploadingGuard, candidate.capturedBy(), device,
                candidate.retryOf(), expired ? GateVisits.stamp(now) : null);
        if (visit == null) {
            for (var occupant : occupants) {
                jdbc.update("""
                        INSERT INTO gate_visit_recipient (tenant_id, visit_id, occupancy_id, resident_id)
                        VALUES (?, ?, ?, ?)
                        """, tenant, candidate.visitId(), occupant.occupancyId(), occupant.residentId());
            }
            State state = visits.state(tenant, candidate.visitId()).state();
            if (state != State.AWAITING_HOST) {
                visits.recordState(tenant, candidate.visitId(), candidate.unitId(),
                        state == State.ADMITTED ? "APPROVED" : state.name(), null);
            }
        }
        if (candidate.personalDataExpired() && captured.plus(retention, ChronoUnit.DAYS).isAfter(now)) {
            meters.counter("societix.gate.early-redacted-check-ins").increment();
        }
        if (!expired) {
            outbox.append(new OutboxEvent(tenant, "gate.visit.logged",
                    json.createObjectNode().put("visitId", candidate.visitId().toString())
                            .put("unitId", candidate.unitId().toString())
                            .put("operationId", candidate.operationId()).put("firstCheckIn", askHost)));
        }
        return true;
    }

    private boolean sameRecipientSnapshot(UUID tenant, UUID visit, List<ResidentDirectory.Occupant> occupants) {
        var snapshot = jdbc.queryForList("""
                SELECT occupancy_id FROM gate_visit_recipient WHERE tenant_id = ? AND visit_id = ?
                ORDER BY occupancy_id
                """, UUID.class, tenant, visit);
        var current = occupants.stream().map(ResidentDirectory.Occupant::occupancyId).collect(Collectors.toSet());
        return snapshot.size() == current.size() && current.containsAll(snapshot);
    }

    @Transactional(readOnly = true)
    public List<ResidentDirectory.Unit> units(UUID tenant, UUID after) {
        return residents.units(tenant, after);
    }

    @Transactional(readOnly = true)
    public List<UUID> notificationRecipients(UUID tenant, UUID unit, UUID visit) {
        var state = visits.state(tenant, visit);
        if (state == null || state.state() != State.AWAITING_HOST
                || !Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT approval_due_at IS NULL OR approval_due_at > clock_timestamp()
                        FROM gate_visit WHERE tenant_id = ? AND id = ?
                        """, Boolean.class, tenant, visit))) {
            return List.of();
        }
        var stillActive = residents.occupants(tenant, unit).stream()
                .map(ResidentDirectory.Occupant::occupancyId).collect(Collectors.toSet());
        return jdbc.query("""
                SELECT occupancy_id, resident_id FROM gate_visit_recipient
                WHERE tenant_id = ? AND visit_id = ?
                """, (row, index) -> new Recipient(row.getObject("occupancy_id", UUID.class),
                row.getObject("resident_id", UUID.class)), tenant, visit).stream()
                .filter(recipient -> stillActive.contains(recipient.occupancyId()))
                .map(Recipient::residentId).toList();
    }

    private record Recipient(UUID occupancyId, UUID residentId) {}

    @Transactional
    public List<Operation> pull(UUID tenant, long after) {
        // The scheduled job maintains inactive societies; guard polls advance due visits promptly.
        serializeWrites(jdbc, tenant);
        visits.advanceDue(tenant, Instant.now());
        return jdbc.query(OPERATIONS + """
                WHERE operation.tenant_id = ? AND operation.cursor > ? AND visit.worker_entry_id IS NULL
                ORDER BY operation.cursor LIMIT 100
                """, MAP, tenant, after);
    }

    @Transactional(readOnly = true)
    public List<Operation> pending(UUID tenant, UUID resident) {
        var active = residents.activeOccupancy(tenant, resident);
        if (active.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT * FROM (SELECT DISTINCT ON (visit_id) selected.* FROM (" + OPERATIONS + """
                WHERE operation.tenant_id = ? AND operation.kind = 'CHECK_IN' AND visit.state = 'AWAITING_HOST'
                    AND EXISTS (SELECT 1 FROM gate_visit_recipient recipient
                        WHERE recipient.tenant_id = operation.tenant_id AND recipient.visit_id = operation.visit_id
                            AND recipient.resident_id = ? AND recipient.occupancy_id = ?)
                ) selected ORDER BY visit_id, hlc DESC, operation_id COLLATE "C" DESC) pending
                ORDER BY cursor DESC LIMIT 100
                """, MAP, tenant, resident, active.get());
    }

    @Transactional
    public Operation decide(UUID tenant, UUID resident, UUID visit, Decision decision) {
        serializeWrites(jdbc, tenant);
        UUID occupancy = residents.activeOccupancy(tenant, resident)
                .orElseThrow(() -> new GateDecisionException(GateDecisionException.Reason.NOT_FOUND));
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM gate_visit_recipient WHERE tenant_id = ? AND resident_id = ?
                    AND occupancy_id = ? AND visit_id = ?)
                """, Boolean.class, tenant, resident, occupancy, visit))) {
            throw new GateDecisionException(GateDecisionException.Reason.NOT_FOUND);
        }
        Instant now = Instant.now();
        visits.advanceDue(tenant, now);
        return decideVisit(tenant, visit, decision, resident, "RESIDENT", null, State.AWAITING_HOST, now);
    }

    @Transactional
    public Operation fallback(UUID tenant, UUID actor, UUID visit, Fallback fallback) {
        serializeWrites(jdbc, tenant);
        Instant now = Instant.now();
        visits.advanceDue(tenant, now);
        var state = requireVisit(tenant, visit);
        String actorKind;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (state.timeoutAction() == TimeoutAction.GUARD_DECIDES_WITH_REASON && authentication != null
                && authentication.getAuthorities().stream().anyMatch(authority -> "ROLE_GUARD".equals(authority.getAuthority()))) {
            actorKind = "GUARD";
        } else if (state.timeoutAction() == TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY && visits.isDuty(tenant, actor)) {
            actorKind = "COMMITTEE_ON_DUTY";
        } else {
            throw new AccessDeniedException("Only the configured fallback actor may decide this visit");
        }
        return decideVisit(tenant, visit, fallback.decision(), actor, actorKind, fallback.reasonCode(), State.TIMED_OUT, now);
    }

    private Operation decideVisit(UUID tenant, UUID visit, Decision decision, UUID actor, String actorKind, String reason,
                                  State requiredState, Instant now) {
        var state = requireVisit(tenant, visit);
        var prior = operation(tenant, decision.name(), visit);
        if (state.state() != requiredState) {
            if (prior != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT decision_actor_kind IS DISTINCT FROM ? FROM gate_visit WHERE tenant_id = ? AND id = ?
                    """, Boolean.class, actorKind, tenant, visit))) {
                return prior;
            }
            throw new GateDecisionException(GateDecisionException.Reason.ALREADY_DECIDED);
        }
        visits.setDecision(tenant, visit, decision == Decision.APPROVED, actor, actorKind, reason, now);
        visits.recordState(tenant, visit, state.unit(), decision.name(), actor);
        return operation(tenant, decision.name(), visit);
    }

    @Transactional
    public Operation exit(UUID tenant, UUID guard, UUID visit) {
        serializeWrites(jdbc, tenant);
        visits.advanceDue(tenant, Instant.now());
        var state = requireVisit(tenant, visit);
        if (state.state() == State.ADMITTED) {
            jdbc.update("""
                    UPDATE gate_visit SET state = 'EXITED', version = version + 1, exited_at = clock_timestamp(),
                        ended_at = clock_timestamp() WHERE tenant_id = ? AND id = ?
                    """, tenant, visit);
            visits.recordState(tenant, visit, state.unit(), "EXITED", guard);
        } else if (state.state() != State.EXITED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an admitted visit can exit");
        }
        return operation(tenant, "EXITED", visit);
    }

    private GateVisits.VisitState requireVisit(UUID tenant, UUID visit) {
        var state = visits.state(tenant, visit);
        // Worker checkout must close the entry and every linked visit together through Workers.exit.
        if (state == null || state.workerVisit()) {
            throw new GateDecisionException(GateDecisionException.Reason.NOT_FOUND);
        }
        return state;
    }

    private Operation operation(UUID tenant, String kind, UUID visit) {
        return jdbc.query(OPERATIONS + " WHERE operation.tenant_id = ? AND operation.visit_id = ? AND operation.kind = ?",
                MAP, tenant, visit, kind).stream().findFirst().orElse(null);
    }

    static void serializeWrites(JdbcTemplate jdbc, UUID tenant) {
        // A pull cursor must never skip a row from an earlier writer that commits later.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                row -> {}, "societix.gate:" + tenant);
    }
}
