package com.societix.gate.internal;

import com.societix.gate.vehicles.VehicleKind;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Parking areas, slots and dated allotments (SOC-127). The committee manages all three. Overlapping
 * allotments of a slot are refused by a database exclusion constraint, and nothing is deleted: areas
 * and slots are retired and allotments are released.
 */
@Service
public class Parking {

    public static final int MAX_BULK_SLOTS = 500;

    private static final String NO_OVERLAP = "parking_allotment_no_overlap";
    private static final String SELECT_AREA = """
            SELECT area.id, area.name, area.kind, area.covered, area.active,
                (SELECT count(*) FROM parking_slot slot WHERE slot.tenant_id = area.tenant_id
                    AND slot.area_id = area.id AND slot.status = 'ACTIVE') AS active_slots
            FROM parking_area area WHERE area.tenant_id = ?
            """;
    private static final String SELECT_SLOT =
            "SELECT id, area_id, label, vehicle_kind, status FROM parking_slot WHERE tenant_id = ?";
    private static final String SELECT_ALLOTMENT = """
            SELECT id, slot_id, unit_id, vehicle_id, lower(valid_during) AS valid_from,
                CASE WHEN cancelled THEN lower(valid_during) ELSE upper(valid_during) END AS valid_until,
                allotted_by, allotted_at, released_by, released_at
            FROM parking_allotment WHERE tenant_id = ?
            """;
    /** In force today or later: not released, and not already past its last day. */
    private static final String SLOT_IN_FORCE = """
            SELECT count(*) FROM parking_allotment WHERE tenant_id = ? AND slot_id = ?
                AND released_at IS NULL AND (upper(valid_during) IS NULL OR upper(valid_during) > CAST(? AS date))
            """;
    private static final String AREA_IN_FORCE = """
            SELECT count(*) FROM parking_allotment allotment
            JOIN parking_slot slot ON slot.tenant_id = allotment.tenant_id AND slot.id = allotment.slot_id
            WHERE allotment.tenant_id = ? AND slot.area_id = ? AND allotment.released_at IS NULL
                AND (upper(allotment.valid_during) IS NULL OR upper(allotment.valid_during) > CAST(? AS date))
            """;
    private static final String SAME_ALLOTMENT = SELECT_ALLOTMENT + """
                AND slot_id = ? AND unit_id = ? AND vehicle_id IS NOT DISTINCT FROM ? AND released_at IS NULL
                AND valid_during = daterange(CAST(? AS date), CAST(? AS date))
            """;
    private static final String INSERT_ALLOTMENT = """
            INSERT INTO parking_allotment (tenant_id, id, slot_id, unit_id, vehicle_id, valid_during, allotted_by)
            VALUES (?, ?, ?, ?, ?, daterange(CAST(? AS date), CAST(? AS date)), ?)
            """;
    private static final String MATCHING_VEHICLE = """
            SELECT count(*) FROM vehicle
            WHERE tenant_id = ? AND id = ? AND unit_id = ? AND status = 'ACTIVE' AND kind = ?
            """;
    private static final String LIST_ALLOTMENTS = SELECT_ALLOTMENT + """
                AND (CAST(? AS uuid) IS NULL OR unit_id = ?) AND (CAST(? AS uuid) IS NULL OR slot_id = ?)
                AND (NOT ? OR (released_at IS NULL
                    AND (upper(valid_during) IS NULL OR upper(valid_during) > CAST(? AS date))))
                AND (CAST(? AS date) IS NULL OR (lower(valid_during), id) < (CAST(? AS date), CAST(? AS uuid)))
            ORDER BY lower(valid_during) DESC, id DESC LIMIT ?
            """;
    private static final RowMapper<Area> AREA = (rs, row) -> new Area(GateVisits.id(rs, "id"), rs.getString("name"),
            AreaKind.valueOf(rs.getString("kind")), rs.getBoolean("covered"), rs.getBoolean("active"),
            rs.getInt("active_slots"));
    private static final RowMapper<Slot> SLOT = (rs, row) -> new Slot(GateVisits.id(rs, "id"),
            GateVisits.id(rs, "area_id"), rs.getString("label"), VehicleKind.valueOf(rs.getString("vehicle_kind")),
            rs.getString("status"));
    private static final RowMapper<Allotment> ALLOTMENT = Parking::allotment;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final BusinessCalendar calendar;

    Parking(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, BusinessCalendar calendar) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.calendar = calendar;
    }

    public enum AreaKind { RESIDENT, VISITOR }

    public record Area(UUID id, String name, AreaKind kind, boolean covered, boolean active, int activeSlots) {}

    public record Slot(UUID id, UUID areaId, String label, VehicleKind vehicleKind, String status) {}

    public record AreaDetail(Area area, List<Slot> slots) {}

    /** {@code validUntil} is the first day the slot is free again; null while open-ended. */
    public record Allotment(UUID id, UUID slotId, UUID unitId, UUID vehicleId, LocalDate validFrom,
                            LocalDate validUntil, String status, UUID allottedBy, Instant allottedAt,
                            UUID releasedBy, Instant releasedAt) {}

    /** {@code validFrom} is today when null; {@code validUntil} is open-ended when null. */
    public record NewAllotment(UUID slotId, UUID unitId, UUID vehicleId, LocalDate validFrom, LocalDate validUntil) {}

    public record BulkSlots(int created, int existing, List<Slot> slots) {}

    @Transactional(readOnly = true)
    public List<Area> areas(UUID tenant) {
        tenantSql.setTenant(tenant);
        return jdbc.query(SELECT_AREA + " ORDER BY area.name, area.id", AREA, tenant);
    }

    @Transactional(readOnly = true)
    public AreaDetail area(UUID tenant, UUID area) {
        tenantSql.setTenant(tenant);
        return new AreaDetail(findArea(tenant, area), jdbc.query(SELECT_SLOT + " AND area_id = ? ORDER BY label, id",
                SLOT, tenant, area));
    }

    /** Creates an area. Repeating the same request returns the area that exists. */
    @Transactional
    public Area createArea(UUID tenant, String name, AreaKind kind, boolean covered) {
        tenantSql.setTenant(tenant);
        jdbc.update("""
                INSERT INTO parking_area (tenant_id, id, name, kind, covered) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, name) DO NOTHING
                """, tenant, UUID.randomUUID(), name.strip(), kind.name(), covered);
        Area area = jdbc.queryForObject(SELECT_AREA + " AND area.name = ?", AREA, tenant, name.strip());
        if (area.kind() != kind || area.covered() != covered || !area.active()) {
            throw conflict("A different parking area already uses this name");
        }
        return area;
    }

    /** Creates slots {@code prefix + number} for a number range. Labels that exist are left as they are. */
    @Transactional
    public BulkSlots createSlots(UUID tenant, UUID area, String prefix, int from, int to, VehicleKind kind) {
        tenantSql.setTenant(tenant);
        if (from < 0 || to < from || to - from + 1 > MAX_BULK_SLOTS) {
            throw GateVisits.badRequest("Give a range of 1 to " + MAX_BULK_SLOTS + " slot numbers, from 0 upwards");
        }
        if (!findArea(tenant, area).active()) {
            throw conflict("A retired parking area takes no new slots");
        }
        // Numbers are padded to the width of the last one, so labels sort: B-01 ... B-40.
        int width = Integer.toString(to).length();
        int created = 0;
        List<String> labels = new ArrayList<>();
        for (int number = from; number <= to; number++) {
            String digits = Integer.toString(number);
            String label = prefix.strip() + "0".repeat(width - digits.length()) + digits;
            labels.add(label);
            created += jdbc.update("""
                    INSERT INTO parking_slot (tenant_id, id, area_id, label, vehicle_kind) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, area_id, label) DO NOTHING
                    """, tenant, UUID.randomUUID(), area, label, kind.name());
        }
        List<Slot> slots = jdbc.query(SELECT_SLOT + " AND area_id = ? AND label = ANY (?) ORDER BY label, id", SLOT,
                tenant, area, labels.toArray(String[]::new));
        return new BulkSlots(created, labels.size() - created, slots);
    }

    /** Retires an area and its slots. Refused while any of its slots has an allotment in force. */
    @Transactional
    public Area retireArea(UUID tenant, UUID area) {
        tenantSql.setTenant(tenant);
        // Serialised with allotting, so a slot cannot gain an allotment while its area is retired.
        lock(tenant);
        findArea(tenant, area);
        if (jdbc.queryForObject(AREA_IN_FORCE, Integer.class, tenant, area, calendar.today(tenant)) > 0) {
            throw conflict("Release the area's allotments before retiring it");
        }
        jdbc.update("UPDATE parking_slot SET status = 'RETIRED' WHERE tenant_id = ? AND area_id = ? AND status = 'ACTIVE'",
                tenant, area);
        jdbc.update("UPDATE parking_area SET active = false WHERE tenant_id = ? AND id = ? AND active", tenant, area);
        return findArea(tenant, area);
    }

    /** Retires one slot. Refused while it has an allotment in force. */
    @Transactional
    public Slot retireSlot(UUID tenant, UUID slot) {
        tenantSql.setTenant(tenant);
        lock(tenant);
        findSlot(tenant, slot);
        if (jdbc.queryForObject(SLOT_IN_FORCE, Integer.class, tenant, slot, calendar.today(tenant)) > 0) {
            throw conflict("Release the slot's allotment before retiring it");
        }
        jdbc.update("UPDATE parking_slot SET status = 'RETIRED' WHERE tenant_id = ? AND id = ? AND status = 'ACTIVE'",
                tenant, slot);
        return findSlot(tenant, slot);
    }

    /**
     * Allots a slot to a unit from {@code validFrom} (today when null) up to, not including,
     * {@code validUntil} (open-ended when null). Repeating the same request returns the allotment that
     * exists; any other overlap is refused by the database.
     */
    @Transactional
    public Allotment allot(UUID tenant, UUID identity, NewAllotment request) {
        tenantSql.setTenant(tenant);
        lock(tenant);
        LocalDate from = request.validFrom() == null ? calendar.today(tenant) : request.validFrom();
        LocalDate until = request.validUntil();
        if (until != null && !until.isAfter(from)) {
            throw GateVisits.badRequest("validUntil must be after validFrom");
        }
        requireAllottable(tenant, request);
        Optional<Allotment> same = jdbc.query(SAME_ALLOTMENT, ALLOTMENT, tenant, request.slotId(), request.unitId(),
                request.vehicleId(), from, until).stream().findFirst();
        if (same.isPresent()) {
            return same.get();
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.update(INSERT_ALLOTMENT, tenant, id, request.slotId(), request.unitId(), request.vehicleId(), from,
                    until, member(tenant, identity));
        } catch (DataIntegrityViolationException exception) {
            if (exception.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())
                    && String.valueOf(sql.getMessage()).contains(NO_OVERLAP)) {
                throw conflict("The slot is already allotted for some of these dates");
            }
            throw exception;
        }
        return findAllotment(tenant, id);
    }

    /** The slot must be an active resident slot; the unit and, if given, a matching vehicle must exist. */
    private void requireAllottable(UUID tenant, NewAllotment request) {
        Slot slot = findSlot(tenant, request.slotId());
        Area area = findArea(tenant, slot.areaId());
        if (!"ACTIVE".equals(slot.status()) || !area.active()) {
            throw conflict("A retired slot cannot be allotted");
        }
        if (area.kind() != AreaKind.RESIDENT) {
            throw conflict("A visitor parking slot cannot be allotted to a unit");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM society_unit WHERE tenant_id = ? AND id = ?",
                Integer.class, tenant, request.unitId()) == 0) {
            throw notFound();
        }
        if (request.vehicleId() != null && jdbc.queryForObject(MATCHING_VEHICLE, Integer.class, tenant,
                request.vehicleId(), request.unitId(), slot.vehicleKind().name()) == 0) {
            throw GateVisits.badRequest("The vehicle must be an active " + slot.vehicleKind() + " of this unit");
        }
    }

    /** Ends an allotment today. Releasing it again returns the first release. */
    @Transactional
    public Allotment release(UUID tenant, UUID identity, UUID allotment) {
        tenantSql.setTenant(tenant);
        lock(tenant);
        Allotment current = findAllotment(tenant, allotment);
        if (current.releasedAt() != null) {
            return current;
        }
        // Preserve the original range for a cancellation. It occupies no dates, even on day one.
        LocalDate today = calendar.today(tenant);
        jdbc.update("""
                UPDATE parking_allotment
                SET cancelled = lower(valid_during) >= ?,
                    valid_during = CASE WHEN lower(valid_during) >= ? THEN valid_during
                        ELSE valid_during * daterange(NULL, CAST(? AS date)) END,
                    released_by = ?
                WHERE tenant_id = ? AND id = ?
                """, today, today, today, member(tenant, identity), tenant, allotment);
        return findAllotment(tenant, allotment);
    }

    @Transactional(readOnly = true)
    public Allotment allotment(UUID tenant, UUID allotment) {
        tenantSql.setTenant(tenant);
        return findAllotment(tenant, allotment);
    }

    @Transactional(readOnly = true)
    public CursorPage<Allotment> allotments(UUID tenant, UUID unit, UUID slot, boolean activeOnly,
                                             Integer limit, String cursor) {
        tenantSql.setTenant(tenant);
        int size = Cursors.limit(limit);
        String key = Cursors.decode(cursor);
        LocalDate from = null;
        UUID id = null;
        if (key != null) {
            String[] parts = key.split("/", -1);
            if (parts.length != 2) {
                throw Cursors.invalidCursor();
            }
            try {
                from = LocalDate.parse(parts[0]);
                id = UUID.fromString(parts[1]);
            } catch (DateTimeParseException | IllegalArgumentException invalid) {
                throw Cursors.invalidCursor();
            }
        }
        List<Allotment> rows = jdbc.query(LIST_ALLOTMENTS, ALLOTMENT, tenant, unit, unit, slot, slot,
                activeOnly, calendar.today(tenant), from, from, id, size + 1);
        return CursorPage.of(rows, size, row -> row.validFrom() + "/" + row.id());
    }

    private Area findArea(UUID tenant, UUID area) {
        return jdbc.query(SELECT_AREA + " AND area.id = ?", AREA, tenant, area).stream().findFirst()
                .orElseThrow(Parking::notFound);
    }

    private Slot findSlot(UUID tenant, UUID slot) {
        return jdbc.query(SELECT_SLOT + " AND id = ?", SLOT, tenant, slot).stream().findFirst()
                .orElseThrow(Parking::notFound);
    }

    private Allotment findAllotment(UUID tenant, UUID allotment) {
        return jdbc.query(SELECT_ALLOTMENT + " AND id = ?", ALLOTMENT, tenant, allotment).stream().findFirst()
                .orElseThrow(Parking::notFound);
    }

    private void lock(UUID tenant) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", row -> {}, "societix.parking:" + tenant);
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static Allotment allotment(ResultSet rs, int row) throws SQLException {
        Instant releasedAt = GateVisits.time(rs, "released_at");
        return new Allotment(GateVisits.id(rs, "id"), GateVisits.id(rs, "slot_id"), GateVisits.id(rs, "unit_id"),
                GateVisits.id(rs, "vehicle_id"), rs.getObject("valid_from", LocalDate.class),
                rs.getObject("valid_until", LocalDate.class), releasedAt == null ? "ACTIVE" : "RELEASED",
                GateVisits.id(rs, "allotted_by"), GateVisits.time(rs, "allotted_at"),
                GateVisits.id(rs, "released_by"), releasedAt);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Parking record not found");
    }
}
