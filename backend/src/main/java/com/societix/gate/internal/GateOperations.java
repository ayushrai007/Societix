package com.societix.gate.internal;

import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.PushResult;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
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

    public GateOperations(JdbcTemplate jdbc, OutboxWriter outbox, JsonMapper json) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.json = json;
    }

    @Transactional
    public PushResult push(UUID tenant, List<CheckIn> operations) {
        serializeWrites(tenant);
        var accepted = new ArrayList<String>();
        var rejected = new ArrayList<String>();
        for (CheckIn operation : operations) {
            (saveCheckIn(tenant, operation) ? accepted : rejected).add(operation.operationId());
        }
        return new PushResult(accepted, rejected);
    }

    private boolean saveCheckIn(UUID tenant, CheckIn candidate) {
        var replay = jdbc.query("SELECT * FROM gate_operation WHERE tenant_id = ? AND operation_id = ?",
                MAP, tenant, candidate.operationId());
        if (!replay.isEmpty()) {
            var original = replay.getFirst();
            return original.kind().equals("CHECK_IN") && original.visitId().equals(candidate.visitId())
                    && original.residentId().equals(candidate.residentId())
                    && original.visitorName().equals(candidate.visitorName()) && original.hlc().equals(candidate.hlc());
        }

        var first = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND visit_id = ? ORDER BY cursor LIMIT 1
                """, MAP, tenant, candidate.visitId());
        if (!first.isEmpty() && !first.getFirst().residentId().equals(candidate.residentId())) {
            return false;
        }
        if (first.isEmpty() && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM society_membership
                    WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED' AND membership_type = 'RESIDENT')
                """, Boolean.class, tenant, candidate.residentId()))) {
            return false;
        }

        jdbc.update("""
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, resident_id, kind, visitor_name, hlc)
                VALUES (?, ?, ?, ?, 'CHECK_IN', ?, ?)
                """, tenant, candidate.operationId(), candidate.visitId(), candidate.residentId(),
                candidate.visitorName(), candidate.hlc());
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
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Visit not found");
        }
        var priorDecision = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND visit_id = ? AND kind <> 'CHECK_IN'
                """, MAP, tenant, visit);
        if (!priorDecision.isEmpty()) {
            if (!priorDecision.getFirst().kind().equals(decision.name())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Visit already decided");
            }
            return priorDecision.getFirst();
        }
        return jdbc.queryForObject("""
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, resident_id, kind)
                VALUES (?, ?, ?, ?, ?) RETURNING *
                """, MAP, tenant, "decision:" + visit, visit, resident, decision.name());
    }

    private void serializeWrites(UUID tenant) {
        // A pull cursor must never skip a row from an earlier writer that commits later.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                row -> {}, "societix.gate:" + tenant);
    }
}
