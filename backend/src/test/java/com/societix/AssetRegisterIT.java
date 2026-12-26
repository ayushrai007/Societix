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
import com.societix.platform.paging.Cursors;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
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
    /** The schema owner, to store a cycle the service itself refuses to write. */
    private final JdbcTemplate schemaOwner;

    @Autowired
    AssetRegisterIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                    JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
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
        perform(get("/api/v1/asset-categories"), auditor)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextCursor").hasJsonPath())
                .andExpect(jsonPath("$.nextCursor").isEmpty());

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

    // Review: the unique constraint decides a duplicate category, so two creates at once give one category.
    @Test
    void twoCreatesOfOneCategoryNameAtOnceGiveOneCategoryAndOneConflict() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member treasurer = fixtures.member(tenant, "TREASURER");
        UUID parent = id(createCategory(secretary, UUID.randomUUID().toString(), "Plant", null));

        for (int round = 0; round < 4; round++) {
            String name = "Pumps " + round;
            // At the root, then under a parent, each with two different idempotency keys.
            for (UUID level : new UUID[] {null, parent}) {
                assertThat(together(
                        () -> createRacingCategory(secretary, name, level),
                        () -> createRacingCategory(treasurer, name, level)))
                        .containsExactlyInAnyOrder(201, 409);
                assertThat(fixtures.count(tenant, "asset_category", "name = ? and parent_id is not distinct from ?", name, level))
                        .isEqualTo(1);
            }
        }
        // The same key and request is still a replay of the first answer, not a conflict.
        String key = UUID.randomUUID().toString();
        UUID created = id(createCategory(secretary, key, "Lifts", parent).andExpect(status().isCreated()));
        createCategory(secretary, key, "Lifts", parent)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(created.toString()));
        createCategory(secretary, UUID.randomUUID().toString(), "Lifts", parent)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
    }

    // Review: two parent changes at once in separate branches cannot together close a cycle.
    @Test
    void twoParentChangesAtOnceCannotCloseACycle() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member treasurer = fixtures.member(tenant, "TREASURER");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Generators", null));

        for (int round = 0; round < 6; round++) {
            UUID first = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Panel " + round)));
            UUID second = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Feeder " + round)));
            UUID firstPart = id(create(secretary, UUID.randomUUID().toString(),
                    with(asset(category, "Panel part " + round), "parentAssetId", first)));
            UUID secondPart = id(create(secretary, UUID.randomUUID().toString(),
                    with(asset(category, "Feeder part " + round), "parentAssetId", second)));
            assertThat(together(
                    () -> change(secretary, first, Map.of("expectedVersion", 0, "parentAssetId", secondPart))
                            .andReturn().getResponse().getStatus(),
                    () -> change(treasurer, second, Map.of("expectedVersion", 0, "parentAssetId", firstPart))
                            .andReturn().getResponse().getStatus()))
                    .containsExactlyInAnyOrder(200, 400);
            assertThat(fixtures.count(tenant, "asset", "id in (?, ?) and parent_asset_id is not null", first, second))
                    .isEqualTo(1);
        }
    }

    // Review: the ancestor walk ends even when the stored hierarchy already holds a cycle.
    @Test
    void aStoredCycleRejectsNewLinksWithoutHanging() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Generators", null));
        UUID first = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Panel")));
        UUID second = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Feeder")));
        UUID outside = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Meter")));
        schemaOwner.update("UPDATE asset SET parent_asset_id = ?, version = version + 1 WHERE tenant_id = ? AND id = ?",
                second, tenant, first);
        schemaOwner.update("UPDATE asset SET parent_asset_id = ?, version = version + 1 WHERE tenant_id = ? AND id = ?",
                first, tenant, second);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> answer = worker.submit(() -> {
                change(secretary, outside, Map.of("expectedVersion", 0, "parentAssetId", first))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
                create(secretary, UUID.randomUUID().toString(),
                        with(asset(category, "New meter"), "parentAssetId", first))
                        .andExpect(status().isBadRequest());
                return null;
            });
            answer.get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
        assertThat(fixtures.count(tenant, "asset", "id = ? and parent_asset_id is null and version = 0", outside))
                .isEqualTo(1);
        assertThat(fixtures.count(tenant, "asset_event", "asset_id = ?", outside)).isEqualTo(1);
    }

    // Review: a part keeps its link and stays editable after its parent retires; new links are refused.
    @Test
    void aPartStaysEditableAfterItsParentRetiresButNothingNewJoinsARetiredParent() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Generators", null));
        UUID generator = id(create(secretary, UUID.randomUUID().toString(), asset(category, "DG set 1")));
        UUID part = id(create(secretary, UUID.randomUUID().toString(),
                with(asset(category, "Alternator"), "parentAssetId", generator)));
        UUID other = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Battery")));
        perform(post("/api/v1/assets/{id}/retire", generator).content("{}"), secretary).andExpect(status().isOk());

        // An unrelated edit, and one that repeats the link it already has, both go through.
        change(secretary, part, Map.of("expectedVersion", 0, "locationLabel", "Store room"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parentAssetId").value(generator.toString()))
                .andExpect(jsonPath("$.locationLabel").value("Store room"));
        change(secretary, part, Map.of("expectedVersion", 1, "parentAssetId", generator, "status", "UNDER_REPAIR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parentAssetId").value(generator.toString()))
                .andExpect(jsonPath("$.status").value("UNDER_REPAIR"));

        // A new link to the retired asset is refused, by change and by create.
        change(secretary, other, Map.of("expectedVersion", 0, "parentAssetId", generator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        create(secretary, UUID.randomUUID().toString(), with(asset(category, "Starter"), "parentAssetId", generator))
                .andExpect(status().isBadRequest());
        assertThat(fixtures.count(tenant, "asset", "parent_asset_id = ?", generator)).isEqualTo(1);
    }

    // Review: a blank name and a cursor with a bad id are validation errors, not database errors.
    @Test
    void aBlankNameAndAMalformedCursorAnswerAValidationError() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Pumps", null));
        UUID pump = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Pump A")));
        create(secretary, UUID.randomUUID().toString(), asset(category, "Pump A")).andExpect(status().isCreated());
        create(secretary, UUID.randomUUID().toString(), asset(category, "Pump B")).andExpect(status().isCreated());

        for (String blank : List.of("   ", "", "\t\n")) {
            change(secretary, pump, Map.of("expectedVersion", 0, "name", blank))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        assertThat(fixtures.count(tenant, "asset", "id = ? and version = 0 and name = 'Pump A'", pump)).isEqualTo(1);

        for (String key : List.of("Pump A|not-a-uuid", "Pump A|", "no-separator")) {
            perform(get("/api/v1/assets?cursor=" + Cursors.encode(key)), secretary)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        // A valid cursor still pages, also across two assets with the same name.
        String firstPage = perform(get("/api/v1/assets?limit=2"), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[1].name").value("Pump A"))
                .andReturn().getResponse().getContentAsString();
        perform(get("/api/v1/assets?limit=2&cursor=" + fixtures.read(firstPage).get("nextCursor").asString()), secretary)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].name").value("Pump B"))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
    }

    /** Runs both calls at the same moment and returns their answers. */
    private static List<Integer> together(Callable<Integer> first, Callable<Integer> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> one = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return first.call();
            });
            Future<Integer> two = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return second.call();
            });
            return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void facilityManagersManageEquipmentButCannotReadWriteOrClearFinance() throws Exception {
        UUID tenant = fixtures.society();
        Member manager = fixtures.memberOfType(tenant, "STAFF", "FACILITY_MANAGER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member auditor = fixtures.member(tenant, "AUDITOR");
        UUID category = id(createCategory(manager, UUID.randomUUID().toString(), "Plant", null)
                .andExpect(status().isCreated()));
        perform(get("/api/v1/asset-categories"), manager).andExpect(status().isOk());
        perform(get("/api/v1/asset-categories/{id}", category), manager).andExpect(status().isOk());

        Long account = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from ledger_account where type = 'ASSET' and active order by id limit 1", Long.class));
        Map<String, Object> finance = Map.of("purchaseCostMinor", 45200, "depreciationRateBps", 1200,
                "fixedAssetAccountId", account);
        Map<String, Object> pump = asset(category, "Pump");
        pump.putAll(finance);
        UUID id = id(create(secretary, UUID.randomUUID().toString(), pump).andExpect(status().isCreated()));
        for (String field : finance.keySet()) {
            create(manager, UUID.randomUUID().toString(), with(asset(category, "Forbidden"), field, finance.get(field)))
                    .andExpect(status().isForbidden());
            change(manager, id, Map.of("expectedVersion", 0, field, finance.get(field))).andExpect(status().isForbidden());
            change(manager, id, Map.of("expectedVersion", 0, "clearFields", List.of(field))).andExpect(status().isForbidden());
        }
        ResultActions list = perform(get("/api/v1/assets"), manager).andExpect(status().isOk());
        ResultActions read = perform(get("/api/v1/assets/{id}", id), manager).andExpect(status().isOk());
        ResultActions changed = change(manager, id, Map.of("expectedVersion", 0, "status", "UNDER_REPAIR"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNDER_REPAIR"));
        ResultActions retired = perform(post("/api/v1/assets/{id}/retire", id), manager)
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RETIRED"));
        ResultActions audit = perform(get("/api/v1/assets/{id}", id), auditor).andExpect(status().isOk());
        for (String field : finance.keySet()) {
            list.andExpect(jsonPath("$.items[0]." + field).doesNotExist());
            read.andExpect(jsonPath("$." + field).doesNotExist());
            changed.andExpect(jsonPath("$." + field).doesNotExist());
            retired.andExpect(jsonPath("$." + field).doesNotExist());
            audit.andExpect(jsonPath("$." + field).value(finance.get(field)));
        }
        String key = UUID.randomUUID().toString();
        create(manager, key, asset(category, "Motor")).andExpect(status().isCreated());
        create(manager, key, asset(category, "Motor")).andExpect(header().string("Idempotent-Replayed", "true"));
        Member outsider = fixtures.memberOfType(fixtures.society(), "STAFF", "FACILITY_MANAGER");
        perform(get("/api/v1/assets/{id}", id), outsider).andExpect(status().isNotFound());
        change(outsider, id, Map.of("expectedVersion", 2, "name", "Other")).andExpect(status().isNotFound());
    }

    @Test
    void retirementCannotBeLaterThanTheSocietysToday() throws Exception {
        for (String zone : List.of("Pacific/Pago_Pago", "Pacific/Kiritimati")) {
            UUID tenant = fixtures.society(zone);
            Member secretary = fixtures.member(tenant, "SECRETARY");
            UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Equipment", null));
            UUID id = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Generator")));
            LocalDate today = LocalDate.now(ZoneId.of(zone));
            perform(post("/api/v1/assets/{id}/retire", id)
                    .content(fixtures.json(Map.of("retiredOn", today.plusDays(1).toString()))), secretary)
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
            perform(get("/api/v1/assets/{id}", id), secretary).andExpect(jsonPath("$.status").value("IN_SERVICE"))
                    .andExpect(jsonPath("$.version").value(0)).andExpect(jsonPath("$.history.length()").value(1));
            perform(post("/api/v1/assets/{id}/retire", id)
                    .content(fixtures.json(Map.of("retiredOn", today.toString()))), secretary)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.retiredOn").value(today.toString()));
            perform(post("/api/v1/assets/{id}/retire", id)
                    .content(fixtures.json(Map.of("retiredOn", today.plusDays(1).toString()))), secretary)
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
            perform(get("/api/v1/assets/{id}", id), secretary)
                    .andExpect(jsonPath("$.retiredOn").value(today.toString()))
                    .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.history.length()").value(2));
        }
    }

    @Test
    void explicitClearsDetachPartsAndContractsWithoutLosingHistory() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = id(createCategory(secretary, UUID.randomUUID().toString(), "Lifts", null));
        UUID parent = id(create(secretary, UUID.randomUUID().toString(), asset(category, "Lift")));
        UUID vendor = vendor(tenant);
        UUID contract = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                INSERT INTO vendor_contract (tenant_id, id, vendor_id, vendor_reference, vendor_name, scope,
                    contract_value_minor, starts_on, renewal_type, created_by_membership_id)
                VALUES (?, ?, ?, 'REF', 'Safe Fire', 'Service', 1000, current_date, 'NONE', ?)
                """, tenant, contract, vendor, secretary.membershipId()));
        Map<String, Object> motor = asset(category, "Motor");
        motor.putAll(Map.of("parentAssetId", parent, "vendorId", vendor, "amcContractId", contract, "make", "ACME",
                "model", "Series B", "purchasedOn", "2024-01-02", "warrantyUntil", "2027-01-01",
                "purchaseCostMinor", 25000, "depreciationRateBps", 500));
        UUID id = id(create(secretary, UUID.randomUUID().toString(), motor).andExpect(status().isCreated()));
        List<String> fields = List.of("parentAssetId", "vendorId", "amcContractId", "make", "purchasedOn",
                "warrantyUntil", "purchaseCostMinor", "depreciationRateBps");
        change(secretary, id, Map.of("expectedVersion", 0, "clearFields", fields, "note", "Detached"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        ResultActions updated = perform(get("/api/v1/assets/{id}", id), secretary)
                .andExpect(jsonPath("$.model").value("Series B")).andExpect(jsonPath("$.history.length()").value(2))
                .andExpect(jsonPath("$.history[1].note").value("Detached"));
        for (String field : fields) {
            updated.andExpect(jsonPath("$." + field).doesNotExist());
        }
        change(secretary, id, Map.of("expectedVersion", 0, "clearFields", List.of("model")))
                .andExpect(status().isConflict());
        for (String invalid : List.of("name", "categoryId", "status", "unknown")) {
            change(secretary, id, Map.of("expectedVersion", 1, "clearFields", List.of(invalid)))
                    .andExpect(status().isBadRequest());
        }
        change(secretary, id, Map.of("expectedVersion", 1, "make", "ACME", "clearFields", List.of("make")))
                .andExpect(status().isBadRequest());
        change(secretary, id, with(new HashMap<>(Map.of("expectedVersion", 1)), "model", null))
                .andExpect(status().isOk()).andExpect(jsonPath("$.model").value("Series B"));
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

    private int createRacingCategory(Member actor, String name, UUID parent) throws Exception {
        ResultActions result = createCategory(actor, UUID.randomUUID().toString(), name, parent);
        int status = result.andReturn().getResponse().getStatus();
        if (status == 409) {
            result.andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        }
        return status;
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
