package com.societix.gate.internal;

import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.api.GateController.PushResult;
import com.societix.platform.identity.resident.ResidentDirectory;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GateOperations {
    private static final RowMapper<Operation> MAP = (row, index) -> new Operation(
            row.getString("cursor"), row.getString("operation_id"), row.getObject("visit_id", UUID.class),
            row.getObject("resident_id", UUID.class), row.getString("kind"), row.getString("visitor_name"),
            row.getString("hlc"));
    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;
    private final JsonMapper json;
    private final ResidentDirectory residents;

    public GateOperations(JdbcTemplate jdbc, OutboxWriter outbox, JsonMapper json, ResidentDirectory residents) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.json = json;
        this.residents = residents;
    }

    @Transactional
    public PushResult push(UUID tenant, UUID uploadingGuard, Push batch) {
        serializeWrites(tenant);
        verifyDevice(tenant, batch.deviceId(), batch.deviceKey());
        long latestAllowed = Instant.now().plusSeconds(300).toEpochMilli();
        var accepted = new ArrayList<String>();
        var rejected = new ArrayList<String>();
        for (CheckIn operation : batch.operations()) {
            (saveCheckIn(tenant, uploadingGuard, batch.deviceId(), operation, latestAllowed)
                    ? accepted : rejected).add(operation.operationId());
        }
        return new PushResult(accepted, rejected);
    }

    private void verifyDevice(UUID tenant, UUID device, String key) {
        byte[] keyHash = jdbc.queryForObject("SELECT sha256(decode(?, 'hex'))", byte[].class, key);
        jdbc.update("INSERT INTO gate_device VALUES (?, ?, ?) ON CONFLICT DO NOTHING", tenant, device, keyHash);
        byte[] registered = jdbc.queryForObject(
                "SELECT key_hash FROM gate_device WHERE tenant_id = ? AND device_id = ?", byte[].class, tenant, device);
        if (!MessageDigest.isEqual(keyHash, registered)) {
            throw new AccessDeniedException("Invalid gate device credentials");
        }
    }

    private boolean saveCheckIn(UUID tenant, UUID uploadingGuard, UUID device, CheckIn candidate, long latestAllowed) {
        if (!candidate.operationId().startsWith(device + ":")) {
            return false;
        }
        var replay = jdbc.query("""
                SELECT kind = 'CHECK_IN' AND visit_id = ? AND resident_id = ? AND visitor_name = ?
                    AND hlc = ? AND captured_by = ?
                FROM gate_operation WHERE tenant_id = ? AND operation_id = ?
                """, (row, index) -> row.getBoolean(1), candidate.visitId(), candidate.residentId(),
                candidate.visitorName(), candidate.hlc(), candidate.capturedBy(), tenant, candidate.operationId());
        if (!replay.isEmpty()) {
            return replay.getFirst();
        }
        if (Long.parseLong(candidate.hlc().substring(0, 13)) > latestAllowed) {
            return false;
        }

        var first = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND visit_id = ? ORDER BY cursor LIMIT 1
                """, MAP, tenant, candidate.visitId());
        if (!first.isEmpty() && !first.getFirst().residentId().equals(candidate.residentId())) {
            return false;
        }
        if (first.isEmpty() && !residents.isApprovedResident(tenant, candidate.residentId())) {
            return false;
        }

        jdbc.update("""
                INSERT INTO gate_operation (
                    tenant_id, operation_id, visit_id, resident_id, kind, visitor_name, hlc,
                    recorded_by, captured_by, device_id)
                VALUES (?, ?, ?, ?, 'CHECK_IN', ?, ?, ?, ?, ?)
                """, tenant, candidate.operationId(), candidate.visitId(), candidate.residentId(),
                candidate.visitorName(), candidate.hlc(), uploadingGuard, candidate.capturedBy(), device);
        outbox.append(new OutboxEvent(tenant, GateVisitNotification.EVENT_TYPE,
                json.createObjectNode().put("visitId", candidate.visitId().toString())
                        .put("residentId", candidate.residentId().toString())
                        .put("operationId", candidate.operationId()).put("firstCheckIn", first.isEmpty())));
        return true;
    }

    @Transactional(readOnly = true)
    public List<Operation> pull(UUID tenant, long after) {
        return jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND cursor > ? ORDER BY cursor LIMIT 100
                """, MAP, tenant, after);
    }

    @Transactional(readOnly = true)
    public List<Operation> pending(UUID tenant, UUID resident) {
        return jdbc.query("""
                SELECT * FROM (
                    SELECT DISTINCT ON (visit_id) check_in.*
                    FROM gate_operation check_in
                    WHERE tenant_id = ? AND resident_id = ? AND kind = 'CHECK_IN'
                      AND NOT EXISTS (SELECT 1 FROM gate_operation decision
                          WHERE decision.tenant_id = check_in.tenant_id AND decision.visit_id = check_in.visit_id
                            AND decision.kind <> 'CHECK_IN')
                    ORDER BY visit_id, hlc DESC, operation_id COLLATE "C" DESC
                ) pending ORDER BY cursor DESC LIMIT 100
                """, MAP, tenant, resident);
    }

    @Transactional
    public Operation decide(UUID tenant, UUID resident, UUID visit, Decision decision) {
        serializeWrites(tenant);
        var previous = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND resident_id = ? AND visit_id = ?
                ORDER BY cursor DESC LIMIT 1
                """, MAP, tenant, resident, visit);
        if (previous.isEmpty()) {
            throw new GateDecisionException(GateDecisionException.Reason.NOT_FOUND);
        }
        var priorDecision = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND visit_id = ? AND kind <> 'CHECK_IN'
                """, MAP, tenant, visit);
        if (!priorDecision.isEmpty()) {
            if (!priorDecision.getFirst().kind().equals(decision.name())) {
                throw new GateDecisionException(GateDecisionException.Reason.ALREADY_DECIDED);
            }
            return priorDecision.getFirst();
        }
        return jdbc.queryForObject("""
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, resident_id, kind, recorded_by)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING *
                """, MAP, tenant, "decision:" + visit, visit, resident, decision.name(), resident);
    }

    private void serializeWrites(UUID tenant) {
        // A pull cursor must never skip a row from an earlier writer that commits later.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                row -> {}, "societix.gate:" + tenant);
    }
}
