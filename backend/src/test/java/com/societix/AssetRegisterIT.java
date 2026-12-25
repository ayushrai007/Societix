package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** SOC-260 asset register. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AssetRegisterIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    AssetRegisterIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                    JsonMapper jsonMapper, PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    // Acceptance: GET/POST /api/v1/assets work. Mandatory idempotency for the creates.
    @Test
    void theCommitteeRecordsAssetsUnderCategoriesAndReadsThemBack() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member auditor = fixtures.member(tenant, "AUDITOR");
        Member owner = fixtures.member(tenant, "OWNER");
        String key = UUID.randomUUID().toString();

        UUID lifts = id(createCategory(secretary, key, "Lifts", null).andExpect(status().isCreated()));
        createCategory(secretary, key, "Lifts", null)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(lifts.toString()));
        createCategory(secretary, UUID.randomUUID().toString(), "Lifts", null).andExpect(status().isConflict());
        UUID motors = id(createCategory(secretary, UUID.randomUUID().toString(), "Motors", lifts));
        createCategory(owner, UUID.randomUUID().toString(), "Pumps", null).andExpect(status().isForbidden());
        perform(get("/api/v1/asset-categories"), auditor).andExpect(jsonPath("$.items.length()").value(2));

        String assetKey = UUID.randomUUID().toString();
        Map<String, Object> lift = asset(lifts, "Lift B");
        lift.put("make", "Otis");
        lift.put("serialNo", "OT-99812");
        lift.put("locationLabel", "Tower B lobby");
        UUID liftB = id(create(secretary, assetKey, lift)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("IN_SERVICE"))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.make").value("Otis"))
                .andExpect(jsonPath("$.history[0].kind").value("CREATED")));
        create(secretary, assetKey, lift)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(liftB.toString()));
        create(secretary, assetKey, asset(lifts, "Another lift"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        Map<String, Object> motor = asset(motors, "Lift B motor");
        motor.put("parentAssetId", liftB);
        UUID motorB = id(create(secretary, UUID.randomUUID().toString(), motor)
                .andExpect(jsonPath("$.parentAssetId").value(liftB.toString())));
        id(create(secretary, UUID.randomUUID().toString(), asset(lifts, "Lift A")));
        assertThat(fixtures.count(tenant, "asset", "true")).isEqualTo(3);

        create(owner, UUID.randomUUID().toString(), asset(lifts, "Sneaky")).andExpect(status().isForbidden());
        create(auditor, UUID.randomUUID().toString(), asset(lifts, "Sneaky")).andExpect(status().isForbidden());
        perform(post("/api/v1/assets").content(fixtures.json(asset(lifts, "No key"))), secretary).andExpect(status().isBadRequest());
        create(secretary, UUID.randomUUID().toString(), asset(UUID.randomUUID(), "Orphan")).andExpect(status().isBadRequest());
        Map<String, Object> retiredAtBirth = asset(lifts, "Scrap");
        retiredAtBirth.put("status", "RETIRED");
        create(secretary, UUID.randomUUID().toString(), retiredAtBirth).andExpect(status().isBadRequest());

        // The list is in name order, pages with an opaque cursor, and filters by category and status.
        String firstPage = perform(get("/api/v1/assets?limit=2"), auditor)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].name").value("Lift A"))
                .andExpect(jsonPath("$.items[1].name").value("Lift B"))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        perform(get("/api/v1/assets?limit=2&cursor=" + fixtures.read(firstPage).get("nextCursor").asString()), auditor)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(motorB.toString()))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
        perform(get("/api/v1/assets?categoryId=" + motors), secretary).andExpect(jsonPath("$.items.length()").value(1));
        perform(get("/api/v1/assets?status=UNDER_REPAIR"), secretary).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/assets?cursor=not-a-cursor"), secretary).andExpect(status().isBadRequest());
        perform(get("/api/v1/assets"), owner).andExpect(status().isForbidden());
        perform(get("/api/v1/assets/{id}", liftB), auditor).andExpect(jsonPath("$.serialNo").value("OT-99812"));
        perform(get("/api/v1/assets/{id}", UUID.randomUUID()), auditor).andExpect(status().isNotFound());
    }

    // Acceptance: PATCH /api/v1/assets/{id} works.
    @Test
    void anAssetIsChangedAgainstItsVersionAndEveryChangeIsRecorded() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Generators", null));
        UUID generator = id(create(secretary, UUID.randomUUID().toString(), asset(category, "DG set 1")));
        UUID part = id(create(secretary, UUID.randomUUID().toString(),
                with(asset(category, "Alternator"), "parentAssetId", generator)));

        change(secretary, generator, Map.of("expectedVersion", 0, "locationLabel", "Basement 2", "model", "KG-125"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.locationLabel").value("Basement 2"))
                // A field left out keeps its value.
                .andExpect(jsonPath("$.name").value("DG set 1"))
                .andExpect(jsonPath("$.history[1].kind").value("UPDATED"));
        // The earlier version is refused, in the body or in If-Match.
        change(secretary, generator, Map.of("expectedVersion", 0, "name", "Stale"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        perform(patch("/api/v1/assets/{id}", generator).header("If-Match", "\"0\"").content("{\"name\":\"Stale\"}"), secretary)
                .andExpect(status().isConflict());
        change(secretary, generator, Map.of("name", "No version")).andExpect(status().isBadRequest());

        perform(patch("/api/v1/assets/{id}", generator).header("If-Match", "\"1\"")
                        .content("{\"status\":\"UNDER_REPAIR\",\"note\":\"Radiator leak\"}"), secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNDER_REPAIR"))
                .andExpect(jsonPath("$.history[2].kind").value("STATUS_CHANGED"))
                .andExpect(jsonPath("$.history[2].fromStatus").value("IN_SERVICE"))
                .andExpect(jsonPath("$.history[2].note").value("Radiator leak"))
                .andExpect(jsonPath("$.history[2].actor").value(secretary.membershipId().toString()));

        change(secretary, generator, Map.of("expectedVersion", 2, "status", "RETIRED")).andExpect(status().isBadRequest());
        change(secretary, generator, Map.of("expectedVersion", 2, "parentAssetId", generator)).andExpect(status().isBadRequest());
        // An asset cannot become a part of its own part.
        change(secretary, generator, Map.of("expectedVersion", 2, "parentAssetId", part)).andExpect(status().isBadRequest());
        change(secretary, generator, Map.of("expectedVersion", 2, "categoryId", UUID.randomUUID())).andExpect(status().isBadRequest());
        change(fixtures.member(tenant, "AUDITOR"), generator, Map.of("expectedVersion", 2, "name", "X"))
                .andExpect(status().isForbidden());
        assertThat(fixtures.count(tenant, "asset", "id = ? and version = 2 and name = 'DG set 1'", generator)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "asset_event", "asset_id = ?", generator)).isEqualTo(3);
        // The history cannot be rewritten.
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update asset_event set note = 'edited' where asset_id = ?", generator)));
    }

    // Acceptance: POST /api/v1/assets/{id}/retire works, and a retired asset keeps its service history.
    @Test
    void aRetiredAssetStaysReadableWithItsWholeHistory() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Pumps", null));
        UUID pump = id(create(secretary, UUID.randomUUID().toString(),
                with(asset(category, "Sump pump"), "purchasedOn", "2021-06-15")));
        UUID impeller = id(create(secretary, UUID.randomUUID().toString(),
                with(asset(category, "Impeller"), "parentAssetId", pump)));
        change(secretary, pump, Map.of("expectedVersion", 0, "status", "UNDER_REPAIR", "note", "Seal replaced")).andExpect(status().isOk());
        change(secretary, pump, Map.of("expectedVersion", 1, "status", "IN_SERVICE", "note", "Back in use")).andExpect(status().isOk());

        perform(post("/api/v1/assets/{id}/retire", pump).content("{\"retiredOn\":\"2020-01-01\"}"), secretary)
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/assets/{id}/retire", pump), fixtures.member(tenant, "AUDITOR")).andExpect(status().isForbidden());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/assets/{id}/retire", pump)
                            .content("{\"retiredOn\":\"2026-12-20\",\"note\":\"Replaced by a new pump\"}"), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RETIRED"))
                    .andExpect(jsonPath("$.retiredOn").value("2026-12-20"))
                    .andExpect(jsonPath("$.version").value(3))
                    .andExpect(jsonPath("$.history.length()").value(4));
        }

        // Still readable, with every earlier event, and still the parent of its part.
        perform(get("/api/v1/assets/{id}", pump), secretary)
                .andExpect(jsonPath("$.history[0].kind").value("CREATED"))
                .andExpect(jsonPath("$.history[1].note").value("Seal replaced"))
                .andExpect(jsonPath("$.history[2].note").value("Back in use"))
                .andExpect(jsonPath("$.history[3].kind").value("RETIRED"))
                .andExpect(jsonPath("$.history[3].note").value("Replaced by a new pump"));
        perform(get("/api/v1/assets?status=RETIRED"), secretary).andExpect(jsonPath("$.items.length()").value(1));
        perform(get("/api/v1/assets/{id}", impeller), secretary).andExpect(jsonPath("$.parentAssetId").value(pump.toString()));

        // Final: no change, no new part, no reopening, and no deletion even straight in the database.
        change(secretary, pump, Map.of("expectedVersion", 3, "name", "Zombie pump")).andExpect(status().isConflict());
        create(secretary, UUID.randomUUID().toString(), with(asset(category, "New part"), "parentAssetId", pump))
                .andExpect(status().isBadRequest());
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update asset set status = 'IN_SERVICE', retired_on = null, version = version + 1 where id = ?", pump)))
                .hasRootCauseInstanceOf(SQLException.class).rootCause().hasMessageContaining("retired asset");
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update("delete from asset where id = ?", pump)));
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "delete from asset_event where asset_id = ?", pump)));
    }

    // Acceptance: dates are date-only values and money is in minor units.
    @Test
    void datesAreWholeDaysAndMoneyIsInMinorUnits() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Fire systems", null));
        UUID vendor = vendor(tenant);
        Long assetAccount = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from ledger_account where type = 'ASSET' and active order by id limit 1", Long.class));
        Long expenseAccount = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from ledger_account where type = 'EXPENSE' and active order by id limit 1", Long.class));
        Map<String, Object> panel = asset(category, "Fire alarm panel");
        panel.putAll(Map.of("purchasedOn", "2024-04-01", "warrantyUntil", "2027-03-31", "purchaseCostMinor", 18_450_000,
                "depreciationRateBps", 1500, "vendorId", vendor, "fixedAssetAccountId", assetAccount));

        UUID created = id(create(secretary, UUID.randomUUID().toString(), panel)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.purchasedOn").value("2024-04-01"))
                .andExpect(jsonPath("$.warrantyUntil").value("2027-03-31"))
                .andExpect(jsonPath("$.purchaseCostMinor").value(18_450_000))
                .andExpect(jsonPath("$.depreciationRateBps").value(1500))
                .andExpect(jsonPath("$.vendorId").value(vendor.toString())));
        assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap("""
                select pg_typeof(purchased_on)::text as purchased, pg_typeof(warranty_until)::text as warranty,
                    pg_typeof(retired_on)::text as retired, pg_typeof(purchase_cost_minor)::text as cost,
                    purchased_on::text as purchased_value, purchase_cost_minor as cost_value
                from asset where id = ?
                """, created))).containsEntry("purchased", "date").containsEntry("warranty", "date")
                .containsEntry("retired", "date").containsEntry("cost", "bigint")
                .containsEntry("purchased_value", "2024-04-01").containsEntry("cost_value", 18_450_000L);

        // A time of day, a fractional amount, a negative amount and an impossible rate are all refused.
        for (Map<String, Object> bad : List.of(
                with(asset(category, "Bad"), "purchasedOn", "2024-04-01T10:00:00Z"),
                with(asset(category, "Bad"), "purchaseCostMinor", 184500.50),
                with(asset(category, "Bad"), "purchaseCostMinor", -1),
                with(asset(category, "Bad"), "depreciationRateBps", 10001),
                with(asset(category, "Bad"), "vendorId", UUID.randomUUID()),
                with(asset(category, "Bad"), "amcContractId", UUID.randomUUID()),
                with(asset(category, "Bad"), "fixedAssetAccountId", expenseAccount))) {
            create(secretary, UUID.randomUUID().toString(), bad).andExpect(status().isBadRequest());
        }
        assertThat(fixtures.count(tenant, "asset", "true")).isEqualTo(1);
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's assets.
    @Test
    void anotherSocietyCannotReadOrWriteAssets() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, "SECRETARY");
        Member secretaryB = fixtures.member(tenantB, "SECRETARY");
        UUID categoryA = id(createCategory(secretaryA, UUID.randomUUID().toString(), "Lifts", null));
        UUID assetA = id(create(secretaryA, UUID.randomUUID().toString(), asset(categoryA, "Lift A")));
        UUID vendorA = vendor(tenantA);
        UUID categoryB = id(createCategory(secretaryB, UUID.randomUUID().toString(), "Lifts", null));

        perform(get("/api/v1/assets"), secretaryB).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/assets/{id}", assetA), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/asset-categories/{id}", categoryA), secretaryB).andExpect(status().isNotFound());
        change(secretaryB, assetA, Map.of("expectedVersion", 0, "name", "Taken")).andExpect(status().isNotFound());
        perform(post("/api/v1/assets/{id}/retire", assetA), secretaryB).andExpect(status().isNotFound());
        // Society B cannot hang its asset on A's category, asset or vendor.
        create(secretaryB, UUID.randomUUID().toString(), asset(categoryA, "Borrowed")).andExpect(status().isBadRequest());
        create(secretaryB, UUID.randomUUID().toString(), with(asset(categoryB, "Borrowed"), "parentAssetId", assetA))
                .andExpect(status().isBadRequest());
        create(secretaryB, UUID.randomUUID().toString(), with(asset(categoryB, "Borrowed"), "vendorId", vendorA))
                .andExpect(status().isBadRequest());
        createCategory(secretaryB, UUID.randomUUID().toString(), "Sub", categoryA).andExpect(status().isNotFound());

        for (String table : List.of("asset_category", "asset", "asset_event")) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.count(tenantB, "asset", "true")).isZero();
        assertThat(fixtures.count(tenantB, "asset_event", "true")).isZero();
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update asset set name = 'Taken', version = version + 1 where id = ?", assetA))).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into asset_category (tenant_id, id, name) values (?, ?, 'Planted')", tenantA, UUID.randomUUID())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into asset (tenant_id, id, category_id, name, created_by) values (?, ?, ?, 'Planted', ?)",
                tenantA, UUID.randomUUID(), categoryA, secretaryA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into asset_event (tenant_id, id, asset_id, kind, to_status, actor) values (?, ?, ?, 'UPDATED', 'IN_SERVICE', ?)",
                tenantA, UUID.randomUUID(), assetA, secretaryA.membershipId())));
    }

    private UUID vendor(UUID tenant) {
        UUID vendor = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("insert into vendor (id, tenant_id, legal_name, display_name,"
                + " category) values (?, ?, 'Safe Fire Systems Pvt Ltd', 'Safe Fire', 'MAINTENANCE')", vendor, tenant));
        return vendor;
    }

    private static Map<String, Object> asset(UUID category, String name) {
        return new HashMap<>(Map.of("categoryId", category, "name", name));
    }

    private static Map<String, Object> with(Map<String, Object> asset, String field, Object value) {
        asset.put(field, value);
        return asset;
    }

    private ResultActions createCategory(Member member, String key, String name, UUID parent) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("name", name));
        if (parent != null) {
            body.put("parentId", parent);
        }
        return perform(post("/api/v1/asset-categories").header("Idempotency-Key", key).content(fixtures.json(body)), member);
    }

    private ResultActions create(Member member, String key, Map<String, Object> asset) throws Exception {
        return perform(post("/api/v1/assets").header("Idempotency-Key", key).content(fixtures.json(asset)), member);
    }

    private ResultActions change(Member member, UUID asset, Map<String, Object> changes) throws Exception {
        return perform(patch("/api/v1/assets/{id}", asset).content(fixtures.json(changes)), member);
    }

    private UUID id(ResultActions result) throws Exception {
        return UUID.fromString(fixtures.read(result.andReturn().getResponse().getContentAsString()).get("id").asString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).with(fixtures.as(member)));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
