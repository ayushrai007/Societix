package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-127 parking areas, slots and dated allotments. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ParkingIT {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Kolkata"));

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    ParkingIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate, JsonMapper jsonMapper,
              PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    // Acceptance: POST /parking-areas/{id}/slots:bulk creates slots from a prefix and number range.
    @Test
    void theCommitteeCreatesAreasAndBulkSlotsFromAPrefixAndRange() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member owner = fixtures.member(tenant, "OWNER");

        perform(post("/api/v1/parking-areas").content(area("Basement 1", "RESIDENT")), owner).andExpect(status().isForbidden());
        UUID area = id(perform(post("/api/v1/parking-areas").content(area("Basement 1", "RESIDENT")), secretary)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("RESIDENT"))
                .andExpect(jsonPath("$.active").value(true)));
        // Repeating a create returns the same area; the same name with other details is a conflict.
        assertThat(id(perform(post("/api/v1/parking-areas").content(area(" Basement 1 ", "RESIDENT")), secretary)
                .andExpect(status().isCreated()))).isEqualTo(area);
        perform(post("/api/v1/parking-areas").content(area("Basement 1", "VISITOR")), secretary).andExpect(status().isConflict());

        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("B1-", 8, 12, "FOUR_WHEELER")), secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(5))
                .andExpect(jsonPath("$.existing").value(0))
                .andExpect(jsonPath("$.slots[0].label").value("B1-08"))
                .andExpect(jsonPath("$.slots[4].label").value("B1-12"))
                .andExpect(jsonPath("$.slots[0].vehicleKind").value("FOUR_WHEELER"));
        // A repeated or overlapping range adds only the labels that are missing.
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("B1-", 10, 14, "FOUR_WHEELER")), secretary)
                .andExpect(jsonPath("$.created").value(2))
                .andExpect(jsonPath("$.existing").value(3));
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("B1-", 5, 4, "FOUR_WHEELER")), secretary)
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("X", 1, 501, "FOUR_WHEELER")), secretary)
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", UUID.randomUUID()).content(slots("X", 1, 2, "OTHER")), secretary)
                .andExpect(status().isNotFound());

        perform(get("/api/v1/parking-areas"), fixtures.member(tenant, "AUDITOR"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").hasJsonPath())
                .andExpect(jsonPath("$.nextCursor").isEmpty())
                .andExpect(jsonPath("$.items[0].activeSlots").value(7));
        perform(get("/api/v1/parking-areas/{id}", area), secretary).andExpect(jsonPath("$.slots.length()").value(7));
        assertThat(fixtures.count(tenant, "parking_slot", "true")).isEqualTo(7);
    }

    // Acceptance: two overlapping allotments of one slot are rejected by the database.
    // Mandatory idempotency: repeating an allotment or a release changes nothing.
    @Test
    void overlappingAllotmentsOfOneSlotAreRejectedByTheDatabase() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant);
        UUID otherFlat = unit(tenant);
        UUID slot = slot(secretary, "Basement", "RESIDENT", "FOUR_WHEELER");

        UUID first = id(allot(secretary, slot, flat, null, null, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.validFrom").value(TODAY.toString()))
                .andExpect(jsonPath("$.validUntil").isEmpty()));
        assertThat(id(allot(secretary, slot, flat, null, null, null).andExpect(status().isCreated()))).isEqualTo(first);
        assertThat(fixtures.count(tenant, "parking_allotment", "true")).isEqualTo(1);

        allot(secretary, slot, otherFlat, null, null, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        allot(secretary, slot, otherFlat, null, TODAY.plusDays(30), TODAY.plusDays(60)).andExpect(status().isConflict());
        allot(secretary, slot, otherFlat, null, TODAY.plusDays(5), TODAY.plusDays(5)).andExpect(status().isBadRequest());
        // The database refuses the overlap even from a caller that bypasses the service.
        assertSqlState("23P01", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                insert into parking_allotment (tenant_id, id, slot_id, unit_id, valid_during, allotted_by)
                values (?, ?, ?, ?, daterange(current_date + 10, current_date + 20), ?)
                """, tenant, UUID.randomUUID(), slot, otherFlat, secretary.membershipId())));

        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/parking-allotments/{id}/release", first), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RELEASED"))
                    .andExpect(jsonPath("$.validUntil").value(TODAY.toString()))
                    .andExpect(jsonPath("$.releasedBy").value(secretary.membershipId().toString()));
        }
        // A release on the first day leaves no occupied dates.
        allot(secretary, slot, otherFlat, null, TODAY, null).andExpect(status().isCreated());
        perform(get("/api/v1/parking-allotments?slotId=" + slot + "&active=false"), secretary)
                .andExpect(jsonPath("$.items.length()").value(2));
        perform(get("/api/v1/parking-allotments?unitId=" + flat), secretary).andExpect(jsonPath("$.items.length()").value(0));
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update parking_allotment set valid_during = daterange(lower(valid_during), null), released_by = ? where id = ?",
                secretary.membershipId(), first))).hasRootCauseInstanceOf(SQLException.class);
    }

    @Test
    void cancellingBeforeTheStartFreesTheOriginalDateAndKeepsHistory() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID slot = slot(secretary, "Basement", "RESIDENT", "FOUR_WHEELER");
        LocalDate start = TODAY.plusWeeks(1);
        UUID first = id(allot(secretary, slot, unit(tenant), null, start, start.plusWeeks(2)));
        perform(post("/api/v1/parking-allotments/{id}/release", first), secretary)
                .andExpect(status().isOk()).andExpect(jsonPath("$.validUntil").value(start.toString()));
        allot(secretary, slot, unit(tenant), null, start, null).andExpect(status().isCreated());
        perform(get("/api/v1/parking-allotments/{id}", first), secretary)
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.validFrom").value(start.toString()));
    }

    @Test
    void parkingFollowsTheSocietyDateAndPreservesOccupiedDaysOnRelease() throws Exception {
        for (String zone : new String[] {"Pacific/Pago_Pago", "Pacific/Kiritimati"}) {
            UUID tenant = fixtures.society();
            Member secretary = fixtures.member(tenant, "SECRETARY");
            fixtures.inTenant(tenant, () -> jdbcTemplate.update("UPDATE society SET timezone = ? WHERE id = ?", zone, tenant));
            LocalDate today = LocalDate.now(ZoneId.of(zone));
            UUID slot = slot(secretary, "Basement", "RESIDENT", "FOUR_WHEELER");
            UUID flat = unit(tenant);
            UUID old = id(allot(secretary, slot, flat, null, today.minusDays(3), null));
            perform(post("/api/v1/parking-allotments/{id}/release", old), secretary)
                    .andExpect(jsonPath("$.validUntil").value(today.toString()));
            allot(secretary, slot, flat, null, today.minusDays(1), today).andExpect(status().isConflict());
            allot(secretary, slot, flat, null, null, today.plusDays(1))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.validFrom").value(today.toString()));
            perform(get("/api/v1/parking-allotments"), secretary).andExpect(jsonPath("$.items.length()").value(1));
            perform(post("/api/v1/parking-slots/{id}/retire", slot), secretary).andExpect(status().isConflict());
        }
    }

    @Test
    void historyPagesBeyondFiveHundredRowsIncludingTiedStartDates() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID slot = slot(secretary, "Basement", "RESIDENT", "FOUR_WHEELER");
        UUID flat = unit(tenant);
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                INSERT INTO parking_allotment (tenant_id, id, slot_id, unit_id, valid_during, allotted_by)
                SELECT ?, gen_random_uuid(), ?, ?, daterange(current_date - n, current_date - n + 1), ?
                FROM generate_series(1, 501) n
                """, tenant, slot, flat, secretary.membershipId()));
        UUID other = slot(secretary, "Roof", "RESIDENT", "FOUR_WHEELER");
        allot(secretary, other, flat, null, TODAY.plusWeeks(1), null).andExpect(status().isCreated());
        allot(secretary, slot, flat, null, TODAY.plusWeeks(1), null).andExpect(status().isCreated());
        String path = "/api/v1/parking-allotments?active=false&unitId=" + flat;
        var seen = new HashSet<String>();
        String cursor = null;
        for (int page = 0; page < 7; page++) {
            String query = page == 0 ? "&limit=1" : "&limit=100&cursor=" + cursor;
            JsonNode result = fixtures.read(perform(get(path + query), secretary).andExpect(status().isOk())
                    .andExpect(jsonPath("$.nextCursor").hasJsonPath()).andReturn().getResponse().getContentAsString());
            for (JsonNode item : result.get("items")) {
                assertThat(seen.add(item.get("id").asString())).isTrue();
            }
            if (page == 6) {
                assertThat(result.get("nextCursor").isNull()).isTrue();
            } else {
                cursor = result.get("nextCursor").asString();
                assertThat(cursor).isNotBlank();
            }
        }
        assertThat(seen).hasSize(503);
        perform(get(path + "&limit=101"), secretary).andExpect(status().isBadRequest());
        perform(get(path + "&cursor=invalid"), secretary).andExpect(status().isBadRequest());
        perform(get(path + "&slotId=" + other), secretary).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test
    void anAllotmentNeedsAnActiveResidentSlotAndAMatchingVehicleOfTheUnit() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant);
        UUID otherFlat = unit(tenant);
        UUID slot = slot(secretary, "Basement", "RESIDENT", "FOUR_WHEELER");
        UUID visitorSlot = slot(secretary, "Visitor bay", "VISITOR", "FOUR_WHEELER");
        UUID car = vehicle(tenant, flat, "MH12AB1234", "FOUR_WHEELER", secretary);
        UUID scooter = vehicle(tenant, flat, "MH12XY0001", "TWO_WHEELER", secretary);
        UUID neighboursCar = vehicle(tenant, otherFlat, "MH12CD5678", "FOUR_WHEELER", secretary);

        allot(secretary, visitorSlot, flat, null, null, null).andExpect(status().isConflict());
        allot(secretary, slot, flat, scooter, null, null).andExpect(status().isBadRequest());
        allot(secretary, slot, flat, neighboursCar, null, null).andExpect(status().isBadRequest());
        allot(secretary, slot, UUID.randomUUID(), null, null, null).andExpect(status().isNotFound());
        allot(secretary, UUID.randomUUID(), flat, null, null, null).andExpect(status().isNotFound());
        allot(fixtures.member(tenant, "AUDITOR"), slot, flat, car, null, null).andExpect(status().isForbidden());
        allot(secretary, slot, flat, car, null, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vehicleId").value(car.toString()));
    }

    // Acceptance: retiring an area or slot with an active allotment returns 409.
    @Test
    void retiringAnAreaOrSlotWithAnAllotmentInForceIsRefused() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant);
        UUID area = id(perform(post("/api/v1/parking-areas").content(area("Basement", "RESIDENT")), secretary));
        JsonNode slots = fixtures.read(perform(post("/api/v1/parking-areas/{id}/slots:bulk", area)
                .content(slots("B-", 1, 2, "FOUR_WHEELER")), secretary).andReturn().getResponse().getContentAsString()).get("slots");
        UUID allotted = UUID.fromString(slots.get(0).get("id").asString());
        UUID free = UUID.fromString(slots.get(1).get("id").asString());
        UUID allotment = id(allot(secretary, allotted, flat, null, TODAY.plusDays(10), null));

        // A future allotment counts: it would be left pointing at a retired slot.
        perform(post("/api/v1/parking-slots/{id}/retire", allotted), secretary)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        perform(post("/api/v1/parking-areas/{id}/retire", area), secretary).andExpect(status().isConflict());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/parking-slots/{id}/retire", free), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RETIRED"));
        }
        allot(secretary, free, flat, null, null, null).andExpect(status().isConflict());

        perform(post("/api/v1/parking-allotments/{id}/release", allotment), secretary).andExpect(status().isOk());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/parking-areas/{id}/retire", area), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.active").value(false))
                    .andExpect(jsonPath("$.activeSlots").value(0));
        }
        // Retired, not deleted: the area, its slots and the released allotment are all still there.
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("B-", 3, 4, "OTHER")), secretary)
                .andExpect(status().isConflict());
        assertThat(fixtures.count(tenant, "parking_slot", "status = 'RETIRED'")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "parking_allotment", "released_at is not null")).isEqualTo(1);
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update parking_slot set status = 'ACTIVE' where id = ?", free))).hasRootCauseInstanceOf(SQLException.class);
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update("delete from parking_area where id = ?", area)));
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's parking.
    @Test
    void anotherSocietyCannotReadOrWriteParking() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, "SECRETARY");
        Member secretaryB = fixtures.member(tenantB, "SECRETARY");
        UUID flatA = unit(tenantA);
        UUID flatB = unit(tenantB);
        UUID slot = slot(secretaryA, "Basement", "RESIDENT", "FOUR_WHEELER");
        UUID area = fixtures.inTenant(tenantA, () -> jdbcTemplate.queryForObject(
                "select area_id from parking_slot where id = ?", UUID.class, slot));
        UUID allotment = id(allot(secretaryA, slot, flatA, null, null, null));

        perform(get("/api/v1/parking-areas"), secretaryB).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/parking-areas/{id}", area), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/parking-allotments/{id}", allotment), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/parking-allotments/{id}/release", allotment), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/parking-areas/{id}/retire", area), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/parking-slots/{id}/retire", slot), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/parking-areas/{id}/slots:bulk", area).content(slots("Z", 1, 2, "OTHER")), secretaryB)
                .andExpect(status().isNotFound());
        allot(secretaryB, slot, flatB, null, null, null).andExpect(status().isNotFound());

        for (String table : new String[] {"parking_area", "parking_slot", "parking_allotment"}) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(tenantB, table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update parking_area set active = false where id = ?", area))).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into parking_area (tenant_id, id, name, kind) values (?, ?, 'Stolen', 'RESIDENT')",
                tenantA, UUID.randomUUID())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into parking_slot (tenant_id, id, area_id, label, vehicle_kind) values (?, ?, ?, 'Z-1', 'OTHER')",
                tenantA, UUID.randomUUID(), area)));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into parking_allotment (tenant_id, id, slot_id, unit_id, valid_during, allotted_by)
                values (?, ?, ?, ?, daterange(current_date + 400, null), ?)
                """, tenantA, UUID.randomUUID(), slot, flatA, secretaryA.membershipId())));
    }

    private UUID slot(Member secretary, String areaName, String areaKind, String vehicleKind) throws Exception {
        UUID area = id(perform(post("/api/v1/parking-areas").content(area(areaName, areaKind)), secretary));
        return UUID.fromString(fixtures.read(perform(post("/api/v1/parking-areas/{id}/slots:bulk", area)
                .content(slots("S-", 1, 1, vehicleKind)), secretary).andReturn().getResponse().getContentAsString())
                .get("slots").get(0).get("id").asString());
    }

    private ResultActions allot(Member member, UUID slot, UUID unit, UUID vehicle, LocalDate from, LocalDate until)
            throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("slotId", slot, "unitId", unit));
        if (vehicle != null) {
            body.put("vehicleId", vehicle);
        }
        if (from != null) {
            body.put("validFrom", from.toString());
        }
        if (until != null) {
            body.put("validUntil", until.toString());
        }
        return perform(post("/api/v1/parking-allotments").content(fixtures.json(body)), member);
    }

    private UUID unit(UUID tenant) {
        UUID unit = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("insert into society_unit (id, tenant_id, unit_label, wing,"
                + " floor_label) values (?, ?, ?, 'North', '2')", unit, tenant, "Flat " + unit));
        return unit;
    }

    private UUID vehicle(UUID tenant, UUID unit, String registration, String kind, Member registeredBy) {
        UUID vehicle = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                insert into vehicle (tenant_id, id, unit_id, registration_no_normalised, registration_display, kind, registered_by)
                values (?, ?, ?, ?, ?, ?, ?)
                """, tenant, vehicle, unit, registration, registration, kind, registeredBy.membershipId()));
        return vehicle;
    }

    private String area(String name, String kind) {
        return fixtures.json(Map.of("name", name, "kind", kind, "covered", true));
    }

    private String slots(String prefix, int from, int to, String vehicleKind) {
        return fixtures.json(Map.of("prefix", prefix, "from", from, "to", to, "vehicleKind", vehicleKind));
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
