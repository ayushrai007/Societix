package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.gate.vehicles.RegistrationInUseException;
import com.societix.gate.vehicles.TagKind;
import com.societix.gate.vehicles.VehicleKind;
import com.societix.gate.vehicles.VehicleRegister;
import com.societix.gate.vehicles.VehicleRegister.KnownVehicle;
import com.societix.gate.vehicles.VehicleRegister.NewVehicle;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

/** SOC-126 vehicle register. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class VehicleRegisterIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final VehicleRegister register;

    @Autowired
    VehicleRegisterIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                      JsonMapper jsonMapper, PlatformTransactionManager transactionManager, VehicleRegister register) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.register = register;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    @Test
    void personalListsAndUnitCommandsRequireAnEligibleStayOnTheSocietyDate() throws Exception {
        UUID tenant = fixtures.society();
        Member resident = fixtures.member(tenant, "TENANT");
        Member landlord = fixtures.member(tenant, "OWNER");
        UUID flat = unit(tenant, resident);
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, starts_on)
                VALUES (?, ?, ?, ?, (now() AT TIME ZONE 'Asia/Kolkata')::date)
                """, UUID.randomUUID(), tenant, flat, landlord.membershipId()));
        add(fixtures.member(tenant, "SECRETARY"), flat, "MH12AB1234", "FOUR_WHEELER")
                .andExpect(status().isCreated());
        assertNoVehicleAccess(landlord, flat);

        stay(tenant, flat, "CARETAKER", 0, null);
        assertNoVehicleAccess(resident, flat);
        stay(tenant, flat, "TENANT", 1, null);
        assertNoVehicleAccess(resident, flat);
        stay(tenant, flat, "TENANT", -1, 0);
        assertNoVehicleAccess(resident, flat);

        for (String relationship : List.of("TENANT", "FAMILY", "OWNER_RESIDENT")) {
            stay(tenant, flat, relationship, 0, 1);
            perform(get("/api/v1/me/vehicles"), resident).andExpect(jsonPath("$.items.length()").value(1));
            perform(get("/api/v1/units/{id}/vehicles", flat), resident)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
        }
    }

    @Test
    void theSameMoveInDateIsEffectiveOnlyWhereTheSocietyHasReachedIt() throws Exception {
        UUID tenant = fixtures.society();
        Member resident = fixtures.member(tenant, "OWNER");
        UUID flat = unit(tenant, resident);
        add(fixtures.member(tenant, "SECRETARY"), flat, "MH12AB1234", "FOUR_WHEELER")
                .andExpect(status().isCreated());

        // These zones are 25 hours apart, so the move-in date is always still ahead in Pago Pago.
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("UPDATE society SET timezone = 'Pacific/Pago_Pago' WHERE id = ?", tenant);
            return jdbcTemplate.update("""
                    UPDATE unit_occupancy SET moved_in_on = (now() AT TIME ZONE 'Pacific/Kiritimati')::date
                    WHERE tenant_id = ? AND unit_id = ?
                    """, tenant, flat);
        });
        assertNoVehicleAccess(resident, flat);
        fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "UPDATE society SET timezone = 'Pacific/Kiritimati' WHERE id = ?", tenant));
        perform(get("/api/v1/me/vehicles"), resident).andExpect(jsonPath("$.items.length()").value(1));
        perform(get("/api/v1/units/{id}/vehicles", flat), resident)
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
        add(resident, flat, "MH12ZZ9999", "OTHER").andExpect(status().isCreated());
    }

    private void assertNoVehicleAccess(Member member, UUID flat) throws Exception {
        perform(get("/api/v1/me/vehicles"), member).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/units/{id}/vehicles", flat), member).andExpect(status().isNotFound());
        add(member, flat, "MH12ZZ9999", "OTHER").andExpect(status().isNotFound());
    }

    private void stay(UUID tenant, UUID flat, String relationship, int start, Integer end) {
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                UPDATE unit_occupancy SET relationship = ?,
                    moved_in_on = (now() AT TIME ZONE 'Asia/Kolkata')::date + ?,
                    moved_out_on = (now() AT TIME ZONE 'Asia/Kolkata')::date + CAST(? AS integer),
                    ended_at = now() + CAST(? AS integer) * interval '1 day'
                WHERE tenant_id = ? AND unit_id = ?
                """, relationship, start, end, end, tenant, flat));
    }

    // Acceptance: GET/POST /units/{id}/vehicles, GET /me/vehicles and DELETE (soft retire) work.
    @Test
    void occupantsAndTheCommitteeManageAUnitsVehiclesAndRetireRatherThanDelete() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, owner);
        unit(tenant, neighbour);

        UUID car = add(owner, flat, "mh 12 ab-1234", "FOUR_WHEELER")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.registrationNumber").value("MH 12 AB-1234"))
                .andExpect(jsonPath("$.kind").value("FOUR_WHEELER"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.retiredAt").isEmpty())
                .andReturn().getResponse().getHeader("Location").transform(VehicleRegisterIT::lastSegment);
        UUID scooter = add(secretary, flat, "MH12XY0001", "TWO_WHEELER").andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location").transform(VehicleRegisterIT::lastSegment);

        perform(get("/api/v1/units/{id}/vehicles", flat), owner).andExpect(jsonPath("$.items.length()").value(2));
        perform(get("/api/v1/me/vehicles"), owner).andExpect(jsonPath("$.items.length()").value(2));
        perform(get("/api/v1/me/vehicles"), neighbour).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/units/{id}/vehicles", flat), fixtures.member(tenant, "AUDITOR"))
                .andExpect(jsonPath("$.items.length()").value(2));
        // Another resident cannot see or change this unit's vehicles, and an auditor cannot change them.
        perform(get("/api/v1/units/{id}/vehicles", flat), neighbour).andExpect(status().isNotFound());
        add(neighbour, flat, "MH12ZZ9999", "OTHER").andExpect(status().isNotFound());
        perform(delete("/api/v1/units/{id}/vehicles/{vehicle}", flat, car), neighbour).andExpect(status().isNotFound());
        add(fixtures.member(tenant, "AUDITOR"), flat, "MH12ZZ9999", "OTHER").andExpect(status().isForbidden());
        perform(get("/api/v1/units/{id}/vehicles", flat), fixtures.member(tenant, "GUARD")).andExpect(status().isForbidden());

        for (int attempt = 0; attempt < 2; attempt++) {
            perform(delete("/api/v1/units/{id}/vehicles/{vehicle}", flat, car), owner).andExpect(status().isNoContent());
        }
        perform(get("/api/v1/units/{id}/vehicles", flat), owner)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(scooter.toString()));
        perform(get("/api/v1/units/{id}/vehicles?includeRetired=true", flat), owner)
                .andExpect(jsonPath("$.items.length()").value(2));
        perform(get("/api/v1/units/{id}/vehicles/{vehicle}", flat, car), owner)
                .andExpect(jsonPath("$.status").value("RETIRED"))
                .andExpect(jsonPath("$.retiredAt").isNotEmpty());
        assertThat(fixtures.count(tenant, "vehicle", "id = ? and status = 'RETIRED'", car)).isEqualTo(1);
        // A retired vehicle is final, and the application role cannot delete a row.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update vehicle set status = 'ACTIVE' where id = ?", car))).hasRootCauseInstanceOf(SQLException.class);
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update("delete from vehicle where id = ?", car)));
    }

    // Acceptance: an active registration number is unique per society after normalisation.
    // Mandatory idempotency: repeating a create adds nothing.
    @Test
    void anActiveRegistrationNumberIsUniquePerSocietyAfterNormalisation() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);

        String first = add(owner, flat, "MH12AB1234", "FOUR_WHEELER").andReturn().getResponse().getHeader("Location");
        String replay = add(owner, flat, " mh-12 ab 1234 ", "FOUR_WHEELER").andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        assertThat(replay).isEqualTo(first);
        assertThat(fixtures.count(tenant, "vehicle", "true")).isEqualTo(1);
        add(neighbour, otherFlat, "MH 12 AB 1234", "FOUR_WHEELER")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        for (String invalid : new String[] {"AB", "MH12AB1234567890", "!!!!", ""}) {
            add(owner, flat, invalid, "FOUR_WHEELER").andExpect(status().isBadRequest());
        }
        assertSqlState("23505", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                insert into vehicle (tenant_id, id, unit_id, registration_no_normalised, registration_display, kind, registered_by)
                values (?, ?, ?, 'MH12AB1234', 'MH12AB1234', 'OTHER', ?)
                """, tenant, UUID.randomUUID(), otherFlat, neighbour.membershipId())));

        // Once retired, the number is free again, and another society can hold the same number.
        perform(delete(first), owner).andExpect(status().isNoContent());
        add(neighbour, otherFlat, "MH12AB1234", "FOUR_WHEELER").andExpect(status().isCreated());
        UUID elsewhere = fixtures.society();
        Member stranger = fixtures.member(elsewhere, "OWNER");
        add(stranger, unit(elsewhere, stranger), "MH12AB1234", "FOUR_WHEELER").andExpect(status().isCreated());
    }

    @Test
    void onlyCommitteeCanAssignAnOwnerAndBothViewsDisambiguateBlocks() throws Exception {
        UUID tenant = fixtures.society();
        Member resident = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        Member neighbour = fixtures.member(tenant, "OWNER");
        for (String tower : List.of("East", "West")) {
            UUID block = UUID.randomUUID();
            UUID flat = UUID.randomUUID();
            fixtures.inTenant(tenant, () -> {
                jdbcTemplate.update("INSERT INTO society_block (tenant_id, id, name, kind) VALUES (?, ?, ?, 'TOWER')",
                        tenant, block, tower);
                jdbcTemplate.update("""
                        INSERT INTO society_unit (tenant_id, id, block_id, unit_label, wing, floor_label)
                        VALUES (?, ?, ?, '101', 'Legacy', '1')
                        """, tenant, flat, block);
                return jdbcTemplate.update("""
                        INSERT INTO unit_occupancy (tenant_id, id, unit_id, membership_id, relationship)
                        VALUES (?, ?, ?, ?, 'OWNER_RESIDENT')
                        """, tenant, UUID.randomUUID(), flat, resident.membershipId());
            });
            String body = fixtures.json(Map.of("registrationNumber", "MH12" + tower + "1234", "kind", "OTHER",
                    "ownerMembershipId", neighbour.membershipId()));
            perform(post("/api/v1/units/{id}/vehicles", flat).content(body), resident).andExpect(status().isForbidden());
            perform(post("/api/v1/units/{id}/vehicles", flat).content(body), secretary)
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.wing").value(tower))
                    .andExpect(jsonPath("$.ownerMembershipId").value(neighbour.membershipId().toString()));
            perform(get("/api/v1/gate/vehicles?unitId=" + flat), guard)
                    .andExpect(jsonPath("$.items[0].wing").value(tower))
                    .andExpect(jsonPath("$.items[0].unitLabel").value("101"))
                    .andExpect(jsonPath("$.items[0].ownerMembershipId").isEmpty())
                    .andExpect(jsonPath("$.nextCursor").hasJsonPath()).andExpect(jsonPath("$.nextCursor").isEmpty());
        }
    }

    @Test
    void tagIssuanceWaitsForConcurrentRetirementAndRechecksStatus() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, fixtures.member(tenant, "OWNER"));
        UUID car = lastSegment(add(secretary, flat, "MH12AB1234", "FOUR_WHEELER")
                .andReturn().getResponse().getHeader("Location"));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var issue = fixtures.inTenant(tenant, () -> {
                // Hold the retiring transaction open until the other connection waits for its row lock.
                jdbcTemplate.update("UPDATE vehicle SET status = 'RETIRED' WHERE id = ?", car);
                var pending = pool.submit(() -> perform(
                        put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, car, UUID.randomUUID())
                                .content(fixtures.json(Map.of("kind", "RFID", "reference", "RACE"))), secretary)
                        .andReturn().getResponse().getStatus());
                await().pollInSameThread().atMost(10, TimeUnit.SECONDS).until(() -> jdbcTemplate.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity
                            WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class));
                return pending;
            });
            assertThat(issue.get(10, TimeUnit.SECONDS)).isEqualTo(409);
        }
        assertThat(fixtures.count(tenant, "vehicle_tag", "vehicle_id = ?", car)).isZero();
    }

    // Acceptance: guard and visitor lists show masked registration numbers.
    @Test
    void guardsSeeMaskedRegistrationNumbersAndNothingElsePersonal() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID flat = unit(tenant, owner);
        fixtures.inTenant(tenant, () -> register.register(tenant,
                new NewVehicle(flat, "MH12AB1234", VehicleKind.EV_FOUR_WHEELER, "Tata Nexon", owner.membershipId()),
                owner.membershipId()));

        for (String query : new String[] {"registration=mh12 ab 1234", "unitId=" + flat}) {
            String body = perform(get("/api/v1/gate/vehicles?" + query), guard)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].registrationNumber").value("••••••1234"))
                    .andExpect(jsonPath("$.items[0].unitId").value(flat.toString()))
                    .andExpect(jsonPath("$.items[0].wing").value("North"))
                    .andExpect(jsonPath("$.items[0].kind").value("EV_FOUR_WHEELER"))
                    .andExpect(jsonPath("$.items[0].makeModel").isEmpty())
                    .andExpect(jsonPath("$.items[0].ownerMembershipId").isEmpty())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("MH12AB", "Nexon");
        }
        perform(get("/api/v1/gate/vehicles?registration=KA01ZZ0000"), guard).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/gate/vehicles"), guard).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        perform(get("/api/v1/gate/vehicles?unitId=" + flat), owner).andExpect(status().isForbidden());
        assertThat(VehicleRegister.mask("MH12AB1234")).isEqualTo("••••••1234");
        assertThat(VehicleRegister.mask("AB12")).isEqualTo("AB12");
    }

    // Acceptance: tags (RFID, FASTAG, STICKER) are stored as hashes with issue and return dates.
    @Test
    void tagsAreStoredAsHashesWithIssueAndReturnDates() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, owner);
        UUID car = lastSegment(add(owner, flat, "MH12AB1234", "FOUR_WHEELER").andReturn().getResponse().getHeader("Location"));
        UUID bike = lastSegment(add(owner, flat, "MH12XY0001", "TWO_WHEELER").andReturn().getResponse().getHeader("Location"));
        UUID tag = UUID.randomUUID();
        String body = "{\"kind\":\"FASTAG\",\"reference\":\"34161FA820328EE8\",\"issuedOn\":\"2026-12-01\"}";

        perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, car, tag).content(body), owner)
                .andExpect(status().isForbidden());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, car, tag).content(body), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.tags.length()").value(1))
                    .andExpect(jsonPath("$.tags[0].kind").value("FASTAG"))
                    .andExpect(jsonPath("$.tags[0].issuedOn").value("2026-12-01"))
                    .andExpect(jsonPath("$.tags[0].returnedOn").isEmpty());
        }
        // The same tag cannot be on a second vehicle, and one id cannot name two tags.
        perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, bike, UUID.randomUUID()).content(body), secretary)
                .andExpect(status().isConflict());
        perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, car, tag)
                        .content("{\"kind\":\"RFID\",\"reference\":\"OTHER\"}"), secretary)
                .andExpect(status().isConflict());

        Map<String, Object> stored = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap(
                "select * from vehicle_tag where id = ?", tag));
        assertThat(stored.get("tag_ref_hash").toString()).matches("[0-9a-f]{64}");
        assertThat(stored.toString()).doesNotContain("34161FA820328EE8");
        assertThat(fixtures.inTenant(tenant, () -> register.findByTag(tenant, TagKind.FASTAG, " 34161fa820328ee8 ")))
                .map(KnownVehicle::vehicleId).contains(car);
        assertThat(fixtures.inTenant(tenant, () -> register.findByTag(tenant, TagKind.RFID, "34161FA820328EE8"))).isEmpty();

        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}/return", flat, car, tag), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.tags[0].returnedOn").isNotEmpty());
        }
        assertThat(fixtures.inTenant(tenant, () -> register.findByTag(tenant, TagKind.FASTAG, "34161FA820328EE8"))).isEmpty();
        // A returned tag can be issued again, here to the other vehicle; retiring a vehicle returns its tags.
        UUID reissued = UUID.randomUUID();
        perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flat, bike, reissued).content(body), secretary)
                .andExpect(status().isOk());
        perform(delete("/api/v1/units/{unit}/vehicles/{vehicle}", flat, bike), owner).andExpect(status().isNoContent());
        assertThat(fixtures.count(tenant, "vehicle_tag", "id = ? and returned_on is not null", reissued)).isEqualTo(1);
    }

    // Acceptance: SOC-124 and SOC-201 can match and import against this table.
    @Test
    void plateReadersAndTheImportMatchAgainstTheRegister() {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);
        NewVehicle imported = new NewVehicle(flat, "ka 01 mh 8841", VehicleKind.TWO_WHEELER, null, null);

        KnownVehicle first = fixtures.inTenant(tenant, () -> register.register(tenant, imported, owner.membershipId()));
        KnownVehicle again = fixtures.inTenant(tenant, () -> register.register(tenant, imported, owner.membershipId()));

        assertThat(again).isEqualTo(first);
        assertThat(first.kind()).isEqualTo(VehicleKind.TWO_WHEELER);
        assertThat(fixtures.inTenant(tenant, () -> register.findActive(tenant, "KA-01-MH-8841"))).contains(first);
        assertThat(fixtures.inTenant(tenant, () -> register.findActive(tenant, "KA01MH0000"))).isEmpty();
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> register.register(tenant,
                new NewVehicle(otherFlat, "KA01MH8841", VehicleKind.TWO_WHEELER, null, null), neighbour.membershipId())))
                .isInstanceOf(RegistrationInUseException.class);
        assertThat(VehicleRegister.normalise(" mh 12 ab-1234 ")).isEqualTo("MH12AB1234");
        assertThatThrownBy(() -> VehicleRegister.normalise("x")).isInstanceOf(IllegalArgumentException.class);
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's vehicles or tags.
    @Test
    void anotherSocietyCannotReadOrWriteVehiclesOrTags() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member ownerA = fixtures.member(tenantA, "OWNER");
        Member secretaryA = fixtures.member(tenantA, "SECRETARY");
        Member secretaryB = fixtures.member(tenantB, "SECRETARY");
        Member guardB = fixtures.member(tenantB, "GUARD");
        UUID flatA = unit(tenantA, ownerA);
        UUID car = lastSegment(add(ownerA, flatA, "MH12AB1234", "FOUR_WHEELER").andReturn().getResponse().getHeader("Location"));
        UUID tag = UUID.randomUUID();
        perform(put("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}", flatA, car, tag)
                .content("{\"kind\":\"RFID\",\"reference\":\"R-1\"}"), secretaryA).andExpect(status().isOk());

        perform(get("/api/v1/units/{id}/vehicles", flatA), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/units/{id}/vehicles/{vehicle}", flatA, car), secretaryB).andExpect(status().isNotFound());
        add(secretaryB, flatA, "MH12ZZ0000", "OTHER").andExpect(status().isNotFound());
        perform(delete("/api/v1/units/{id}/vehicles/{vehicle}", flatA, car), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/units/{unit}/vehicles/{vehicle}/tags/{tag}/return", flatA, car, tag), secretaryB)
                .andExpect(status().isNotFound());
        perform(get("/api/v1/gate/vehicles?registration=MH12AB1234"), guardB).andExpect(jsonPath("$.items.length()").value(0));
        assertThat(fixtures.inTenant(tenantB, () -> register.findActive(tenantB, "MH12AB1234"))).isEmpty();
        assertThat(fixtures.inTenant(tenantB, () -> register.findByTag(tenantB, TagKind.RFID, "R-1"))).isEmpty();

        for (String table : new String[] {"vehicle", "vehicle_tag"}) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(tenantB, table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update vehicle set status = 'RETIRED' where id = ?", car))).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into vehicle (tenant_id, id, unit_id, registration_no_normalised, registration_display, kind, registered_by)
                values (?, ?, ?, 'KA01AA0001', 'KA01AA0001', 'OTHER', ?)
                """, tenantA, UUID.randomUUID(), flatA, ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into vehicle_tag (tenant_id, id, vehicle_id, kind, tag_ref_hash, issued_on, issued_by)
                values (?, ?, ?, 'RFID', repeat('a', 64), current_date, ?)
                """, tenantA, UUID.randomUUID(), car, secretaryA.membershipId())));
    }

    private UUID unit(UUID tenant, Member occupant) {
        UUID unit = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("insert into society_unit (id, tenant_id, unit_label, wing, floor_label)"
                    + " values (?, ?, ?, 'North', '2')", unit, tenant, "Flat " + unit);
            return jdbcTemplate.update("insert into unit_occupancy (id, tenant_id, unit_id, membership_id, relationship)"
                    + " values (?, ?, ?, ?, 'OWNER_RESIDENT')", UUID.randomUUID(), tenant, unit, occupant.membershipId());
        });
        return unit;
    }

    private ResultActions add(Member member, UUID unit, String registration, String kind) throws Exception {
        return perform(post("/api/v1/units/{id}/vehicles", unit)
                .content(fixtures.json(Map.of("registrationNumber", registration, "kind", kind))), member);
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).with(fixtures.as(member)));
    }

    private static UUID lastSegment(String location) {
        return UUID.fromString(location.substring(location.lastIndexOf('/') + 1));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
