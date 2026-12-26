package com.societix.gate.internal;

import com.societix.gate.vehicles.RegistrationInUseException;
import com.societix.gate.vehicles.TagKind;
import com.societix.gate.vehicles.VehicleKind;
import com.societix.gate.vehicles.VehicleRegister;
import com.societix.platform.authorization.UnitAccess;
import com.societix.platform.authorization.UnitAccessPolicy;
import com.societix.platform.authorization.UnitPurpose;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The vehicle register (SOC-126). Vehicles belong to a unit and are retired, never deleted. A unit's
 * occupants and the committee manage its vehicles; guards see registration numbers masked.
 * Registration numbers and tag references are never logged.
 */
@Service
public class Vehicles implements VehicleRegister {

    private static final String SELECT_VEHICLE = """
            SELECT vehicle.id, vehicle.unit_id, unit.unit_label, COALESCE(b.name, unit.wing) AS wing,
                vehicle.registration_no_normalised,
                vehicle.registration_display, vehicle.kind, vehicle.make_model, vehicle.owner_membership_id,
                vehicle.status, lower(vehicle.valid_during) AS registered_at, upper(vehicle.valid_during) AS retired_at
            FROM vehicle JOIN society_unit unit ON unit.tenant_id = vehicle.tenant_id AND unit.id = vehicle.unit_id
            LEFT JOIN society_block b ON b.tenant_id = unit.tenant_id AND b.id = unit.block_id
            WHERE vehicle.tenant_id = ?
            """;
    private static final String UNIT_VEHICLES = SELECT_VEHICLE + """
                AND vehicle.unit_id = ? AND (? OR vehicle.status = 'ACTIVE')
            ORDER BY vehicle.registration_no_normalised, vehicle.id
            """;
    private static final RowMapper<Vehicle> VEHICLE = (rs, row) -> new Vehicle(
            GateVisits.id(rs, "id"), GateVisits.id(rs, "unit_id"), rs.getString("unit_label"), rs.getString("wing"),
            rs.getString("registration_no_normalised"), rs.getString("registration_display"),
            VehicleKind.valueOf(rs.getString("kind")), rs.getString("make_model"),
            GateVisits.id(rs, "owner_membership_id"), rs.getString("status"),
            GateVisits.time(rs, "registered_at"), GateVisits.time(rs, "retired_at"), List.of());
    private static final RowMapper<Tag> TAG = (rs, row) -> new Tag(
            GateVisits.id(rs, "id"), TagKind.valueOf(rs.getString("kind")), rs.getObject("issued_on", LocalDate.class),
            rs.getObject("returned_on", LocalDate.class));

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final BusinessCalendar calendar;
    private final UnitAccessPolicy access;

    Vehicles(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, BusinessCalendar calendar,
             UnitAccessPolicy access) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.calendar = calendar;
        this.access = access;
    }

    public record Vehicle(UUID id, UUID unitId, String unitLabel, String wing, String normalisedRegistration,
                          String registrationNumber, VehicleKind kind, String makeModel, UUID ownerMembershipId,
                          String status, Instant registeredAt, Instant retiredAt, List<Tag> tags) {
        Vehicle withTags(List<Tag> issued) {
            return new Vehicle(id, unitId, unitLabel, wing, normalisedRegistration, registrationNumber, kind, makeModel,
                    ownerMembershipId, status, registeredAt, retiredAt, issued);
        }
    }

    public record Tag(UUID id, TagKind kind, LocalDate issuedOn, LocalDate returnedOn) {}

    /** A tag to issue; {@code issuedOn} is today when null. */
    public record NewTag(TagKind kind, String reference, LocalDate issuedOn) {}

    /** A unit's vehicles, for its occupants and the committee. {@code manager} is true for the committee. */
    @Transactional(readOnly = true)
    public List<Vehicle> ofUnit(UUID tenant, UUID identity, UUID unit, boolean manager, boolean includeRetired) {
        tenantSql.setTenant(tenant);
        requireUnitAccess(tenant, identity, unit, manager);
        return jdbc.query(UNIT_VEHICLES, VEHICLE, tenant, unit, includeRetired)
                .stream().map(vehicle -> vehicle.withTags(tags(tenant, vehicle.id()))).toList();
    }

    @Transactional(readOnly = true)
    public Vehicle one(UUID tenant, UUID identity, UUID unit, UUID vehicle, boolean manager) {
        tenantSql.setTenant(tenant);
        requireUnitAccess(tenant, identity, unit, manager);
        return find(tenant, unit, vehicle);
    }

    /** The active vehicles of the units the caller lives in. */
    @Transactional(readOnly = true)
    public List<Vehicle> mine(UUID tenant, UUID identity) {
        tenantSql.setTenant(tenant);
        UUID[] units = access.units(tenant, member(tenant, identity), access.today(tenant)).stream()
                .filter(unit -> unit.allows(UnitPurpose.MANAGE_VEHICLES))
                .map(UnitAccess::unitId).toArray(UUID[]::new);
        if (units.length == 0) {
            return List.of();
        }
        return jdbc.query(SELECT_VEHICLE + " AND vehicle.status = 'ACTIVE' AND vehicle.unit_id = ANY (?)"
                + " ORDER BY vehicle.registration_no_normalised, vehicle.id", VEHICLE, tenant, units).stream()
                .map(vehicle -> vehicle.withTags(tags(tenant, vehicle.id()))).toList();
    }

    @Transactional
    public Vehicle add(UUID tenant, UUID identity, boolean manager, NewVehicle request) {
        tenantSql.setTenant(tenant);
        requireUnitAccess(tenant, identity, request.unitId(), manager);
        if (!manager && request.ownerMembershipId() != null) {
            throw new AccessDeniedException("Only the committee may assign a vehicle owner");
        }
        KnownVehicle known = store(tenant, request, member(tenant, identity));
        return find(tenant, request.unitId(), known.vehicleId());
    }

    /** Retires a vehicle and returns its tags. Retiring it again changes nothing. */
    @Transactional
    public void retire(UUID tenant, UUID identity, UUID unit, UUID vehicle, boolean manager) {
        tenantSql.setTenant(tenant);
        requireUnitAccess(tenant, identity, unit, manager);
        lockVehicle(tenant, unit, vehicle);
        jdbc.update("UPDATE vehicle SET status = 'RETIRED' WHERE tenant_id = ? AND id = ? AND status = 'ACTIVE'",
                tenant, vehicle);
        jdbc.update("UPDATE vehicle_tag SET returned_on = greatest(issued_on, CAST(? AS date)) WHERE tenant_id = ? AND vehicle_id = ?"
                + " AND returned_on IS NULL", calendar.today(tenant), tenant, vehicle);
    }

    /** Issues a tag under an id the client chose, so a retry with the same id changes nothing. */
    @Transactional
    public Vehicle issueTag(UUID tenant, UUID identity, UUID unit, UUID vehicle, UUID tagId, NewTag tag) {
        TagKind kind = tag.kind();
        tenantSql.setTenant(tenant);
        if (!"ACTIVE".equals(lockVehicle(tenant, unit, vehicle))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A retired vehicle cannot be issued a tag");
        }
        String hash = tagHash(tenant, kind, tag.reference());
        try {
            jdbc.update("""
                    INSERT INTO vehicle_tag (tenant_id, id, vehicle_id, kind, tag_ref_hash, issued_on, issued_by)
                    VALUES (?, ?, ?, ?, ?, CAST(? AS date), ?) ON CONFLICT (tenant_id, id) DO NOTHING
                    """, tenant, tagId, vehicle, kind.name(), hash,
                    tag.issuedOn() == null ? calendar.today(tenant) : tag.issuedOn(), member(tenant, identity));
        } catch (DuplicateKeyException _) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This tag is in use on another vehicle");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM vehicle_tag WHERE tenant_id = ? AND id = ? AND vehicle_id = ?"
                + " AND kind = ? AND tag_ref_hash = ?", Integer.class, tenant, tagId, vehicle, kind.name(), hash) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A different tag uses this ID");
        }
        return find(tenant, unit, vehicle);
    }

    @Transactional
    public Vehicle returnTag(UUID tenant, UUID unit, UUID vehicle, UUID tagId) {
        tenantSql.setTenant(tenant);
        find(tenant, unit, vehicle);
        if (jdbc.queryForObject("SELECT count(*) FROM vehicle_tag WHERE tenant_id = ? AND id = ? AND vehicle_id = ?",
                Integer.class, tenant, tagId, vehicle) == 0) {
            throw notFound();
        }
        jdbc.update("UPDATE vehicle_tag SET returned_on = greatest(issued_on, CAST(? AS date)) WHERE tenant_id = ? AND id = ?"
                + " AND returned_on IS NULL", calendar.today(tenant), tenant, tagId);
        return find(tenant, unit, vehicle);
    }

    /** Active vehicles for a guard: by exact registration number, or all of one unit. */
    @Transactional(readOnly = true)
    public List<Vehicle> forGuard(UUID tenant, String registrationNumber, UUID unit) {
        tenantSql.setTenant(tenant);
        if (registrationNumber != null) {
            return jdbc.query(SELECT_VEHICLE + " AND vehicle.status = 'ACTIVE' AND vehicle.registration_no_normalised = ?",
                    VEHICLE, tenant, normalised(registrationNumber));
        }
        return jdbc.query(SELECT_VEHICLE + " AND vehicle.status = 'ACTIVE' AND vehicle.unit_id = ?"
                + " ORDER BY vehicle.registration_no_normalised, vehicle.id", VEHICLE, tenant, unit);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<KnownVehicle> findActive(UUID tenantId, String registrationNumber) {
        tenantSql.setTenant(tenantId);
        return jdbc.query("SELECT id, unit_id, kind FROM vehicle WHERE tenant_id = ? AND status = 'ACTIVE'"
                        + " AND registration_no_normalised = ?", Vehicles::known, tenantId,
                VehicleRegister.normalise(registrationNumber)).stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<KnownVehicle> findByTag(UUID tenantId, TagKind kind, String tagReference) {
        tenantSql.setTenant(tenantId);
        return jdbc.query("""
                SELECT vehicle.id, vehicle.unit_id, vehicle.kind FROM vehicle_tag tag
                JOIN vehicle ON vehicle.tenant_id = tag.tenant_id AND vehicle.id = tag.vehicle_id
                WHERE tag.tenant_id = ? AND tag.kind = ? AND tag.tag_ref_hash = ? AND tag.returned_on IS NULL
                    AND vehicle.status = 'ACTIVE'
                """, Vehicles::known, tenantId, kind.name(), tagHash(tenantId, kind, tagReference)).stream().findFirst();
    }

    @Override
    @Transactional
    public KnownVehicle register(UUID tenantId, NewVehicle vehicle, UUID registeredByMembershipId) {
        tenantSql.setTenant(tenantId);
        return store(tenantId, vehicle, registeredByMembershipId);
    }

    private KnownVehicle store(UUID tenantId, NewVehicle vehicle, UUID registeredByMembershipId) {
        String normalised = VehicleRegister.normalise(vehicle.registrationNumber());
        if (jdbc.queryForObject("SELECT count(*) FROM society_unit WHERE tenant_id = ? AND id = ?",
                Integer.class, tenantId, vehicle.unitId()) == 0) {
            throw notFound();
        }
        jdbc.update("""
                INSERT INTO vehicle (tenant_id, id, unit_id, owner_membership_id, registration_no_normalised,
                    registration_display, kind, make_model, registered_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, registration_no_normalised) WHERE status = 'ACTIVE' DO NOTHING
                """, tenantId, UUID.randomUUID(), vehicle.unitId(), vehicle.ownerMembershipId(), normalised,
                display(vehicle.registrationNumber()), vehicle.kind().name(),
                vehicle.makeModel() == null || vehicle.makeModel().isBlank() ? null : vehicle.makeModel().strip(),
                registeredByMembershipId);
        KnownVehicle active = jdbc.queryForObject("SELECT id, unit_id, kind FROM vehicle WHERE tenant_id = ?"
                + " AND status = 'ACTIVE' AND registration_no_normalised = ?", Vehicles::known, tenantId, normalised);
        if (!active.unitId().equals(vehicle.unitId())) {
            throw new RegistrationInUseException();
        }
        return active;
    }

    /** Serialize tag issuance with retirement, then check the status of the locked row. */
    private String lockVehicle(UUID tenant, UUID unit, UUID vehicle) {
        return jdbc.queryForList("SELECT status FROM vehicle WHERE tenant_id = ? AND unit_id = ? AND id = ? FOR UPDATE",
                String.class, tenant, unit, vehicle).stream().findFirst().orElseThrow(Vehicles::notFound);
    }

    private Vehicle find(UUID tenant, UUID unit, UUID vehicle) {
        return jdbc.query(SELECT_VEHICLE + " AND vehicle.unit_id = ? AND vehicle.id = ?", VEHICLE, tenant, unit, vehicle)
                .stream().findFirst().map(found -> found.withTags(tags(tenant, vehicle))).orElseThrow(Vehicles::notFound);
    }

    private List<Tag> tags(UUID tenant, UUID vehicle) {
        return jdbc.query("SELECT id, kind, issued_on, returned_on FROM vehicle_tag WHERE tenant_id = ?"
                + " AND vehicle_id = ? ORDER BY issued_on, id", TAG, tenant, vehicle);
    }

    /** The committee reaches every unit; anyone else only a unit they live in. A hidden unit is a 404. */
    private void requireUnitAccess(UUID tenant, UUID identity, UUID unit, boolean manager) {
        if (!manager) {
            access.require(tenant, member(tenant, identity), unit, UnitPurpose.MANAGE_VEHICLES);
        } else if (jdbc.queryForObject("SELECT count(*) FROM society_unit WHERE tenant_id = ? AND id = ?",
                Integer.class, tenant, unit) == 0) {
            throw notFound();
        }
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static String normalised(String registrationNumber) {
        try {
            return VehicleRegister.normalise(registrationNumber);
        } catch (IllegalArgumentException exception) {
            throw GateVisits.badRequest(exception.getMessage());
        }
    }

    private static String display(String registrationNumber) {
        return registrationNumber.strip().toUpperCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** Salted with the society, so the same tag reference in two societies gives unrelated hashes. */
    private static String tagHash(UUID tenant, TagKind kind, String reference) {
        String cleaned = reference == null ? "" : reference.strip().toUpperCase(java.util.Locale.ROOT);
        if (cleaned.isEmpty() || cleaned.length() > 64) {
            throw GateVisits.badRequest("A tag reference has 1 to 64 characters");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((tenant + ":" + kind + ":" + cleaned).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static KnownVehicle known(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new KnownVehicle(GateVisits.id(rs, "id"), GateVisits.id(rs, "unit_id"),
                VehicleKind.valueOf(rs.getString("kind")));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Vehicle or unit not found");
    }
}
