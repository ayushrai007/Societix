package com.societix.amenities.internal;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Amenity set-up (SOC-240): amenities, their units, weekly slot templates, closures and versioned
 * booking rules. Nothing is deleted. Every change to one amenity locks its row first, so two
 * changes to the same amenity run one after the other.
 */
@Service
public class Amenities {

    /** A closure longer than this is refused; switch the amenity off instead. */
    static final Duration LONGEST_CLOSURE = Duration.ofDays(366);

    private static final String SELECT_AMENITY =
            "SELECT id, name, location, kind, active, version, created_at FROM amenity WHERE tenant_id = ?";
    private static final String BY_ID = " AND id = ?";
    private static final String ACTIVE = "active";
    private static final String LIST = SELECT_AMENITY + """
                AND (CAST(? AS boolean) IS NULL OR active = ?)
                AND (CAST(? AS text) IS NULL OR (lower(btrim(name)), id) > (?, CAST(? AS uuid)))
            ORDER BY lower(btrim(name)), id LIMIT ?
            """;
    private static final String SELECT_POLICY = """
            SELECT id, version, advance_days, max_per_unit_per_period, approval_required, fee_minor, deposit_minor,
                guest_allowed, guest_fee_minor, cooldown_minutes, rules_text, restriction_bylaw_reference,
                lower(valid_during) AS valid_from, upper(valid_during) AS valid_to
            FROM amenity_policy WHERE tenant_id = ? AND amenity_id = ?
            """;
    private static final String INSERT_POLICY = """
            INSERT INTO amenity_policy (tenant_id, id, amenity_id, version, advance_days, max_per_unit_per_period,
                approval_required, fee_minor, deposit_minor, guest_allowed, guest_fee_minor, cooldown_minutes,
                rules_text, restriction_bylaw_reference, valid_during, created_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, tstzrange(?, NULL), ?)
            """;
    private static final String END_POLICY = """
            UPDATE amenity_policy SET valid_during = tstzrange(lower(valid_during), ?)
            WHERE tenant_id = ? AND amenity_id = ? AND upper_inf(valid_during)
            """;
    private static final String OVERLAPPING_SLOT = """
            SELECT count(*) FROM amenity_slot_template
            WHERE tenant_id = ? AND amenity_id = ? AND weekday = ? AND active
                AND local_start < CAST(? AS time) + make_interval(mins => ?)
                AND local_start + make_interval(mins => duration_minutes) > CAST(? AS time)
            """;
    private static final String SELECT_CLOSURE =
            "SELECT id, starts_at, ends_at, reason, cancelled_at FROM amenity_closure WHERE tenant_id = ?";
    private static final String OPEN_CLOSURES = SELECT_CLOSURE
            + " AND amenity_id = ? AND cancelled_at IS NULL AND ends_at > ? AND starts_at < ? ORDER BY starts_at, id";
    private static final RowMapper<Amenity> AMENITY = Amenities::amenity;
    private static final RowMapper<Policy> POLICY = Amenities::policy;
    private static final RowMapper<Unit> UNIT = (rs, row) ->
            new Unit(rs.getObject("id", UUID.class), rs.getString("label"), rs.getBoolean(ACTIVE));
    private static final RowMapper<SlotTemplate> SLOT = (rs, row) -> new SlotTemplate(rs.getObject("id", UUID.class),
            DayOfWeek.of(rs.getInt("weekday")), rs.getObject("local_start", LocalTime.class),
            rs.getInt("duration_minutes"), rs.getInt("capacity"), rs.getBoolean(ACTIVE));
    private static final RowMapper<Closure> CLOSURE = (rs, row) -> new Closure(rs.getObject("id", UUID.class),
            rs.getTimestamp("starts_at").toInstant(), rs.getTimestamp("ends_at").toInstant(), rs.getString("reason"),
            instant(rs.getTimestamp("cancelled_at")));

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final BusinessCalendar calendar;

    Amenities(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, BusinessCalendar calendar) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.calendar = calendar;
    }

    public enum Kind { EXCLUSIVE, SHARED_CAPACITY }

    /** In a list, {@code units}, {@code slotTemplates} and {@code currentPolicy} are left out. */
    public record Amenity(UUID id, String name, String location, Kind kind, boolean active, long version,
                          Instant createdAt, List<Unit> units, List<SlotTemplate> slotTemplates,
                          Policy currentPolicy) {}

    public record Unit(UUID id, String label, boolean active) {}

    /** {@code localStart} is a time of day in the society's time zone. */
    public record SlotTemplate(UUID id, DayOfWeek weekday, LocalTime localStart, int durationMinutes, int capacity,
                               boolean active) {}

    /** One version of the booking rules. {@code validTo} is null while it is the current version. */
    public record Policy(UUID id, int version, @JsonUnwrapped Rules rules, Instant validFrom, Instant validTo) {}

    /**
     * The ten booking rules. Money is in paise. {@code maxPerUnitPerPeriod} counts one flat's bookings
     * in a calendar month and is null for no limit. {@code restrictionBylawReference} names the bylaw
     * that allows refusing a member in arrears; null means nobody is refused for arrears.
     */
    public record Rules(int advanceDays, Integer maxPerUnitPerPeriod, boolean approvalRequired, long feeMinor,
                        long depositMinor, boolean guestAllowed, long guestFeeMinor, int cooldownMinutes,
                        String rulesText, String restrictionBylawReference) {}

    public record Closure(UUID id, Instant from, Instant to, String reason, Instant cancelledAt) {}

    /** A slot of one day that no closure covers. {@code unitIds} lists the units in use, if any. */
    public record Slot(UUID slotTemplateId, LocalTime localStart, Instant startsAt, Instant endsAt, int capacity,
                       List<UUID> unitIds) {}

    /** The open slots of one society-local day, and the closures that touch that day. */
    public record Availability(LocalDate date, String timezone, List<Slot> slots, List<Closure> closures) {}

    @Transactional(readOnly = true)
    public CursorPage<Amenity> page(UUID tenant, Boolean active, String cursorKey, int limit) {
        tenantSql.setTenant(tenant);
        String name = null;
        String id = null;
        if (cursorKey != null) {
            // The key is the last item's name and id, so equal names still page in a fixed order.
            int split = cursorKey.lastIndexOf('|');
            if (split < 0) {
                throw Cursors.invalidCursor();
            }
            name = cursorKey.substring(0, split);
            id = uuid(cursorKey.substring(split + 1));
        }
        return CursorPage.of(jdbc.query(LIST, AMENITY, tenant, active, active, name, name, id, limit + 1), limit,
                amenity -> amenity.name().strip().toLowerCase(Locale.ROOT) + "|" + amenity.id());
    }

    @Transactional(readOnly = true)
    public Amenity get(UUID tenant, UUID amenity) {
        tenantSql.setTenant(tenant);
        return detailed(tenant, find(tenant, amenity, false));
    }

    @Transactional
    public Amenity create(UUID tenant, UUID identity, String name, String location, Kind kind) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        UUID id = UUID.randomUUID();
        // The unique index decides: a second amenity of the same name adds nothing.
        if (jdbc.update("INSERT INTO amenity (tenant_id, id, name, location, kind, created_by) VALUES (?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (tenant_id, lower(btrim(name))) DO NOTHING", tenant, id, name.strip(), text(location),
                kind.name(), member) == 0) {
            throw conflict("An amenity with this name already exists");
        }
        return detailed(tenant, find(tenant, id, false));
    }

    /** Changes the name, location or active flag at {@code expectedVersion}. A null field keeps its value. */
    @Transactional
    public Amenity update(UUID tenant, UUID identity, UUID amenity, long expectedVersion, String name,
                          String location, Boolean active) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        Amenity current = find(tenant, amenity, true);
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("amenity", current.version());
        }
        String newName = name == null ? current.name() : name.strip();
        if (!newName.equalsIgnoreCase(current.name()) && number(
                "SELECT count(*) FROM amenity WHERE tenant_id = ? AND lower(btrim(name)) = lower(?) AND id <> ?",
                tenant, newName, amenity) > 0) {
            throw conflict("An amenity with this name already exists");
        }
        jdbc.update("UPDATE amenity SET name = ?, location = ?, active = ?, version = version + 1"
                + " WHERE tenant_id = ? AND id = ?", newName, location == null ? current.location() : text(location),
                active == null ? current.active() : active, tenant, amenity);
        return detailed(tenant, find(tenant, amenity, false));
    }

    @Transactional
    public Unit addUnit(UUID tenant, UUID identity, UUID amenity, String label) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        find(tenant, amenity, true);
        UUID id = UUID.randomUUID();
        if (jdbc.update("INSERT INTO amenity_unit (tenant_id, id, amenity_id, label) VALUES (?, ?, ?, ?)"
                + " ON CONFLICT (tenant_id, amenity_id, lower(btrim(label))) DO NOTHING", tenant, id, amenity,
                label.strip()) == 0) {
            throw conflict("This amenity already has a unit with this label");
        }
        return new Unit(id, label.strip(), true);
    }

    /** Takes a unit out of use. Doing it again changes nothing. */
    @Transactional
    public void deactivateUnit(UUID tenant, UUID identity, UUID amenity, UUID unit) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        find(tenant, amenity, true);
        if (jdbc.queryForList("SELECT id FROM amenity_unit WHERE tenant_id = ? AND amenity_id = ? AND id = ?",
                UUID.class, tenant, amenity, unit).isEmpty()) {
            throw notFound();
        }
        jdbc.update("UPDATE amenity_unit SET active = false WHERE tenant_id = ? AND id = ? AND active", tenant, unit);
    }

    /**
     * Adds a weekly slot. It must end on the day it starts and must not overlap another active slot
     * of the amenity on that weekday. A slot of an EXCLUSIVE amenity has a capacity of one.
     */
    @Transactional
    public SlotTemplate addSlotTemplate(UUID tenant, UUID identity, UUID amenity, DayOfWeek weekday,
                                        LocalTime localStart, int durationMinutes, int capacity) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        Amenity owner = find(tenant, amenity, true);
        if (localStart.getSecond() != 0 || localStart.getNano() != 0) {
            throw invalid("localStart must be a whole minute, such as 06:30");
        }
        if (localStart.toSecondOfDay() / 60 + durationMinutes > 24 * 60) {
            throw invalid("A slot must end on the day it starts");
        }
        if (owner.kind() == Kind.EXCLUSIVE && capacity != 1) {
            throw invalid("capacity must be 1 for an EXCLUSIVE amenity; add units for more than one court or room");
        }
        if (number(OVERLAPPING_SLOT, tenant, amenity, weekday.getValue(), localStart,
                durationMinutes, localStart) > 0) {
            throw conflict("This slot overlaps another active slot of the amenity on that weekday");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO amenity_slot_template (tenant_id, id, amenity_id, weekday, local_start,"
                + " duration_minutes, capacity) VALUES (?, ?, ?, ?, CAST(? AS time), ?, ?)", tenant, id, amenity,
                weekday.getValue(), localStart, durationMinutes, capacity);
        return new SlotTemplate(id, weekday, localStart, durationMinutes, capacity, true);
    }

    /** Takes a weekly slot out of use. Doing it again changes nothing. */
    @Transactional
    public void deactivateSlotTemplate(UUID tenant, UUID identity, UUID amenity, UUID slotTemplate) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        find(tenant, amenity, true);
        if (jdbc.queryForList("SELECT id FROM amenity_slot_template WHERE tenant_id = ? AND amenity_id = ? AND id = ?",
                UUID.class, tenant, amenity, slotTemplate).isEmpty()) {
            throw notFound();
        }
        jdbc.update("UPDATE amenity_slot_template SET active = false WHERE tenant_id = ? AND id = ? AND active", tenant,
                slotTemplate);
    }

    /**
     * Adds the next version of the booking rules and ends the current one at the same moment. Earlier
     * versions are never changed. With {@code expectedCurrentVersion}, the call is refused when another
     * version was added meanwhile (0 means no version exists yet).
     */
    @Transactional
    public Policy addPolicy(UUID tenant, UUID identity, UUID amenity, Integer expectedCurrentVersion, Rules rules) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        find(tenant, amenity, true);
        if (!rules.guestAllowed() && rules.guestFeeMinor() != 0) {
            throw invalid("guestFeeMinor must be 0 when guests are not allowed");
        }
        int current = number("SELECT coalesce(max(version), 0) FROM amenity_policy"
                + " WHERE tenant_id = ? AND amenity_id = ?", tenant, amenity);
        if (expectedCurrentVersion != null && expectedCurrentVersion != current) {
            throw new StaleVersionException("amenity policy", current);
        }
        // One moment ends the old version and starts the new one, so exactly one applies at any time.
        Timestamp now = jdbc.query("SELECT clock_timestamp()", (rs, row) -> rs.getTimestamp(1)).getFirst();
        jdbc.update(END_POLICY, now, tenant, amenity);
        UUID id = UUID.randomUUID();
        jdbc.update(INSERT_POLICY, tenant, id, amenity, current + 1, rules.advanceDays(), rules.maxPerUnitPerPeriod(),
                rules.approvalRequired(), rules.feeMinor(), rules.depositMinor(), rules.guestAllowed(),
                rules.guestFeeMinor(), rules.cooldownMinutes(), text(rules.rulesText()),
                text(rules.restrictionBylawReference()), now, member);
        return findPolicy(tenant, amenity, current + 1);
    }

    /** Every version of the rules, newest first. */
    @Transactional(readOnly = true)
    public List<Policy> policies(UUID tenant, UUID amenity) {
        tenantSql.setTenant(tenant);
        find(tenant, amenity, false);
        return jdbc.query(SELECT_POLICY + " ORDER BY version DESC", POLICY, tenant, amenity);
    }

    @Transactional(readOnly = true)
    public Policy policy(UUID tenant, UUID amenity, int version) {
        tenantSql.setTenant(tenant);
        return findPolicy(tenant, amenity, version);
    }

    @Transactional
    public Closure addClosure(UUID tenant, UUID identity, UUID amenity, Instant from, Instant to, String reason) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        find(tenant, amenity, true);
        if (!to.isAfter(from)) {
            throw invalid("to must be after from");
        }
        if (Duration.between(from, to).compareTo(LONGEST_CLOSURE) > 0) {
            throw invalid("A closure lasts at most 366 days; switch the amenity off for longer");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO amenity_closure (tenant_id, id, amenity_id, starts_at, ends_at, reason, created_by)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", tenant, id, amenity, Timestamp.from(from), Timestamp.from(to),
                reason.strip(), member);
        return findClosure(tenant, amenity, id);
    }

    /** Cancels a closure so its slots are open again. Doing it again changes nothing. */
    @Transactional
    public Closure cancelClosure(UUID tenant, UUID identity, UUID amenity, UUID closure) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        find(tenant, amenity, true);
        findClosure(tenant, amenity, closure);
        jdbc.update("UPDATE amenity_closure SET cancelled_at = clock_timestamp()"
                + " WHERE tenant_id = ? AND id = ? AND cancelled_at IS NULL", tenant, closure);
        return findClosure(tenant, amenity, closure);
    }

    /** The closures of an amenity that have not ended and are not cancelled, earliest first. */
    @Transactional(readOnly = true)
    public List<Closure> closures(UUID tenant, UUID amenity) {
        tenantSql.setTenant(tenant);
        find(tenant, amenity, false);
        return jdbc.query(SELECT_CLOSURE + " AND amenity_id = ? AND cancelled_at IS NULL AND ends_at > clock_timestamp()"
                + " ORDER BY starts_at, id", CLOSURE, tenant, amenity);
    }

    /**
     * The slots of one society-local day that no closure covers. A slot that a closure touches at all
     * is left out, as is a slot that starts in a gap or spans a time-zone transition. An amenity
     * that is switched off has no slots. Bookings do not exist yet (SOC-241),
     * so nothing else takes a slot away.
     */
    @Transactional(readOnly = true)
    public Availability availability(UUID tenant, UUID amenity, LocalDate date) {
        tenantSql.setTenant(tenant);
        Amenity owner = find(tenant, amenity, false);
        ZoneId zone = calendar.zone(tenant);
        Instant dayStart = date.atStartOfDay(zone).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant();
        List<Closure> closed = jdbc.query(OPEN_CLOSURES, CLOSURE, tenant, amenity, Timestamp.from(dayStart),
                Timestamp.from(dayEnd));
        if (!owner.active()) {
            return new Availability(date, zone.getId(), List.of(), closed);
        }
        List<UUID> units = jdbc.queryForList("SELECT id FROM amenity_unit WHERE tenant_id = ? AND amenity_id = ?"
                + " AND active ORDER BY lower(btrim(label)), id", UUID.class, tenant, amenity);
        List<Slot> slots = slotTemplates(tenant, amenity).stream()
                .filter(template -> template.active() && template.weekday().equals(date.getDayOfWeek()))
                .flatMap(template -> slot(template, date, zone.getRules(), units).stream())
                .filter(slot -> closed.stream().noneMatch(closure ->
                        closure.from().isBefore(slot.endsAt()) && closure.to().isAfter(slot.startsAt())))
                .toList();
        return new Availability(date, zone.getId(), slots, closed);
    }

    private static Optional<Slot> slot(SlotTemplate template, LocalDate date, ZoneRules rules, List<UUID> units) {
        LocalDateTime localStart = date.atTime(template.localStart());
        List<ZoneOffset> offsets = rules.getValidOffsets(localStart);
        if (offsets.isEmpty()) {
            return Optional.empty();
        }
        // Use the first occurrence when the local clock repeats. Keep the scheduled duration only
        // when the slot fits entirely on one side of the transition.
        Instant start = localStart.toInstant(offsets.getFirst());
        Instant end = start.plus(Duration.ofMinutes(template.durationMinutes()));
        ZoneOffsetTransition change = rules.nextTransition(start);
        if (change != null && change.getInstant().isBefore(end)) {
            return Optional.empty();
        }
        return Optional.of(new Slot(template.id(), template.localStart(), start, end, template.capacity(), units));
    }

    private Amenity detailed(UUID tenant, Amenity amenity) {
        List<Unit> units = jdbc.query("SELECT id, label, active FROM amenity_unit WHERE tenant_id = ? AND amenity_id = ?"
                + " ORDER BY lower(btrim(label)), id", UNIT, tenant, amenity.id());
        Policy current = jdbc.query(SELECT_POLICY + " AND upper_inf(valid_during)", POLICY, tenant, amenity.id())
                .stream().findFirst().orElse(null);
        return new Amenity(amenity.id(), amenity.name(), amenity.location(), amenity.kind(), amenity.active(),
                amenity.version(), amenity.createdAt(), units, slotTemplates(tenant, amenity.id()), current);
    }

    private List<SlotTemplate> slotTemplates(UUID tenant, UUID amenity) {
        return jdbc.query("SELECT id, weekday, local_start, duration_minutes, capacity, active"
                + " FROM amenity_slot_template WHERE tenant_id = ? AND amenity_id = ?"
                + " ORDER BY weekday, local_start, id", SLOT, tenant, amenity);
    }

    private Amenity find(UUID tenant, UUID amenity, boolean lock) {
        return jdbc.query(lock ? SELECT_AMENITY + BY_ID + " FOR UPDATE" : SELECT_AMENITY + BY_ID, AMENITY, tenant,
                amenity).stream().findFirst().orElseThrow(Amenities::notFound);
    }

    private Policy findPolicy(UUID tenant, UUID amenity, int version) {
        return jdbc.query(SELECT_POLICY + " AND version = ?", POLICY, tenant, amenity, version).stream().findFirst()
                .orElseThrow(Amenities::notFound);
    }

    private Closure findClosure(UUID tenant, UUID amenity, UUID closure) {
        return jdbc.query(SELECT_CLOSURE + " AND amenity_id = ?" + BY_ID, CLOSURE, tenant, amenity, closure).stream()
                .findFirst().orElseThrow(Amenities::notFound);
    }

    /** The single whole number a count or max query returns. */
    private int number(String sql, Object... arguments) {
        return jdbc.query(sql, (rs, row) -> rs.getInt(1), arguments).getFirst();
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static Amenity amenity(ResultSet rs, int row) throws SQLException {
        return new Amenity(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("location"),
                Kind.valueOf(rs.getString("kind")), rs.getBoolean(ACTIVE), rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(), null, null, null);
    }

    private static Policy policy(ResultSet rs, int row) throws SQLException {
        return new Policy(rs.getObject("id", UUID.class), rs.getInt("version"), new Rules(rs.getInt("advance_days"),
                rs.getObject("max_per_unit_per_period", Integer.class), rs.getBoolean("approval_required"),
                rs.getLong("fee_minor"), rs.getLong("deposit_minor"), rs.getBoolean("guest_allowed"),
                rs.getLong("guest_fee_minor"), rs.getInt("cooldown_minutes"), rs.getString("rules_text"),
                rs.getString("restriction_bylaw_reference")), rs.getTimestamp("valid_from").toInstant(),
                instant(rs.getTimestamp("valid_to")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String uuid(String value) {
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException _) {
            throw Cursors.invalidCursor();
        }
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
