package com.societix.assets.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The asset register (SOC-260). The committee records assets under categories, changes them, and
 * retires them. Nothing is deleted: a retired asset stays readable with its whole history. Every
 * change is written to {@code asset_event} in the same transaction.
 */
@Service
public class Assets {

    private static final String SELECT_ASSET = """
            SELECT id, parent_asset_id, category_id, name, make, model, serial_no, location_label, vendor_id,
                amc_contract_id, purchased_on, purchase_cost_minor, warranty_until, depreciation_rate_bps,
                fixed_asset_account_id, status, retired_on, version, created_at
            FROM asset WHERE tenant_id = ?
            """;
    private static final String BY_ID = " AND id = ?";
    private static final String LIST = SELECT_ASSET + """
                AND (CAST(? AS text) IS NULL OR status = ?) AND (CAST(? AS uuid) IS NULL OR category_id = ?)
                AND (CAST(? AS text) IS NULL OR (name, id) > (?, CAST(? AS uuid)))
            ORDER BY name, id LIMIT ?
            """;
    private static final String INSERT_ASSET = """
            INSERT INTO asset (tenant_id, id, parent_asset_id, category_id, name, make, model, serial_no,
                location_label, vendor_id, amc_contract_id, purchased_on, purchase_cost_minor, warranty_until,
                depreciation_rate_bps, fixed_asset_account_id, status, created_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS date), ?, CAST(? AS date), ?, ?, ?, ?)
            """;
    private static final String UPDATE_ASSET = """
            UPDATE asset SET parent_asset_id = ?, category_id = ?, name = ?, make = ?, model = ?, serial_no = ?,
                location_label = ?, vendor_id = ?, amc_contract_id = ?, purchased_on = CAST(? AS date),
                purchase_cost_minor = ?, warranty_until = CAST(? AS date), depreciation_rate_bps = ?,
                fixed_asset_account_id = ?, status = ?, version = version + 1
            WHERE tenant_id = ? AND id = ?
            """;
    private static final String INSERT_EVENT = """
            INSERT INTO asset_event (tenant_id, id, asset_id, kind, from_status, to_status, note, actor)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;
    /** Adds nothing when the level already has the name: the unique constraint decides, not a lookup. */
    private static final String INSERT_CATEGORY = """
            INSERT INTO asset_category (tenant_id, id, parent_id, name) VALUES (?, ?, ?, ?)
            ON CONFLICT (tenant_id, parent_id, name) DO NOTHING
            """;
    /**
     * A parent chain must reach a root and must exclude the asset being linked. UNION visits each
     * row at most once, so an existing cycle ends the walk without reaching a root.
     */
    private static final String INVALID_PARENT_CHAIN = """
            WITH RECURSIVE ancestors AS (
                SELECT id, parent_asset_id FROM asset WHERE tenant_id = ? AND id = ?
                UNION
                SELECT up.id, up.parent_asset_id FROM asset up JOIN ancestors
                    ON up.id = ancestors.parent_asset_id WHERE up.tenant_id = ?
            )
            SELECT coalesce(bool_or(id = ?), false) OR NOT coalesce(bool_or(parent_asset_id IS NULL), false)
            FROM ancestors
            """;
    private static final RowMapper<Asset> ASSET = Assets::asset;
    private static final RowMapper<Category> CATEGORY = (rs, row) -> new Category(rs.getObject("id", UUID.class),
            rs.getObject("parent_id", UUID.class), rs.getString("name"), rs.getBoolean("active"));

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final BusinessCalendar calendar;

    Assets(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, BusinessCalendar calendar) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.calendar = calendar;
    }

    public enum Status { IN_SERVICE, UNDER_REPAIR, RETIRED }

    public record Category(UUID id, UUID parentId, String name, boolean active) {}

    /** Dates are whole days; {@code purchaseCostMinor} is in paise; the depreciation rate is in basis points. */
    public record Asset(UUID id, UUID parentAssetId, UUID categoryId, String name, String make, String model,
                        String serialNo, String locationLabel, UUID vendorId, UUID amcContractId,
                        LocalDate purchasedOn, Long purchaseCostMinor, LocalDate warrantyUntil,
                        Integer depreciationRateBps, Long fixedAssetAccountId, Status status, LocalDate retiredOn,
                        long version, Instant createdAt, List<Event> history) {
        public Asset withoutFinance() {
            return new Asset(id, parentAssetId, categoryId, name, make, model, serialNo, locationLabel, vendorId,
                    amcContractId, purchasedOn, null, warrantyUntil, null, null, status, retiredOn, version, createdAt, history);
        }

        Asset withHistory(List<Event> events) {
            return new Asset(id, parentAssetId, categoryId, name, make, model, serialNo, locationLabel, vendorId,
                    amcContractId, purchasedOn, purchaseCostMinor, warrantyUntil, depreciationRateBps,
                    fixedAssetAccountId, status, retiredOn, version, createdAt, events);
        }
    }

    public record Event(String kind, Status fromStatus, Status toStatus, String note, UUID actor, Instant occurredAt) {}

    /** The fields of an asset a caller sets. In a change, a null field keeps its value unless cleared. */
    public record Details(UUID parentAssetId, UUID categoryId, String name, String make, String model,
                          String serialNo, String locationLabel, UUID vendorId, UUID amcContractId,
                          LocalDate purchasedOn, Long purchaseCostMinor, LocalDate warrantyUntil,
                          Integer depreciationRateBps, Long fixedAssetAccountId, Status status) {}

    @Transactional(readOnly = true)
    public List<Category> categories(UUID tenant) {
        tenantSql.setTenant(tenant);
        return jdbc.query("SELECT id, parent_id, name, active FROM asset_category WHERE tenant_id = ?"
                + " ORDER BY name, id", CATEGORY, tenant);
    }

    @Transactional(readOnly = true)
    public Category category(UUID tenant, UUID category) {
        tenantSql.setTenant(tenant);
        return findCategory(tenant, category);
    }

    @Transactional
    public Category createCategory(UUID tenant, String name, UUID parent) {
        tenantSql.setTenant(tenant);
        if (parent != null) {
            findCategory(tenant, parent);
        }
        UUID id = UUID.randomUUID();
        // Two creates of the same name at one level: the second waits for the first, then adds nothing.
        if (jdbc.update(INSERT_CATEGORY, tenant, id, parent, name.strip()) == 0) {
            throw conflict("A category with this name already exists at this level");
        }
        return findCategory(tenant, id);
    }

    @Transactional(readOnly = true)
    public CursorPage<Asset> page(UUID tenant, Status status, UUID category, String cursorKey, int limit) {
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
        String state = status == null ? null : status.name();
        return CursorPage.of(jdbc.query(LIST, ASSET, tenant, state, state, category, category, name, name, id,
                limit + 1), limit, asset -> asset.name() + "|" + asset.id());
    }

    @Transactional(readOnly = true)
    public Asset get(UUID tenant, UUID asset) {
        tenantSql.setTenant(tenant);
        return find(tenant, asset, false).withHistory(history(tenant, asset));
    }

    @Transactional
    public Asset create(UUID tenant, UUID identity, Details details) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Status status = details.status() == null ? Status.IN_SERVICE : details.status();
        if (status == Status.RETIRED) {
            throw invalid("An asset is retired with the retire command, not created retired");
        }
        UUID id = UUID.randomUUID();
        serializeHierarchyChange(tenant, details.parentAssetId() != null);
        requireReferences(tenant, id, null, details);
        jdbc.update(INSERT_ASSET, tenant, id, details.parentAssetId(), details.categoryId(), details.name().strip(),
                text(details.make()), text(details.model()), text(details.serialNo()), text(details.locationLabel()),
                details.vendorId(), details.amcContractId(), details.purchasedOn(), details.purchaseCostMinor(),
                details.warrantyUntil(), details.depreciationRateBps(), details.fixedAssetAccountId(), status.name(),
                member);
        event(tenant, id, "CREATED", null, status, null, member);
        return find(tenant, id, false).withHistory(history(tenant, id));
    }

    /**
     * Changes an asset at {@code expectedVersion}. A null field keeps its value unless explicitly
     * cleared. Moving between IN_SERVICE and UNDER_REPAIR is recorded with {@code note}.
     * Retirement has its own command.
     */
    @Transactional
    public Asset update(UUID tenant, UUID identity, UUID asset, long expectedVersion, Details changes,
                        Set<String> clearFields, String note) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        serializeHierarchyChange(tenant, changes.parentAssetId() != null || clearFields.contains("parentAssetId"));
        Asset current = find(tenant, asset, true);
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("asset", current.version());
        }
        if (current.status() == Status.RETIRED) {
            throw conflict("A retired asset cannot be changed");
        }
        if (changes.status() == Status.RETIRED) {
            throw invalid("Retire an asset with the retire command");
        }
        if (changes.name() != null && changes.name().isBlank()) {
            throw invalid("name must not be blank");
        }
        Details merged = merge(current, changes, clearFields);
        requireReferences(tenant, asset, current, merged);
        jdbc.update(UPDATE_ASSET, merged.parentAssetId(), merged.categoryId(), merged.name().strip(),
                text(merged.make()), text(merged.model()), text(merged.serialNo()), text(merged.locationLabel()),
                merged.vendorId(), merged.amcContractId(), merged.purchasedOn(), merged.purchaseCostMinor(),
                merged.warrantyUntil(), merged.depreciationRateBps(), merged.fixedAssetAccountId(),
                merged.status().name(), tenant, asset);
        boolean statusChanged = merged.status() != current.status();
        event(tenant, asset, statusChanged ? "STATUS_CHANGED" : "UPDATED", current.status(), merged.status(), note,
                member);
        return find(tenant, asset, false).withHistory(history(tenant, asset));
    }

    /** Retires an asset on {@code retiredOn} (today when null). Retiring it again changes nothing. */
    @Transactional
    public Asset retire(UUID tenant, UUID identity, UUID asset, LocalDate retiredOn, String note) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Asset current = find(tenant, asset, true);
        LocalDate today = calendar.today(tenant);
        LocalDate on = retiredOn == null ? today : retiredOn;
        if (on.isAfter(today)) {
            throw invalid("retiredOn cannot be after today");
        }
        if (current.status() != Status.RETIRED) {
            if (current.purchasedOn() != null && on.isBefore(current.purchasedOn())) {
                throw invalid("retiredOn cannot be before the purchase date");
            }
            jdbc.update("UPDATE asset SET status = 'RETIRED', retired_on = CAST(? AS date), version = version + 1"
                    + " WHERE tenant_id = ? AND id = ?", on, tenant, asset);
            event(tenant, asset, "RETIRED", current.status(), Status.RETIRED, note, member);
        }
        return find(tenant, asset, false).withHistory(history(tenant, asset));
    }

    private static Details merge(Asset current, Details changes, Set<String> clearFields) {
        // Only optional fields consume a clear request. Anything left over is invalid.
        Set<String> remaining = new HashSet<>(clearFields);
        Details result = new Details(
                field(remaining, "parentAssetId", changes.parentAssetId(), current.parentAssetId()),
                Objects.requireNonNullElse(changes.categoryId(), current.categoryId()),
                Objects.requireNonNullElse(changes.name(), current.name()),
                field(remaining, "make", changes.make(), current.make()),
                field(remaining, "model", changes.model(), current.model()),
                field(remaining, "serialNo", changes.serialNo(), current.serialNo()),
                field(remaining, "locationLabel", changes.locationLabel(), current.locationLabel()),
                field(remaining, "vendorId", changes.vendorId(), current.vendorId()),
                field(remaining, "amcContractId", changes.amcContractId(), current.amcContractId()),
                field(remaining, "purchasedOn", changes.purchasedOn(), current.purchasedOn()),
                field(remaining, "purchaseCostMinor", changes.purchaseCostMinor(), current.purchaseCostMinor()),
                field(remaining, "warrantyUntil", changes.warrantyUntil(), current.warrantyUntil()),
                field(remaining, "depreciationRateBps", changes.depreciationRateBps(), current.depreciationRateBps()),
                field(remaining, "fixedAssetAccountId", changes.fixedAssetAccountId(), current.fixedAssetAccountId()),
                Objects.requireNonNullElse(changes.status(), current.status()));
        if (!remaining.isEmpty()) {
            throw invalid("clearFields must contain only optional asset fields");
        }
        return result;
    }

    private static <T> T field(Set<String> remaining, String name, T changed, T current) {
        if (!remaining.remove(name)) {
            return changed == null ? current : changed;
        }
        if (changed != null) {
            throw invalid(name + " cannot be set and cleared together");
        }
        return null;
    }

    /**
     * Every record the asset newly points at must be in this society and usable. A link the asset
     * already has ({@code current}, null for a new asset) is kept as it is: a part stays editable
     * after its parent retires, and an asset after its category or account stops being used.
     */
    private void requireReferences(UUID tenant, UUID asset, Asset current, Details details) {
        if (isNew(details.categoryId(), current == null ? null : current.categoryId()) && jdbc.queryForObject(
                "SELECT count(*) FROM asset_category WHERE tenant_id = ? AND id = ? AND active",
                Integer.class, tenant, details.categoryId()) == 0) {
            throw invalid("categoryId must be an active category of this society");
        }
        if (isNew(details.parentAssetId(), current == null ? null : current.parentAssetId())) {
            requireParent(tenant, asset, details.parentAssetId());
        }
        requireFinanceReferences(tenant, current, details);
    }

    private void requireFinanceReferences(UUID tenant, Asset current, Details details) {
        if (isNew(details.vendorId(), current == null ? null : current.vendorId()) && jdbc.queryForObject(
                "SELECT count(*) FROM vendor WHERE tenant_id = ? AND id = ?", Integer.class, tenant,
                details.vendorId()) == 0) {
            throw invalid("vendorId was not found in this society");
        }
        if (isNew(details.amcContractId(), current == null ? null : current.amcContractId()) && jdbc.queryForObject(
                "SELECT count(*) FROM vendor_contract WHERE tenant_id = ? AND id = ?", Integer.class, tenant,
                details.amcContractId()) == 0) {
            throw invalid("amcContractId was not found in this society");
        }
        if (isNew(details.fixedAssetAccountId(), current == null ? null : current.fixedAssetAccountId())
                && jdbc.queryForObject("SELECT count(*) FROM ledger_account"
                + " WHERE tenant_id = ? AND id = ? AND type = 'ASSET' AND active", Integer.class, tenant,
                details.fixedAssetAccountId()) == 0) {
            throw invalid("fixedAssetAccountId must be an active asset account of this society");
        }
    }

    /** A reference that is set and differs from the one the asset already has. */
    private static boolean isNew(Object wanted, Object existing) {
        return wanted != null && !wanted.equals(existing);
    }

    /**
     * Every request that sets or clears a parent runs one at a time within the society, so two changes in
     * separate branches cannot each pass the ancestor check and together close a cycle: the second
     * one sees the first one's link. Taken before any asset row is locked, so the order never varies.
     */
    private void serializeHierarchyChange(UUID tenant, boolean changesParent) {
        if (changesParent) {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", row -> {},
                    "societix.asset-hierarchy:" + tenant);
        }
    }

    /** A new parent must exist, be in use, and not sit below this asset. */
    private void requireParent(UUID tenant, UUID asset, UUID parent) {
        // Shared with retire, which locks the row: a parent retired first is refused here.
        if (jdbc.queryForList("SELECT id FROM asset WHERE tenant_id = ? AND id = ? AND status <> 'RETIRED' FOR SHARE",
                UUID.class, tenant, parent).isEmpty()) {
            throw invalid("parentAssetId must be an asset of this society that is not retired");
        }
        if (parent.equals(asset) || Boolean.TRUE.equals(
                jdbc.queryForObject(INVALID_PARENT_CHAIN, Boolean.class, tenant, parent, tenant, asset))) {
            throw invalid("parentAssetId must lead to a root without passing through this asset");
        }
    }

    private void event(UUID tenant, UUID asset, String kind, Status from, Status to, String note, UUID member) {
        jdbc.update(INSERT_EVENT, tenant, UUID.randomUUID(), asset, kind, from == null ? null : from.name(), to.name(),
                text(note), member);
    }

    private List<Event> history(UUID tenant, UUID asset) {
        return jdbc.query("SELECT kind, from_status, to_status, note, actor, occurred_at FROM asset_event"
                + " WHERE tenant_id = ? AND asset_id = ? ORDER BY occurred_at, id", (rs, row) -> new Event(
                rs.getString("kind"), rs.getString("from_status") == null ? null : Status.valueOf(rs.getString("from_status")),
                Status.valueOf(rs.getString("to_status")), rs.getString("note"), rs.getObject("actor", UUID.class),
                rs.getTimestamp("occurred_at").toInstant()), tenant, asset);
    }

    private Asset find(UUID tenant, UUID asset, boolean lock) {
        return jdbc.query(lock ? SELECT_ASSET + BY_ID + " FOR UPDATE" : SELECT_ASSET + BY_ID, ASSET, tenant, asset)
                .stream().findFirst()
                .orElseThrow(Assets::notFound);
    }

    private Category findCategory(UUID tenant, UUID category) {
        return jdbc.query("SELECT id, parent_id, name, active FROM asset_category WHERE tenant_id = ?" + BY_ID,
                CATEGORY, tenant, category).stream().findFirst().orElseThrow(Assets::notFound);
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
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

    private static Asset asset(ResultSet rs, int row) throws SQLException {
        return new Asset(rs.getObject("id", UUID.class), rs.getObject("parent_asset_id", UUID.class),
                rs.getObject("category_id", UUID.class), rs.getString("name"), rs.getString("make"),
                rs.getString("model"), rs.getString("serial_no"), rs.getString("location_label"),
                rs.getObject("vendor_id", UUID.class), rs.getObject("amc_contract_id", UUID.class),
                rs.getObject("purchased_on", LocalDate.class), rs.getObject("purchase_cost_minor", Long.class),
                rs.getObject("warranty_until", LocalDate.class), rs.getObject("depreciation_rate_bps", Integer.class),
                rs.getObject("fixed_asset_account_id", Long.class), Status.valueOf(rs.getString("status")),
                rs.getObject("retired_on", LocalDate.class), rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(), List.of());
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset record not found");
    }
}
