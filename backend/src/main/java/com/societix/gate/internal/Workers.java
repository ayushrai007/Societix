package com.societix.gate.internal;

import com.societix.platform.authorization.UnitAccess;
import com.societix.platform.authorization.UnitAccessPolicy;
import com.societix.platform.authorization.UnitPurpose;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.identity.resident.ResidentDirectory;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Workers (SOC-125): society staff, household help and vendor staff, their assignments to units, and
 * their passcode entries at the gate. A passcode entry admits the worker without asking anyone and
 * tells each assigned unit's residents that they have arrived. Attendance is read from the entries.
 * Names, phone numbers and passcodes are never logged.
 */
@Service
public class Workers {

    static final Duration PASSCODE_VALIDITY = Duration.ofDays(365);
    private static final int PASSCODE_ATTEMPTS = 20;

    private static final String SELECT_WORKER =
            "SELECT id, kind, display_name, phone_enc, phone_last4, status, created_at FROM worker WHERE tenant_id = ?";
    private static final String BY_ID = " AND id = ?";
    private static final String SELECT_ASSIGNMENT = """
            SELECT assignment.id, assignment.worker_id, assignment.unit_id, unit.unit_label,
                assignment.employer_membership_id, lower(assignment.valid_during) AS valid_from,
                upper(assignment.valid_during) AS valid_until
            FROM worker_assignment assignment
            LEFT JOIN society_unit unit ON unit.tenant_id = assignment.tenant_id AND unit.id = assignment.unit_id
            WHERE assignment.tenant_id = ?
            """;
    /** Holding today. An ended assignment never counts, even one that began and ended on the same day. */
    private static final String CURRENT =
            " AND assignment.valid_during @> CAST(? AS date) AND assignment.ended_by IS NULL";
    private static final String SELECT_ENTRY =
            "SELECT id, worker_id, entry_point_id, arrived_at, exited_at FROM worker_entry WHERE tenant_id = ?";
    private static final String INSERT_VISIT = """
            INSERT INTO gate_visit (tenant_id, id, unit_id, entry_point_id, created_by_device_id, category, state,
                arrived_at, decided_at, decision_actor_kind, entry_mode, worker_entry_id)
            VALUES (?, ?, ?, ?, ?, 'DAILY_HELP', 'ADMITTED', ?, ?, 'POLICY', 'STAFF_PASSCODE', ?)
            """;
    private static final RowMapper<Assignment> ASSIGNMENT = (rs, row) -> new Assignment(
            GateVisits.id(rs, "id"), GateVisits.id(rs, "worker_id"), GateVisits.id(rs, "unit_id"),
            rs.getString("unit_label"), GateVisits.id(rs, "employer_membership_id"),
            rs.getObject("valid_from", LocalDate.class), rs.getObject("valid_until", LocalDate.class));
    private static final RowMapper<Entry> ENTRY = (rs, row) -> new Entry(GateVisits.id(rs, "id"),
            GateVisits.id(rs, "worker_id"), GateVisits.id(rs, "entry_point_id"), GateVisits.time(rs, "arrived_at"),
            GateVisits.time(rs, "exited_at"));

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final UnitAccessPolicy unitAccess;
    private final PhoneNumberProtector phones;
    private final WorkerPasscodes passcodes;
    private final GateOperations operations;
    private final ResidentDirectory residents;
    private final NotificationService notifications;

    Workers(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, UnitAccessPolicy unitAccess,
            PhoneNumberProtector phones, WorkerPasscodes passcodes, GateOperations operations,
            ResidentDirectory residents, NotificationService notifications) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.unitAccess = unitAccess;
        this.phones = phones;
        this.passcodes = passcodes;
        this.operations = operations;
        this.residents = residents;
        this.notifications = notifications;
    }

    public enum Kind { SOCIETY_STAFF, DAILY_HELP, VENDOR_STAFF }

    public enum Status { PENDING_APPROVAL, ACTIVE, REJECTED, INACTIVE }

    /** {@code phone} is the full number and is filled only for the committee. */
    public record Worker(UUID id, Kind kind, String displayName, String phone, String phoneLast4, Status status,
                         Instant createdAt, List<Assignment> assignments) {}

    /** {@code validUntil} is the first day the assignment no longer holds; null while open-ended. */
    public record Assignment(UUID id, UUID workerId, UUID unitId, String unitLabel, UUID employerMembershipId,
                             LocalDate validFrom, LocalDate validUntil) {}

    public record NewWorker(Kind kind, String displayName, String phone, UUID unitId) {}

    /** The passcode is shown once, here, and cannot be read back. */
    public record IssuedPasscode(UUID workerId, String passcode, Instant validUntil) {}

    public record Entry(UUID id, UUID workerId, UUID entryPointId, Instant arrivedAt, Instant exitedAt) {}

    public record EntryVisit(UUID visitId, UUID unitId, String unitLabel) {}

    public record EntryResult(Entry entry, Kind kind, String displayName, List<EntryVisit> visits) {}

    /**
     * Adds a worker. The committee adds any kind, active at once. A resident adds household help for a
     * unit they live in, which waits for the committee's approval.
     */
    @Transactional
    public Worker add(UUID tenant, UUID identity, boolean committee, NewWorker request) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        requireMayAdd(tenant, member, committee, request);
        String phone = phone(request.phone());
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO worker (tenant_id, id, kind, display_name, phone_enc, phone_last4, status, requested_by,
                    decided_by, decided_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN clock_timestamp() END)
                """, tenant, id, request.kind().name(), request.displayName().strip(),
                phone == null ? null : phones.encrypt(phone), phone == null ? null : phone.substring(phone.length() - 4),
                (committee ? Status.ACTIVE : Status.PENDING_APPROVAL).name(), member, committee ? member : null, committee);
        if (request.unitId() != null) {
            jdbc.update("""
                    INSERT INTO worker_assignment (tenant_id, id, worker_id, unit_id, employer_membership_id,
                        valid_during, created_by)
                    VALUES (?, ?, ?, ?, ?, daterange(CAST(? AS date), NULL), ?)
                    """, tenant, UUID.randomUUID(), id, request.unitId(), committee ? null : member,
                    unitAccess.today(tenant), member);
        }
        // The create response is stored for idempotent replay, so it never carries the full number.
        return find(tenant, id, false, null);
    }

    /** A resident adds only household help for a unit they live in; the committee names any unit or none. */
    private void requireMayAdd(UUID tenant, UUID member, boolean committee, NewWorker request) {
        if (committee) {
            if (request.unitId() != null) {
                requireUnit(tenant, request.unitId());
            }
            return;
        }
        if (request.kind() != Kind.DAILY_HELP || request.unitId() == null) {
            throw GateVisits.badRequest("A resident adds household help for their own unit");
        }
        unitAccess.require(tenant, member, request.unitId(), UnitPurpose.APPROVE_VISITOR);
    }

    /** The number to store, or null when none was given. */
    private String phone(String given) {
        if (given == null || given.isBlank()) {
            return null;
        }
        String phone = given.strip();
        if (!phones.supportsPhoneNumber(phone)) {
            throw GateVisits.badRequest("phone must be an Indian mobile number such as +919876543210");
        }
        return phone;
    }

    /** Approves or rejects a pending worker. Repeating the same decision changes nothing. */
    @Transactional
    public Worker decide(UUID tenant, UUID identity, UUID worker, boolean approved) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Status target = approved ? Status.ACTIVE : Status.REJECTED;
        Status current = status(tenant, worker);
        if (current == Status.PENDING_APPROVAL) {
            jdbc.update("UPDATE worker SET status = ?, decided_by = ?, decided_at = clock_timestamp()"
                    + " WHERE tenant_id = ? AND id = ?", target.name(), member, tenant, worker);
            if (!approved) {
                endAssignments(tenant, worker, member);
            }
        } else if (current != target) {
            throw conflict("This worker was already " + (current == Status.REJECTED ? "rejected" : "approved"));
        }
        return find(tenant, worker, true, null);
    }

    /** Stops a worker working in the society: ends every assignment and their passcode. */
    @Transactional
    public Worker deactivate(UUID tenant, UUID identity, UUID worker) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Status current = status(tenant, worker);
        if (current == Status.ACTIVE) {
            jdbc.update("UPDATE worker SET status = 'INACTIVE' WHERE tenant_id = ? AND id = ?", tenant, worker);
            endAssignments(tenant, worker, member);
            jdbc.update("UPDATE worker_credential SET valid_until = clock_timestamp() WHERE tenant_id = ? AND worker_id = ?"
                    + " AND valid_until > clock_timestamp()", tenant, worker);
        } else if (current != Status.INACTIVE) {
            throw conflict("Only an active worker can be made inactive");
        }
        return find(tenant, worker, true, null);
    }

    /** Assigns a worker to a unit from today. An assignment that already holds is returned as it is. */
    @Transactional
    public Assignment assign(UUID tenant, UUID identity, boolean committee, UUID worker, UUID unit) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        if (committee) {
            requireUnit(tenant, unit);
        } else {
            unitAccess.require(tenant, member, unit, UnitPurpose.APPROVE_VISITOR);
        }
        Status current = status(tenant, worker);
        if (current != Status.ACTIVE && current != Status.PENDING_APPROVAL) {
            throw conflict("A rejected or inactive worker cannot be assigned");
        }
        LocalDate today = unitAccess.today(tenant);
        Optional<Assignment> existing = current(tenant, worker, unit, today);
        if (existing.isPresent()) {
            return existing.get();
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO worker_assignment (tenant_id, id, worker_id, unit_id, employer_membership_id,
                        valid_during, created_by)
                    VALUES (?, ?, ?, ?, ?, daterange(CAST(? AS date), NULL), ?)
                    """, tenant, id, worker, unit, committee ? null : member, today, member);
        } catch (DataIntegrityViolationException exception) {
            if (exception.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                throw conflict("The worker is already assigned to this unit for these dates");
            }
            throw exception;
        }
        return jdbc.queryForObject(SELECT_ASSIGNMENT + " AND assignment.id = ?", ASSIGNMENT, tenant, id);
    }

    /** Ends one assignment today. The worker's other assignments are untouched. */
    @Transactional
    public void removeAssignment(UUID tenant, UUID identity, boolean committee, UUID worker, UUID assignment) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Assignment target = jdbc.query(SELECT_ASSIGNMENT + " AND assignment.worker_id = ? AND assignment.id = ?",
                ASSIGNMENT, tenant, worker, assignment).stream().findFirst().orElseThrow(Workers::notFound);
        if (!committee) {
            if (target.unitId() == null) {
                throw notFound();
            }
            unitAccess.require(tenant, member, target.unitId(), UnitPurpose.APPROVE_VISITOR);
        }
        end(tenant, assignment, member, unitAccess.today(tenant));
    }

    /** Issues a new passcode, replacing any earlier one. The passcode is returned once. */
    @Transactional
    public IssuedPasscode issuePasscode(UUID tenant, UUID identity, UUID worker) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        if (status(tenant, worker) != Status.ACTIVE) {
            throw conflict("Only an active worker can have a passcode");
        }
        Instant validUntil = Instant.now().plus(PASSCODE_VALIDITY);
        for (int attempt = 0; attempt < PASSCODE_ATTEMPTS; attempt++) {
            String passcode = passcodes.generate();
            // A passcode another worker holds is skipped without failing the transaction.
            int stored = jdbc.update("""
                    INSERT INTO worker_credential (tenant_id, worker_id, passcode_hash, valid_until, issued_by)
                    SELECT ?, ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM worker_credential
                        WHERE tenant_id = ? AND passcode_hash = ?)
                    ON CONFLICT (tenant_id, worker_id) DO UPDATE SET passcode_hash = excluded.passcode_hash,
                        valid_until = excluded.valid_until, rotated_at = clock_timestamp(),
                        issued_by = excluded.issued_by
                    """, tenant, worker, passcodes.hash(tenant, passcode), GateVisits.stamp(validUntil), member,
                    tenant, passcodes.hash(tenant, passcode));
            if (stored == 1) {
                return new IssuedPasscode(worker, passcode, validUntil);
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No free passcode was found; try again");
    }

    @Transactional(readOnly = true)
    public List<Worker> all(UUID tenant, boolean showPhones) {
        tenantSql.setTenant(tenant);
        return jdbc.queryForList("SELECT id FROM worker WHERE tenant_id = ? ORDER BY display_name, id", UUID.class, tenant)
                .stream().map(id -> find(tenant, id, showPhones, null)).toList();
    }

    @Transactional(readOnly = true)
    public Worker one(UUID tenant, UUID worker, boolean showPhones) {
        tenantSql.setTenant(tenant);
        return find(tenant, worker, showPhones, null);
    }

    /** The workers currently assigned to units the caller lives in, with only those assignments. */
    @Transactional(readOnly = true)
    public List<Worker> mine(UUID tenant, UUID identity) {
        tenantSql.setTenant(tenant);
        return assignedToUnitsOf(tenant, identity);
    }

    private List<Worker> assignedToUnitsOf(UUID tenant, UUID identity) {
        LocalDate today = unitAccess.today(tenant);
        Set<UUID> units = unitAccess.units(tenant, member(tenant, identity), today).stream()
                .filter(access -> access.allows(UnitPurpose.APPROVE_VISITOR)).map(UnitAccess::unitId)
                .collect(Collectors.toSet());
        if (units.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT DISTINCT worker.id, worker.display_name FROM worker JOIN worker_assignment assignment
                    ON assignment.tenant_id = worker.tenant_id AND assignment.worker_id = worker.id
                WHERE worker.tenant_id = ? AND assignment.unit_id = ANY (?)
                    AND assignment.valid_during @> CAST(? AS date) AND assignment.ended_by IS NULL
                    AND worker.status IN ('PENDING_APPROVAL', 'ACTIVE')
                ORDER BY worker.display_name, worker.id
                """, tenant, units.toArray(UUID[]::new), today).stream()
                .map(row -> find(tenant, (UUID) row.get("id"), false, units)).toList();
    }

    /** One of {@link #mine}; any other worker is not found, so a worker id reveals nothing. */
    @Transactional(readOnly = true)
    public Worker oneOfMine(UUID tenant, UUID identity, UUID worker) {
        tenantSql.setTenant(tenant);
        return assignedToUnitsOf(tenant, identity).stream().filter(mine -> mine.id().equals(worker)).findFirst()
                .orElseThrow(Workers::notFound);
    }

    /**
     * A worker arrives and gives their passcode. One admitted DAILY_HELP visit is created for each
     * unit they are assigned to today, and its residents are told. A worker who is already inside
     * gets their open entry back, and so does a repeat of the same entry id.
     */
    @Transactional
    public EntryResult enter(UUID tenant, UUID guard, UUID entryId, UUID device, String deviceKey, String passcode) {
        tenantSql.setTenant(tenant);
        // A gate write: ordered with every other gate write of the society.
        GateOperations.serializeWrites(jdbc, tenant);
        UUID entryPoint = operations.verifiedEntryPoint(tenant, device, deviceKey);
        Optional<Entry> replay = jdbc.query(SELECT_ENTRY + BY_ID, ENTRY, tenant, entryId).stream().findFirst();
        if (replay.isPresent()) {
            return result(tenant, replay.get());
        }
        UUID worker = jdbc.queryForList("""
                SELECT credential.worker_id FROM worker_credential credential JOIN worker
                    ON worker.tenant_id = credential.tenant_id AND worker.id = credential.worker_id
                WHERE credential.tenant_id = ? AND credential.passcode_hash = ?
                    AND credential.valid_until > clock_timestamp() AND worker.status = 'ACTIVE'
                """, UUID.class, tenant, passcodes.hash(tenant, passcode)).stream().findFirst()
                // One answer for a wrong, expired or withdrawn passcode.
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Passcode not recognised"));
        Optional<Entry> open = jdbc.query(SELECT_ENTRY + " AND worker_id = ? AND exited_at IS NULL", ENTRY, tenant, worker)
                .stream().findFirst();
        if (open.isPresent()) {
            return result(tenant, open.get());
        }
        List<UUID> units = jdbc.queryForList("""
                SELECT DISTINCT unit_id FROM worker_assignment assignment
                WHERE tenant_id = ? AND worker_id = ? AND unit_id IS NOT NULL
                """ + CURRENT, UUID.class, tenant, worker, unitAccess.today(tenant));
        if (units.isEmpty() && kind(tenant, worker) == Kind.DAILY_HELP) {
            throw conflict("This household help is not assigned to any unit today");
        }
        // Arrival and exit are both stamped by the database clock, so an exit never precedes its arrival.
        jdbc.update("INSERT INTO worker_entry (tenant_id, id, worker_id, entry_point_id, device_id, recorded_by)"
                + " VALUES (?, ?, ?, ?, ?, ?)", tenant, entryId, worker, entryPoint, device, guard);
        Instant now = jdbc.queryForObject(SELECT_ENTRY + BY_ID, ENTRY, tenant, entryId).arrivedAt();
        for (UUID unit : units) {
            UUID visit = UUID.randomUUID();
            jdbc.update(INSERT_VISIT, tenant, visit, unit, entryPoint, device, GateVisits.stamp(now),
                    GateVisits.stamp(now), entryId);
            for (ResidentDirectory.Occupant occupant : residents.occupants(tenant, unit)) {
                jdbc.update("INSERT INTO gate_visit_recipient (tenant_id, visit_id, occupancy_id, resident_id)"
                        + " VALUES (?, ?, ?, ?)", tenant, visit, occupant.occupancyId(), occupant.residentId());
                // An arrival notice, not an approval prompt. It names nobody.
                notifications.notifyResident(new NotificationRequest(tenant, occupant.residentId(),
                        NotificationChannel.IN_APP, "Household help arrived",
                        "Your household help has arrived at the gate and been let in."));
            }
        }
        return result(tenant, jdbc.queryForObject(SELECT_ENTRY + BY_ID, ENTRY, tenant, entryId));
    }

    /** Records the worker leaving and closes the visits of that entry. Repeating it changes nothing. */
    @Transactional
    public EntryResult exit(UUID tenant, UUID guard, UUID entryId) {
        tenantSql.setTenant(tenant);
        GateOperations.serializeWrites(jdbc, tenant);
        Entry entry = jdbc.query(SELECT_ENTRY + BY_ID, ENTRY, tenant, entryId).stream().findFirst()
                .orElseThrow(Workers::notFound);
        if (entry.exitedAt() == null) {
            jdbc.update("UPDATE worker_entry SET exited_at = greatest(clock_timestamp(), arrived_at), exit_recorded_by = ?"
                    + " WHERE tenant_id = ? AND id = ?", guard, tenant, entryId);
            jdbc.update("""
                    UPDATE gate_visit SET state = 'EXITED', version = version + 1, exited_at = clock_timestamp(),
                        ended_at = clock_timestamp()
                    WHERE tenant_id = ? AND worker_entry_id = ? AND state = 'ADMITTED'
                    """, tenant, entryId);
        }
        return result(tenant, jdbc.queryForObject(SELECT_ENTRY + BY_ID, ENTRY, tenant, entryId));
    }

    /** A worker's gate entries and exits, newest first: the record attendance is read from. */
    @Transactional(readOnly = true)
    public List<Entry> entries(UUID tenant, UUID worker, Instant from, Instant to) {
        tenantSql.setTenant(tenant);
        kind(tenant, worker);
        return jdbc.query(SELECT_ENTRY + " AND worker_id = ? AND arrived_at >= coalesce(?, '-infinity'::timestamptz)"
                + " AND arrived_at < coalesce(?, 'infinity'::timestamptz) ORDER BY arrived_at DESC, id LIMIT 500", ENTRY,
                tenant, worker, GateVisits.stamp(from), GateVisits.stamp(to));
    }

    private EntryResult result(UUID tenant, Entry entry) {
        List<EntryVisit> visits = jdbc.query("""
                SELECT visit.id, visit.unit_id, unit.unit_label FROM gate_visit visit JOIN society_unit unit
                    ON unit.tenant_id = visit.tenant_id AND unit.id = visit.unit_id
                WHERE visit.tenant_id = ? AND visit.worker_entry_id = ? ORDER BY unit.unit_label, visit.id
                """, (rs, row) -> new EntryVisit(GateVisits.id(rs, "id"), GateVisits.id(rs, "unit_id"),
                rs.getString("unit_label")), tenant, entry.id());
        return jdbc.queryForObject("SELECT kind, display_name FROM worker WHERE tenant_id = ? AND id = ?",
                (rs, row) -> new EntryResult(entry, Kind.valueOf(rs.getString("kind")), rs.getString("display_name"),
                        visits), tenant, entry.workerId());
    }

    /** {@code onlyUnits} limits the assignments shown to those units; null shows every current assignment. */
    private Worker find(UUID tenant, UUID worker, boolean showPhone, Set<UUID> onlyUnits) {
        List<Assignment> assignments = jdbc.query(SELECT_ASSIGNMENT + " AND assignment.worker_id = ?" + CURRENT
                + " ORDER BY unit.unit_label NULLS LAST, assignment.id", ASSIGNMENT, tenant, worker,
                unitAccess.today(tenant)).stream()
                .filter(assignment -> onlyUnits == null || onlyUnits.contains(assignment.unitId())).toList();
        return jdbc.query(SELECT_WORKER + BY_ID, (rs, row) -> {
            byte[] encrypted = rs.getBytes("phone_enc");
            return new Worker(GateVisits.id(rs, "id"), Kind.valueOf(rs.getString("kind")), rs.getString("display_name"),
                    showPhone && encrypted != null ? phones.decrypt(encrypted) : null, rs.getString("phone_last4"),
                    Status.valueOf(rs.getString("status")), GateVisits.time(rs, "created_at"), assignments);
        }, tenant, worker).stream().findFirst().orElseThrow(Workers::notFound);
    }

    private Optional<Assignment> current(UUID tenant, UUID worker, UUID unit, LocalDate today) {
        return jdbc.query(SELECT_ASSIGNMENT + " AND assignment.worker_id = ? AND assignment.unit_id = ?" + CURRENT,
                ASSIGNMENT, tenant, worker, unit, today).stream().findFirst();
    }

    private void endAssignments(UUID tenant, UUID worker, UUID member) {
        LocalDate today = unitAccess.today(tenant);
        for (UUID assignment : jdbc.queryForList("SELECT id FROM worker_assignment WHERE tenant_id = ? AND worker_id = ?"
                + " AND ended_by IS NULL", UUID.class, tenant, worker)) {
            end(tenant, assignment, member, today);
        }
    }

    /** Ends today; an assignment that began today keeps that one day, so the record survives. */
    private void end(UUID tenant, UUID assignment, UUID member, LocalDate today) {
        jdbc.update("""
                UPDATE worker_assignment SET ended_by = ?, valid_during = daterange(lower(valid_during),
                    least(coalesce(upper(valid_during), 'infinity'::date),
                        greatest(CAST(? AS date), lower(valid_during) + 1)))
                WHERE tenant_id = ? AND id = ? AND ended_by IS NULL
                """, member, today, tenant, assignment);
    }

    /** Locks the worker row, so two changes to one worker run one after the other. */
    private Status status(UUID tenant, UUID worker) {
        return jdbc.queryForList("SELECT status FROM worker WHERE tenant_id = ? AND id = ? FOR UPDATE", String.class,
                tenant, worker).stream().findFirst().map(Status::valueOf).orElseThrow(Workers::notFound);
    }

    private Kind kind(UUID tenant, UUID worker) {
        return jdbc.queryForList("SELECT kind FROM worker WHERE tenant_id = ? AND id = ?", String.class, tenant, worker)
                .stream().findFirst().map(Kind::valueOf).orElseThrow(Workers::notFound);
    }

    private void requireUnit(UUID tenant, UUID unit) {
        if (jdbc.queryForObject("SELECT count(*) FROM society_unit WHERE tenant_id = ? AND id = ?", Integer.class,
                tenant, unit) == 0) {
            throw notFound();
        }
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Worker record not found");
    }
}
