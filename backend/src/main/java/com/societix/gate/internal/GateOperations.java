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
import java.util.stream.Collectors;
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
            row.getObject("unit_id", UUID.class), row.getString("kind"), row.getString("visitor_name"),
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
        if (!candidate.operationId().startsWith(device + ":")
                || (candidate.retryOf() != null && (!candidate.retryOf().startsWith(device + ":")
                        || candidate.retryOf().equals(candidate.operationId())))) {
            return false;
        }
        var replay = jdbc.query("""
                SELECT kind = 'CHECK_IN' AND visit_id = ? AND unit_id = ? AND routing_version = ? AND visitor_name = ?
                    AND hlc = ? AND captured_by = ? AND retry_of IS NOT DISTINCT FROM ?
                FROM gate_operation WHERE tenant_id = ? AND operation_id = ?
                """, (row, index) -> row.getBoolean(1), candidate.visitId(), candidate.unitId(), candidate.routingVersion(),
                candidate.visitorName(), candidate.hlc(), candidate.capturedBy(), candidate.retryOf(), tenant, candidate.operationId());
        if (!replay.isEmpty()) {
            return replay.getFirst();
        }
        if (Long.parseLong(candidate.hlc().substring(0, 13)) > latestAllowed) {
            return false;
        }

        var first = jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND visit_id = ? ORDER BY cursor LIMIT 1
                """, MAP, tenant, candidate.visitId());
        if (!first.isEmpty() && !first.getFirst().unitId().equals(candidate.unitId())) {
            return false;
        }
        var occupants = residents.occupants(tenant, candidate.unitId());
        if (occupants.isEmpty() || !occupants.getFirst().routingVersion().equals(candidate.routingVersion())) {
            return false;
        }
        if (!first.isEmpty() && !sameRecipientSnapshot(tenant, candidate.visitId(), occupants)) {
            return false;
        }

        jdbc.update("""
                INSERT INTO gate_operation (
                    tenant_id, operation_id, visit_id, unit_id, routing_version, kind, visitor_name, hlc,
                    recorded_by, captured_by, device_id, retry_of)
                VALUES (?, ?, ?, ?, ?, 'CHECK_IN', ?, ?, ?, ?, ?, ?)
                """, tenant, candidate.operationId(), candidate.visitId(), candidate.unitId(), candidate.routingVersion(),
                candidate.visitorName(), candidate.hlc(), uploadingGuard, candidate.capturedBy(), device, candidate.retryOf());
        if (first.isEmpty()) {
            for (var occupant : occupants) {
                jdbc.update("""
                        INSERT INTO gate_visit_recipient (tenant_id, visit_id, occupancy_id, resident_id)
                        VALUES (?, ?, ?, ?)
                        """, tenant, candidate.visitId(), occupant.occupancyId(), occupant.residentId());
            }
        }
        outbox.append(new OutboxEvent(tenant, GateVisitNotification.EVENT_TYPE,
                json.createObjectNode().put("visitId", candidate.visitId().toString())
                        .put("unitId", candidate.unitId().toString())
                        .put("operationId", candidate.operationId()).put("firstCheckIn", first.isEmpty())));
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

    @Transactional(readOnly = true)
    public List<Operation> pull(UUID tenant, long after) {
        return jdbc.query("""
                SELECT * FROM gate_operation WHERE tenant_id = ? AND cursor > ? ORDER BY cursor LIMIT 100
                """, MAP, tenant, after);
    }

    @Transactional(readOnly = true)
    public List<Operation> pending(UUID tenant, UUID resident) {
        var active = residents.activeOccupancy(tenant, resident);
        if (active.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT * FROM (
                    SELECT DISTINCT ON (visit_id) check_in.*
                    FROM gate_operation check_in
                    WHERE tenant_id = ? AND kind = 'CHECK_IN'
                      AND EXISTS (SELECT 1 FROM gate_visit_recipient recipient
                          WHERE recipient.tenant_id = check_in.tenant_id AND recipient.visit_id = check_in.visit_id
                            AND recipient.resident_id = ? AND recipient.occupancy_id = ?)
                      AND NOT EXISTS (SELECT 1 FROM gate_operation decision
                          WHERE decision.tenant_id = check_in.tenant_id AND decision.visit_id = check_in.visit_id
                            AND decision.kind <> 'CHECK_IN')
                    ORDER BY visit_id, hlc DESC, operation_id COLLATE "C" DESC
                ) pending ORDER BY cursor DESC LIMIT 100
                """, MAP, tenant, resident, active.get());
    }

    @Transactional
    public Operation decide(UUID tenant, UUID resident, UUID visit, Decision decision) {
        serializeWrites(tenant);
        UUID occupancy = residents.activeOccupancy(tenant, resident)
                .orElseThrow(() -> new GateDecisionException(GateDecisionException.Reason.NOT_FOUND));
        var previous = jdbc.query("""
                SELECT operation.* FROM gate_operation operation
                JOIN gate_visit_recipient recipient USING (tenant_id, visit_id)
                WHERE operation.tenant_id = ? AND recipient.resident_id = ?
                  AND recipient.occupancy_id = ? AND operation.visit_id = ? AND operation.kind = 'CHECK_IN'
                ORDER BY operation.cursor LIMIT 1
                """, MAP, tenant, resident, occupancy, visit);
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
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, unit_id, kind, recorded_by)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING *
                """, MAP, tenant, "decision:" + visit, visit, previous.getFirst().unitId(), decision.name(), resident);
    }

    private void serializeWrites(UUID tenant) {
        // A pull cursor must never skip a row from an earlier writer that commits later.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                row -> {}, "societix.gate:" + tenant);
    }
}
