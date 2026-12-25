package com.societix.gate.internal;

import com.societix.gate.api.GateController.Category;
import com.societix.gate.api.GateController.DeliveryMode;
import com.societix.gate.api.GateController.DeliveryPreference;
import com.societix.gate.api.GateController.EntryKind;
import com.societix.gate.api.GateController.EntryPoint;
import com.societix.gate.api.GateController.NewEntryPoint;
import com.societix.gate.api.GateController.NewParcel;
import com.societix.gate.api.GateController.Parcel;
import com.societix.gate.api.GateController.Policy;
import com.societix.gate.api.GateController.Shift;
import com.societix.gate.api.GateController.State;
import com.societix.gate.api.GateController.TimeoutAction;
import com.societix.gate.api.GateController.Visit;
import com.societix.gate.api.GateController.VisitPage;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class GateVisits {
    private static final int PAGE_SIZE = 100;
    private static final int DEFAULT_RETENTION_DAYS = 30;
    private static final String CURRENT_OCCUPANCY = """
            SELECT 1 FROM unit_occupancy occupancy
            JOIN society_membership membership ON membership.tenant_id = occupancy.tenant_id
                AND membership.id = occupancy.membership_id
            WHERE occupancy.tenant_id = visit.tenant_id AND occupancy.unit_id = visit.unit_id
                AND occupancy.ended_at IS NULL AND membership.identity_id = ? AND membership.status = 'APPROVED'
            """;
    static final String REDACT_AT = """
            gate_visit_redact_at(visit.state, visit.ended_at, visit.arrived_at, visit.created_at,
                policy.retention_days)
            """;
    private static final RowMapper<EntryPoint> ENTRY = (rs, row) -> new EntryPoint(
            id(rs, "id"), rs.getString("name"), EntryKind.valueOf(rs.getString("kind")));
    private static final RowMapper<Parcel> PARCEL = (rs, row) -> new Parcel(
            id(rs, "id"), id(rs, "unit_id"), rs.getString("carrier"), time(rs, "received_at"), time(rs, "collected_at"));
    private final JdbcTemplate jdbc;
    private final NotificationService notifications;

    public GateVisits(JdbcTemplate jdbc, NotificationService notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    UUID defaultEntryPoint(UUID tenant) {
        var existing = entryPoints(tenant);
        if (!existing.isEmpty()) {
            return existing.getFirst().id();
        }
        jdbc.update("""
                INSERT INTO gate_entry_point (tenant_id, name, kind) VALUES (?, 'Main gate', 'PEDESTRIAN')
                ON CONFLICT (tenant_id, name) DO NOTHING
                """, tenant);
        return entryPoints(tenant).getFirst().id();
    }

    @Transactional(readOnly = true)
    public List<EntryPoint> entryPoints(UUID tenant) {
        return jdbc.query("SELECT * FROM gate_entry_point WHERE tenant_id = ? ORDER BY name, id", ENTRY, tenant);
    }

    @Transactional
    public EntryPoint createEntryPoint(UUID tenant, NewEntryPoint request) {
        return jdbc.query("""
                INSERT INTO gate_entry_point (tenant_id, name, kind) VALUES (?, ?, ?)
                ON CONFLICT (tenant_id, name) DO NOTHING RETURNING *
                """, ENTRY, tenant, request.name().strip(), request.kind().name()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "An entry point with this name exists"));
    }

    boolean entryPointExists(UUID tenant, UUID entryPoint) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM gate_entry_point WHERE tenant_id = ? AND id = ?)
                """, Boolean.class, tenant, entryPoint));
    }

    Shift startShift(UUID tenant, UUID guard, UUID device, UUID entryPoint, Instant authenticatedAt) {
        UUID membership = membershipAt(tenant, guard);
        var open = jdbc.query("""
                SELECT * FROM gate_guard_shift WHERE tenant_id = ? AND device_id = ? AND ended_at IS NULL
                """, (rs, row) -> new OpenShift(id(rs, "id"), id(rs, "guard_membership_id"), time(rs, "started_at")),
                tenant, device).stream().findFirst();
        int retention = retentionDays(tenant);
        if (open.isPresent() && open.get().membership().equals(membership)) {
            return new Shift(open.get().id(), entryPoint, open.get().startedAt(), null, retention);
        }
        if (authenticatedAt == null || authenticatedAt.isBefore(Instant.now().minusSeconds(300))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Sign in again to start a guard shift");
        }
        jdbc.update("""
                UPDATE gate_guard_shift SET ended_at = clock_timestamp()
                WHERE tenant_id = ? AND device_id = ? AND ended_at IS NULL
                """, tenant, device);
        return jdbc.queryForObject("""
                INSERT INTO gate_guard_shift (tenant_id, device_id, guard_membership_id) VALUES (?, ?, ?) RETURNING *
                """, (rs, row) -> new Shift(id(rs, "id"), entryPoint, time(rs, "started_at"), null, retention),
                tenant, device, membership);
    }

    private record OpenShift(UUID id, UUID membership, Instant startedAt) {}

    @Transactional
    public Shift endShift(UUID tenant, UUID guard, UUID shift) {
        GateOperations.serializeWrites(jdbc, tenant);
        UUID membership = membershipAt(tenant, guard);
        jdbc.update("""
                UPDATE gate_guard_shift SET ended_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND guard_membership_id = ? AND ended_at IS NULL
                """, tenant, shift, membership);
        int retention = retentionDays(tenant);
        return jdbc.query("""
                SELECT shift.*, device.entry_point_id FROM gate_guard_shift shift
                JOIN gate_device device USING (tenant_id, device_id)
                WHERE shift.tenant_id = ? AND shift.id = ? AND shift.guard_membership_id = ?
                """, (rs, row) -> new Shift(id(rs, "id"), id(rs, "entry_point_id"), time(rs, "started_at"),
                time(rs, "ended_at"), retention), tenant, shift, membership).stream().findFirst()
                .orElseThrow(GateVisits::notFound);
    }

    @Transactional
    public Policy updatePolicy(UUID tenant, Policy policy) {
        GateOperations.serializeWrites(jdbc, tenant);
        try {
            ZoneId.of(policy.timeZone());
        } catch (DateTimeException invalidZone) {
            throw badRequest("Invalid gate time zone");
        }
        if ((policy.quietStart() == null) != (policy.quietEnd() == null)
                || (policy.quietStart() != null && policy.quietStart().equals(policy.quietEnd()))
                || policy.deliveryDefault() == DeliveryMode.ALLOW_TO_DOOR) {
            throw badRequest("Invalid gate policy");
        }
        boolean needsDuty = policy.onTimeout() == TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY;
        if ((needsDuty || policy.dutyMembershipId() != null) && dutyIdentity(tenant, policy.dutyMembershipId()) == null) {
            throw badRequest("Select an approved committee member on duty");
        }
        jdbc.update("""
                INSERT INTO gate_policy (tenant_id, approval_timeout_seconds, on_timeout, duty_membership_id,
                    delivery_default, quiet_start, quiet_end, time_zone, retention_days)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET approval_timeout_seconds = excluded.approval_timeout_seconds,
                    on_timeout = excluded.on_timeout, duty_membership_id = excluded.duty_membership_id,
                    delivery_default = excluded.delivery_default, quiet_start = excluded.quiet_start,
                    quiet_end = excluded.quiet_end, time_zone = excluded.time_zone,
                    retention_days = least(gate_policy.retention_days, excluded.retention_days)
                """, tenant, policy.approvalTimeoutSeconds(), policy.onTimeout().name(), policy.dutyMembershipId(),
                policy.deliveryDefault().name(), policy.quietStart(), policy.quietEnd(), policy.timeZone(), policy.retentionDays());
        return policy(tenant);
    }

    private Policy policy(UUID tenant) {
        return jdbc.query("SELECT * FROM gate_policy WHERE tenant_id = ?", (rs, row) -> new Policy(
                rs.getInt("approval_timeout_seconds"), TimeoutAction.valueOf(rs.getString("on_timeout")),
                id(rs, "duty_membership_id"), DeliveryMode.valueOf(rs.getString("delivery_default")),
                rs.getObject("quiet_start", LocalTime.class), rs.getObject("quiet_end", LocalTime.class),
                rs.getString("time_zone"), rs.getInt("retention_days")), tenant).stream().findFirst().orElse(null);
    }

    @Transactional(readOnly = true)
    public int retentionDays(UUID tenant) {
        Policy policy = policy(tenant);
        return policy == null ? DEFAULT_RETENTION_DAYS : policy.retentionDays();
    }

    boolean createArrival(UUID tenant, UUID visit, UUID unit, UUID entryPoint, UUID device, Category category,
            Instant arrivedAt, Instant now, boolean redacted) {
        Policy policy = policy(tenant);
        LocalTime wall = policy == null ? null : now.atZone(ZoneId.of(policy.timeZone())).toLocalTime();
        boolean quiet = policy != null && isQuiet(wall, policy.quietStart(), policy.quietEnd());
        var preference = category == Category.DELIVERY ? activePreference(tenant, unit, now) : null;
        DeliveryMode mode = category != Category.DELIVERY ? DeliveryMode.ASK : preference != null
                ? preference.mode() : policy == null ? DeliveryMode.ASK : policy.deliveryDefault();
        State state = redacted ? State.EXPIRED : switch (mode) {
            case ALLOW_TO_DOOR -> State.ADMITTED;
            case LEAVE_AT_GATE -> State.DENIED;
            case ASK -> State.AWAITING_HOST;
        };
        Instant approvalDue = policy == null ? null : quiet ? now : now.plusSeconds(policy.approvalTimeoutSeconds());
        jdbc.update("""
                INSERT INTO gate_visit (tenant_id, id, unit_id, entry_point_id, created_by_device_id, category,
                    state, arrived_at, decided_at, ended_at, approval_due_at, timeout_action, decision_actor_id,
                    decision_actor_kind, entry_mode, reason_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, tenant, visit, unit, entryPoint, device, category.name(), state.name(), stamp(arrivedAt),
                state == State.ADMITTED || state == State.DENIED ? stamp(now) : null,
                redacted ? stamp(arrivedAt) : state == State.DENIED ? stamp(now) : null,
                state == State.AWAITING_HOST ? stamp(approvalDue) : null,
                policy == null ? null : policy.onTimeout().name(),
                state == State.ADMITTED || state == State.DENIED ? preference == null ? null : preference.actor() : null,
                state == State.ADMITTED || state == State.DENIED ? preference == null ? "POLICY" : "RESIDENT" : null,
                state == State.ADMITTED ? "HOST_APPROVED" : null, state == State.DENIED ? "LEAVE_AT_GATE" : null);
        return state == State.AWAITING_HOST;
    }

    static boolean isQuiet(LocalTime time, LocalTime start, LocalTime end) {
        if (start == null) {
            return false;
        }
        if (start.isBefore(end)) {
            return !time.isBefore(start) && time.isBefore(end);
        }
        return !time.isBefore(start) || time.isBefore(end);
    }

    private record Preference(DeliveryMode mode, UUID actor) {}

    private Preference activePreference(UUID tenant, UUID unit, Instant now) {
        return jdbc.query("""
                SELECT mode, set_by FROM gate_delivery_preference
                WHERE tenant_id = ? AND unit_id = ? AND (valid_until IS NULL OR valid_until > ?)
                """, (rs, row) -> new Preference(DeliveryMode.valueOf(rs.getString("mode")), id(rs, "set_by")),
                tenant, unit, stamp(now)).stream().findFirst().orElse(null);
    }

    @Transactional
    public DeliveryPreference deliveryPreference(UUID tenant, UUID actor, DeliveryPreference preference) {
        requireOccupancy(tenant, actor, preference.unitId());
        jdbc.update("""
                INSERT INTO gate_delivery_preference (tenant_id, unit_id, mode, valid_until, set_by) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, unit_id) DO UPDATE SET mode = excluded.mode,
                    valid_until = excluded.valid_until, set_by = excluded.set_by
                """, tenant, preference.unitId(), preference.mode().name(), stamp(preference.validUntil()), actor);
        return preference;
    }

    @Transactional
    public Parcel receiveParcel(UUID tenant, UUID guard, UUID id, NewParcel request) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_unit WHERE tenant_id = ? AND id = ?)",
                Boolean.class, tenant, request.unitId()))) {
            throw notFound();
        }
        jdbc.update("""
                INSERT INTO gate_parcel (tenant_id, id, unit_id, carrier, received_by_guard) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenant, id, request.unitId(), request.carrier().strip(), guard);
        Parcel parcel = parcel(tenant, id);
        if (!parcel.unitId().equals(request.unitId()) || !parcel.carrier().equals(request.carrier().strip())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A different parcel uses this ID");
        }
        return parcel;
    }

    @Transactional
    public Parcel collectParcel(UUID tenant, UUID actor, UUID id) {
        Parcel parcel = parcel(tenant, id);
        UUID membership = requireOccupancy(tenant, actor, parcel.unitId());
        jdbc.update("""
                UPDATE gate_parcel SET collected_at = clock_timestamp(), collected_by_membership_id = ?
                WHERE tenant_id = ? AND id = ? AND collected_at IS NULL
                """, membership, tenant, id);
        return parcel(tenant, id);
    }

    private Parcel parcel(UUID tenant, UUID parcel) {
        return jdbc.query("SELECT * FROM gate_parcel WHERE tenant_id = ? AND id = ?",
                PARCEL, tenant, parcel).stream().findFirst().orElseThrow(GateVisits::notFound);
    }

    private UUID requireOccupancy(UUID tenant, UUID actor, UUID unit) {
        return jdbc.queryForList("""
                SELECT membership.id FROM unit_occupancy occupancy
                JOIN society_membership membership ON membership.tenant_id = occupancy.tenant_id
                    AND membership.id = occupancy.membership_id
                WHERE occupancy.tenant_id = ? AND occupancy.unit_id = ? AND membership.identity_id = ?
                    AND occupancy.ended_at IS NULL AND membership.status = 'APPROVED'
                """, UUID.class, tenant, unit, actor).stream().findFirst().orElseThrow(GateVisits::notFound);
    }

    UUID dutyIdentity(UUID tenant, UUID membership) {
        if (membership == null) {
            return null;
        }
        return jdbc.queryForList("""
                SELECT identity_id FROM society_membership WHERE tenant_id = ? AND id = ? AND status = 'APPROVED'
                    AND jsonb_exists_any(roles, array['SECRETARY','TREASURER','COMMITTEE_MEMBER'])
                """, UUID.class, tenant, membership).stream().findFirst().orElse(null);
    }

    private UUID membershipAt(UUID tenant, UUID actor) {
        return jdbc.queryForList("""
                SELECT id FROM society_membership WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED'
                    AND jsonb_exists(roles, 'GUARD')
                """, UUID.class, tenant, actor).stream().findFirst().orElseThrow(GateVisits::notFound);
    }

    @Transactional(readOnly = true)
    public VisitPage page(UUID tenant, UUID resident, UUID unit, State state,
            Instant from, Instant to, boolean overstaying, Long cursor) {
        if ((cursor != null && cursor <= 0) || (from != null && to != null && !from.isBefore(to))) {
            throw badRequest("Invalid visit cursor or date range");
        }
        StringBuilder where = new StringBuilder(" WHERE visit.tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenant));
        if (resident != null) {
            where.append(" AND EXISTS (").append(CURRENT_OCCUPANCY).append(")");
            where.append("""
                     AND EXISTS (SELECT 1 FROM gate_visit_recipient recipient
                         JOIN unit_occupancy occupancy ON occupancy.tenant_id = recipient.tenant_id
                             AND occupancy.id = recipient.occupancy_id
                         WHERE recipient.tenant_id = visit.tenant_id AND recipient.visit_id = visit.id
                             AND recipient.resident_id = ? AND occupancy.ended_at IS NULL)
                    """);
            args.add(resident);
            args.add(resident);
        }
        if (unit != null) {
            where.append(" AND visit.unit_id = ?");
            args.add(unit);
        }
        if (state != null) {
            where.append(" AND visit.state = ?");
            args.add(state.name());
        }
        if (from != null) {
            where.append(" AND coalesce(visit.arrived_at, visit.created_at) >= ?");
            args.add(stamp(from));
        }
        if (to != null) {
            where.append(" AND coalesce(visit.arrived_at, visit.created_at) < ?");
            args.add(stamp(to));
        }
        if (overstaying) {
            where.append("""
                     AND visit.state = 'ADMITTED'
                     AND coalesce(visit.expected_until, visit.arrived_at + interval '24 hours') <= clock_timestamp()
                    """);
        }
        if (cursor != null) {
            where.append(" AND visit.cursor < ?");
            args.add(cursor);
        }
        var rows = jdbc.query("""
                SELECT visit.*, %1$s AS redact_at,
                    CASE WHEN (%1$s) > clock_timestamp() THEN last_operation.visitor_name END AS visitor_name
                FROM gate_visit visit LEFT JOIN gate_policy policy USING (tenant_id)
                LEFT JOIN LATERAL (
                    SELECT op.visitor_name FROM gate_operation op WHERE op.tenant_id = visit.tenant_id
                        AND op.visit_id = visit.id AND op.kind = 'CHECK_IN' ORDER BY op.hlc DESC, op.operation_id DESC LIMIT 1
                ) last_operation ON true
                """.formatted(REDACT_AT) + where + " ORDER BY visit.cursor DESC LIMIT " + (PAGE_SIZE + 1),
                (rs, row) -> new VisitRow(rs.getLong("cursor"), mapVisit(rs)), args.toArray());
        var page = rows.stream().limit(PAGE_SIZE).map(VisitRow::visit).toList();
        return new VisitPage(page, rows.size() > PAGE_SIZE ? rows.get(PAGE_SIZE - 1).cursor() : null);
    }

    private record VisitRow(long cursor, Visit visit) {}

    private static Visit mapVisit(ResultSet rs) throws SQLException {
        return new Visit(id(rs, "id"), id(rs, "unit_id"), Category.valueOf(rs.getString("category")),
                id(rs, "entry_point_id"), State.valueOf(rs.getString("state")), rs.getLong("version"),
                rs.getString("entry_mode"), rs.getString("reason_code"), id(rs, "invited_by_membership_id"),
                id(rs, "pass_id"), time(rs, "expected_from"), time(rs, "expected_until"), time(rs, "arrived_at"),
                time(rs, "decided_at"), time(rs, "exited_at"), id(rs, "created_by_device_id"),
                id(rs, "decision_actor_id"), rs.getString("decision_actor_kind"), rs.getString("visitor_name"),
                time(rs, "redact_at"));
    }

    record VisitState(UUID unit, State state, Category category, TimeoutAction timeoutAction, boolean workerVisit) {}

    VisitState state(UUID tenant, UUID visit) {
        return jdbc.query("""
                SELECT unit_id, state, category, timeout_action, worker_entry_id
                FROM gate_visit WHERE tenant_id = ? AND id = ?
                """,
                (rs, row) -> new VisitState(id(rs, "unit_id"), State.valueOf(rs.getString("state")),
                        Category.valueOf(rs.getString("category")),
                        rs.getString("timeout_action") == null ? null : TimeoutAction.valueOf(rs.getString("timeout_action")),
                        rs.getObject("worker_entry_id") != null),
                tenant, visit).stream().findFirst().orElse(null);
    }

    void advanceDue(UUID tenant, Instant now) {
        record ExpiringVisit(UUID id, UUID unit, boolean workerVisit) {}
        var stale = jdbc.query("""
                SELECT id, unit_id, worker_entry_id FROM gate_visit WHERE tenant_id = ?
                    AND ((state = 'INVITED' AND expected_until <= ?)
                        OR (state IN ('ARRIVED', 'AWAITING_HOST', 'TIMED_OUT', 'ADMITTED')
                            AND arrived_at <= ?))
                """, (rs, row) -> new ExpiringVisit(id(rs, "id"), id(rs, "unit_id"), rs.getObject("worker_entry_id") != null),
                tenant, stamp(now), stamp(now.minus(24, ChronoUnit.HOURS)));
        for (var visit : stale) {
            jdbc.update("""
                    UPDATE gate_visit SET state = 'EXPIRED', version = version + 1, ended_at = ?
                    WHERE tenant_id = ? AND id = ?
                    """, stamp(now), tenant, visit.id());
            // The tablet has no worker check-in to attach an expiry to until SOC-128.
            if (!visit.workerVisit()) {
                recordState(tenant, visit.id(), visit.unit(), "EXPIRED", null);
            }
        }
        // A worker entry with no recorded exit closes with its visits (SOC-125). It is marked expired,
        // not exited: nobody saw the worker leave.
        jdbc.update("""
                UPDATE worker_entry SET expired_at = ?
                WHERE tenant_id = ? AND exited_at IS NULL AND expired_at IS NULL AND arrived_at <= ?
                """, stamp(now), tenant, stamp(now.minus(24, ChronoUnit.HOURS)));
        var due = jdbc.query("""
                SELECT id, unit_id, timeout_action FROM gate_visit WHERE tenant_id = ?
                    AND state = 'AWAITING_HOST' AND approval_due_at <= ?
                """, (rs, row) -> new DueVisit(id(rs, "id"), id(rs, "unit_id"),
                TimeoutAction.valueOf(rs.getString("timeout_action"))), tenant, stamp(now));
        Policy policy = due.isEmpty() ? null : policy(tenant);
        for (var visit : due) {
            jdbc.update("UPDATE gate_visit SET state = 'TIMED_OUT', version = version + 1 WHERE tenant_id = ? AND id = ?",
                    tenant, visit.id());
            recordState(tenant, visit.id(), visit.unit(), "TIMED_OUT", null);
            if (visit.action() == TimeoutAction.DENY) {
                setDecision(tenant, visit.id(), false, null, "POLICY", "NO_HOST_RESPONSE", now);
                recordState(tenant, visit.id(), visit.unit(), "DENIED", null);
            } else if (visit.action() == TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY && policy != null) {
                UUID duty = dutyIdentity(tenant, policy.dutyMembershipId());
                if (duty != null) {
                    notifications.notifyResident(new NotificationRequest(tenant, duty,
                            NotificationChannel.IN_APP, "Gate decision needed", "A visit is waiting for a fallback decision."));
                }
            }
        }
    }

    private record DueVisit(UUID id, UUID unit, TimeoutAction action) {}

    void setDecision(UUID tenant, UUID visit, boolean admitted, UUID actor, String actorKind, String reason, Instant now) {
        jdbc.update("""
                UPDATE gate_visit SET state = ?, version = version + 1, decided_at = ?, ended_at = ?,
                    decision_actor_id = ?, decision_actor_kind = ?, entry_mode = ?, reason_code = ?
                WHERE tenant_id = ? AND id = ?
                """, admitted ? "ADMITTED" : "DENIED", stamp(now), admitted ? null : stamp(now), actor, actorKind,
                admitted ? "RESIDENT".equals(actorKind) ? "HOST_APPROVED" : "GUARD".equals(actorKind) ? "GUARD_OVERRIDE" : null : null,
                reason, tenant, visit);
    }

    boolean isDuty(UUID tenant, UUID actor) {
        Policy policy = policy(tenant);
        return policy != null && Objects.equals(actor, dutyIdentity(tenant, policy.dutyMembershipId()));
    }

    void recordState(UUID tenant, UUID visit, UUID unit, String kind, UUID actor) {
        jdbc.update("""
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, unit_id, kind, recorded_by)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (tenant_id, operation_id) DO NOTHING
                """, tenant, kind.toLowerCase(java.util.Locale.ROOT) + ":" + visit, visit, unit, kind, actor);
    }

    int purge(UUID tenant, Instant now, String operationId) {
        return jdbc.update("""
                UPDATE gate_operation op SET visitor_name = NULL
                FROM gate_visit visit LEFT JOIN gate_policy policy USING (tenant_id)
                WHERE op.tenant_id = visit.tenant_id AND op.visit_id = visit.id AND op.visitor_name IS NOT NULL
                    AND visit.tenant_id = ? AND (%s) <= ?
                    AND (?::text IS NULL OR op.operation_id = ?)
                    AND NOT EXISTS (SELECT 1 FROM gate_visit_hold hold
                        WHERE hold.tenant_id = visit.tenant_id AND hold.visit_id = visit.id
                            AND hold.released_at IS NULL)
                """.formatted(REDACT_AT), tenant, stamp(now), operationId, operationId);
    }

    static UUID id(ResultSet rs, String name) throws SQLException {
        return rs.getObject(name, UUID.class);
    }

    static Instant time(ResultSet rs, String name) throws SQLException {
        Timestamp value = rs.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }

    static Timestamp stamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    static ResponseStatusException badRequest(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Gate record not found");
    }
}
