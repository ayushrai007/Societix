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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-240 amenity resources, slots and versioned policy. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AmenitiesIT {

    private static final String AMENITIES = "/api/v1/amenities";
    private static final String ONE = AMENITIES + "/{id}";
    private static final String UNITS = ONE + "/units";
    private static final String SLOTS = ONE + "/slot-templates";
    private static final String POLICIES = ONE + "/policies";
    private static final String CLOSURES = ONE + "/closures";
    private static final String AVAILABILITY = ONE + "/availability?date={date}";
    private static final String SECRETARY = "SECRETARY";
    private static final String EXCLUSIVE = "EXCLUSIVE";
    private static final String MONDAY = "MONDAY";
    /** A Monday. */
    private static final String DAY = "2027-03-01";
    private static final String ITEMS = "$.items.length()";
    private static final String SLOT_COUNT = "$.slots.length()";
    private static final String STALE = "SOC-409-STALE-VERSION";
    private static final String NOT_GRANTED = "42501";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    AmenitiesIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                JsonMapper jsonMapper, PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    // Acceptance: a committee member defines an amenity, its units, slot templates and a policy version.
    // Mandatory idempotency for the creates.
    @Test
    void aCommitteeMemberDefinesAnAmenityItsUnitsSlotTemplatesAndAPolicyVersion() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = fixtures.member(tenant, "OWNER");
        String key = UUID.randomUUID().toString();

        UUID tennis = id(create(secretary, key, "Tennis court", EXCLUSIVE)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", AMENITIES + "/" + lastId(tenant)))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.active").value(true)));
        create(secretary, key, "Tennis court", EXCLUSIVE)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(tennis.toString()));
        assertThat(fixtures.count(tenant, "amenity", "true")).isEqualTo(1);

        String unitKey = UUID.randomUUID().toString();
        UUID court1 = id(send(post(UNITS, tennis), secretary, unitKey, Map.of("label", "Court 1"))
                .andExpect(status().isCreated()));
        send(post(UNITS, tennis), secretary, unitKey, Map.of("label", "Court 1"))
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(court1.toString()));
        send(post(UNITS, tennis), secretary, newKey(), Map.of("label", "Court 2")).andExpect(status().isCreated());
        send(post(SLOTS, tennis), secretary, newKey(), slot(MONDAY, "06:00", 60, 1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.localStart").value("06:00:00"));
        send(post(POLICIES, tennis), secretary, newKey(), rules(7, 500_00))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", AMENITIES + "/" + tennis + "/policies/1"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.validTo").isEmpty());

        // A resident reads what the committee set up, and cannot change it.
        perform(get(ONE, tennis), owner)
                .andExpect(jsonPath("$.kind").value(EXCLUSIVE))
                .andExpect(jsonPath("$.units.length()").value(2))
                .andExpect(jsonPath("$.slotTemplates[0].weekday").value(MONDAY))
                .andExpect(jsonPath("$.slotTemplates[0].durationMinutes").value(60))
                .andExpect(jsonPath("$.currentPolicy.advanceDays").value(7))
                .andExpect(jsonPath("$.currentPolicy.feeMinor").value(500_00));
        perform(get(AMENITIES), owner).andExpect(jsonPath(ITEMS).value(1));
        create(owner, newKey(), "Sneaky", EXCLUSIVE).andExpect(status().isForbidden());
        send(post(UNITS, tennis), owner, newKey(), Map.of("label", "Court 3")).andExpect(status().isForbidden());
        perform(post(AMENITIES).content(fixtures.json(Map.of("name", "No key", "kind", EXCLUSIVE))), secretary)
                .andExpect(status().isBadRequest());
    }

    // The facility manager runs the amenities but only the committee sets fees and restrictions.
    @Test
    void theFacilityManagerSetsUpSlotsButOnlyTheCommitteeSetsTheRules() throws Exception {
        UUID tenant = fixtures.society();
        Member manager = fixtures.member(tenant, "FACILITY_MANAGER");
        Member treasurer = fixtures.member(tenant, "TREASURER");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID gym = id(create(manager, newKey(), "Gym", "SHARED_CAPACITY").andExpect(status().isCreated()));

        send(post(SLOTS, gym), manager, newKey(), slot("SUNDAY", "07:30", 90, 20)).andExpect(status().isCreated());
        send(post(POLICIES, gym), manager, newKey(), rules(3, 0)).andExpect(status().isForbidden());
        send(post(POLICIES, gym), treasurer, newKey(), rules(3, 0)).andExpect(status().isCreated());
        perform(get(ONE, gym), guard).andExpect(status().isForbidden());
        perform(get(ONE, UUID.randomUUID()), manager).andExpect(status().isNotFound());

        // A change is made against the version the caller read.
        perform(patch(ONE, gym).content(fixtures.json(Map.of("expectedVersion", 0, "location", "Clubhouse"))), manager)
                .andExpect(jsonPath("$.location").value("Clubhouse"));
        perform(patch(ONE, gym).content(fixtures.json(Map.of("expectedVersion", 0, "name", "Fitness room"))), manager)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(STALE));
    }

    // Acceptance: a booking keeps the policy version it was made under. Bookings arrive with SOC-241;
    // what this ticket guarantees is that a version, once written, stays readable and never changes.
    @Test
    void changingTheRulesAddsAVersionAndEarlierVersionsStayAsTheyWere() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, SECRETARY);
        UUID hall = id(create(secretary, newKey(), "Party hall", EXCLUSIVE));
        JsonNode first = json(send(post(POLICIES, hall), secretary, newKey(), with(rules(30, 2_000_00),
                "restrictionBylawReference", "Bylaw 14(c)")));
        String policyKey = UUID.randomUUID().toString();
        JsonNode second = json(send(post(POLICIES, hall), secretary, policyKey,
                with(rules(45, 2_500_00), "expectedCurrentVersion", 1)).andExpect(jsonPath("$.version").value(2)));
        // A retry adds nothing, and a writer who has not seen version 2 is refused.
        send(post(POLICIES, hall), secretary, policyKey, with(rules(45, 2_500_00), "expectedCurrentVersion", 1))
                .andExpect(header().string("Idempotent-Replayed", "true"));
        send(post(POLICIES, hall), secretary, newKey(), with(rules(60, 0), "expectedCurrentVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(STALE));

        // Version 1 reads exactly as it was written, and ended the moment version 2 began.
        perform(get(POLICIES + "/1", hall), secretary)
                .andExpect(jsonPath("$.id").value(first.get("id").asString()))
                .andExpect(jsonPath("$.feeMinor").value(2_000_00))
                .andExpect(jsonPath("$.advanceDays").value(30))
                .andExpect(jsonPath("$.restrictionBylawReference").value("Bylaw 14(c)"))
                .andExpect(jsonPath("$.validTo").value(second.get("validFrom").asString()));
        perform(get(POLICIES, hall), secretary)
                .andExpect(jsonPath(ITEMS).value(2))
                .andExpect(jsonPath("$.items[0].version").value(2));
        perform(get(ONE, hall), secretary).andExpect(jsonPath("$.currentPolicy.version").value(2));
        perform(get(POLICIES + "/9", hall), secretary).andExpect(status().isNotFound());

        // The database refuses to edit, re-end or delete a version, whatever the service does.
        UUID firstId = UUID.fromString(first.get("id").asString());
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update amenity_policy set fee_minor = 0 where id = ?", firstId)));
        assertSqlState("23514", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update amenity_policy set valid_during = tstzrange(lower(valid_during), NULL) where id = ?", firstId)));
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "delete from amenity_policy where id = ?", firstId)));
        assertThat(fixtures.count(tenant, "amenity_policy", "upper_inf(valid_during)")).isEqualTo(1);
    }

    // Acceptance: closures block availability. Slot times are local times in the society's zone.
    @Test
    void aClosureTakesItsSlotsOutOfAvailabilityUntilItIsCancelled() throws Exception {
        UUID tenant = fixtures.society("Asia/Kolkata");
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = fixtures.member(tenant, "OWNER");
        UUID court = id(create(secretary, newKey(), "Badminton court", EXCLUSIVE));
        UUID unit = id(send(post(UNITS, court), secretary, newKey(), Map.of("label", "Court 1")));
        UUID morning = id(send(post(SLOTS, court), secretary, newKey(), slot(MONDAY, "06:00", 60, 1)));
        UUID evening = id(send(post(SLOTS, court), secretary, newKey(), slot(MONDAY, "18:00", 60, 1)));

        // 06:00 in Kolkata is 00:30 UTC.
        perform(get(AVAILABILITY, court, DAY), owner)
                .andExpect(jsonPath("$.timezone").value("Asia/Kolkata"))
                .andExpect(jsonPath(SLOT_COUNT).value(2))
                .andExpect(jsonPath("$.slots[0].slotTemplateId").value(morning.toString()))
                .andExpect(jsonPath("$.slots[0].startsAt").value("2027-03-01T00:30:00Z"))
                .andExpect(jsonPath("$.slots[0].endsAt").value("2027-03-01T01:30:00Z"))
                .andExpect(jsonPath("$.slots[0].unitIds[0]").value(unit.toString()));
        perform(get(AVAILABILITY, court, "2027-03-02"), owner).andExpect(jsonPath(SLOT_COUNT).value(0));

        // Closed from 15:30 to 19:30 local time: the evening slot goes, the morning slot stays.
        String closureKey = UUID.randomUUID().toString();
        Map<String, Object> repairs = Map.of("from", "2027-03-01T10:00:00Z", "to", "2027-03-01T14:00:00Z",
                "reason", "Floor repairs");
        UUID closure = id(send(post(CLOSURES, court), secretary, closureKey, repairs).andExpect(status().isCreated()));
        send(post(CLOSURES, court), secretary, closureKey, repairs)
                .andExpect(header().string("Idempotent-Replayed", "true"));
        send(post(CLOSURES, court), owner, newKey(), repairs).andExpect(status().isForbidden());
        perform(get(AVAILABILITY, court, DAY), owner)
                .andExpect(jsonPath(SLOT_COUNT).value(1))
                .andExpect(jsonPath("$.slots[0].slotTemplateId").value(morning.toString()))
                .andExpect(jsonPath("$.closures[0].reason").value("Floor repairs"));
        perform(get(CLOSURES, court), owner).andExpect(jsonPath(ITEMS).value(1));

        // Cancelling the closure opens the slot again; cancelling twice changes nothing.
        perform(post(CLOSURES + "/{closure}/cancel", court, closure), secretary)
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty());
        perform(post(CLOSURES + "/{closure}/cancel", court, closure), secretary).andExpect(status().isOk());
        perform(get(AVAILABILITY, court, DAY), owner)
                .andExpect(jsonPath(SLOT_COUNT).value(2))
                .andExpect(jsonPath("$.closures.length()").value(0));

        // A slot or an amenity that is switched off offers nothing.
        perform(post(SLOTS + "/{slot}/deactivate", court, evening), secretary).andExpect(status().isNoContent());
        perform(get(AVAILABILITY, court, DAY), owner).andExpect(jsonPath(SLOT_COUNT).value(1));
        perform(patch(ONE, court).content(fixtures.json(Map.of("expectedVersion", 0, "active", false))), secretary)
                .andExpect(jsonPath("$.version").value(1));
        perform(get(AVAILABILITY, court, DAY), owner).andExpect(jsonPath(SLOT_COUNT).value(0));
    }

    @Test
    void springForwardOmitsMissingAndCrossingSlotsWithoutOverlappingTheRest() throws Exception {
        UUID tenant = fixtures.society("America/New_York");
        Member secretary = fixtures.member(tenant, SECRETARY);
        UUID court = id(create(secretary, newKey(), "Early court", EXCLUSIVE));
        UUID before = sundaySlot(secretary, court, "00:30", 60);
        sundaySlot(secretary, court, "01:30", 60);
        sundaySlot(secretary, court, "02:30", 30);
        UUID after = sundaySlot(secretary, court, "03:00", 60);

        perform(get(AVAILABILITY, court, "2027-03-14"), secretary)
                .andExpect(jsonPath(SLOT_COUNT).value(2))
                .andExpect(jsonPath("$.slots[0].slotTemplateId").value(before.toString()))
                .andExpect(jsonPath("$.slots[0].endsAt").value("2027-03-14T06:30:00Z"))
                .andExpect(jsonPath("$.slots[1].slotTemplateId").value(after.toString()))
                .andExpect(jsonPath("$.slots[1].startsAt").value("2027-03-14T07:00:00Z"))
                .andExpect(jsonPath("$.slots[1].endsAt").value("2027-03-14T08:00:00Z"));
        perform(get(AVAILABILITY, court, "2027-03-21"), secretary).andExpect(jsonPath(SLOT_COUNT).value(4));
    }

    @Test
    void fallBackOffersTheFirstOccurrenceAndOmitsSlotsCrossingTheClockChange() throws Exception {
        UUID tenant = fixtures.society("America/New_York");
        Member secretary = fixtures.member(tenant, SECRETARY);
        UUID court = id(create(secretary, newKey(), "Late court", EXCLUSIVE));
        UUID first = sundaySlot(secretary, court, "01:00", 30);
        sundaySlot(secretary, court, "01:30", 60);
        UUID after = sundaySlot(secretary, court, "02:30", 30);

        perform(get(AVAILABILITY, court, "2027-11-07"), secretary)
                .andExpect(jsonPath(SLOT_COUNT).value(2))
                .andExpect(jsonPath("$.slots[0].slotTemplateId").value(first.toString()))
                .andExpect(jsonPath("$.slots[0].startsAt").value("2027-11-07T05:00:00Z"))
                .andExpect(jsonPath("$.slots[0].endsAt").value("2027-11-07T05:30:00Z"))
                .andExpect(jsonPath("$.slots[1].slotTemplateId").value(after.toString()))
                .andExpect(jsonPath("$.slots[1].startsAt").value("2027-11-07T07:30:00Z"));
    }

    private UUID sundaySlot(Member secretary, UUID amenity, String start, int minutes) throws Exception {
        return id(send(post(SLOTS, amenity), secretary, newKey(), slot("SUNDAY", start, minutes, 1))
                .andExpect(status().isCreated()));
    }

    // Acceptance: the policy has at most about ten fields (the ten are checked one by one here).
    @Test
    void theTenRulesAndTheSlotsAreChecked() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, SECRETARY);
        UUID pool = id(create(secretary, newKey(), "Pool", EXCLUSIVE));

        create(secretary, newKey(), " pool ", EXCLUSIVE).andExpect(status().isConflict());
        send(post(UNITS, pool), secretary, newKey(), Map.of("label", "Lane 1")).andExpect(status().isCreated());
        send(post(UNITS, pool), secretary, newKey(), Map.of("label", "lane 1")).andExpect(status().isConflict());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "06:00", 90, 1)).andExpect(status().isCreated());
        // 07:00 starts inside the 06:00-07:30 slot; 07:30 follows it.
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "07:00", 60, 1)).andExpect(status().isConflict());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "07:30", 60, 1)).andExpect(status().isCreated());
        send(post(SLOTS, pool), secretary, newKey(), slot("TUESDAY", "07:00", 60, 1)).andExpect(status().isCreated());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "23:30", 60, 1)).andExpect(status().isBadRequest());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "09:00:30", 60, 1)).andExpect(status().isBadRequest());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "10:00", 60, 2)).andExpect(status().isBadRequest());
        send(post(SLOTS, pool), secretary, newKey(), slot(MONDAY, "11:00", 10, 1)).andExpect(status().isBadRequest());

        Map<String, Object> full = with(with(with(rules(14, 300_00), "maxPerUnitPerPeriod", 4), "rulesText",
                "No glass bottles."), "cooldownMinutes", 120);
        send(post(POLICIES, pool), secretary, newKey(), full)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.maxPerUnitPerPeriod").value(4))
                .andExpect(jsonPath("$.approvalRequired").value(false))
                .andExpect(jsonPath("$.depositMinor").value(1_000_00))
                .andExpect(jsonPath("$.guestAllowed").value(true))
                .andExpect(jsonPath("$.guestFeeMinor").value(50_00))
                .andExpect(jsonPath("$.cooldownMinutes").value(120))
                .andExpect(jsonPath("$.rulesText").value("No glass bottles."))
                .andExpect(jsonPath("$.restrictionBylawReference").isEmpty());
        send(post(POLICIES, pool), secretary, newKey(), with(rules(14, 0), "guestAllowed", false))
                .andExpect(status().isBadRequest());
        send(post(POLICIES, pool), secretary, newKey(), with(rules(14, 0), "feeMinor", 10.5))
                .andExpect(status().isBadRequest());
        send(post(POLICIES, pool), secretary, newKey(), with(rules(14, 0), "advanceDays", 400))
                .andExpect(status().isBadRequest());
        send(post(CLOSURES, pool), secretary, newKey(), Map.of("from", "2027-03-02T00:00:00Z", "to",
                "2027-03-01T00:00:00Z", "reason", "Backwards")).andExpect(status().isBadRequest());
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's amenities.
    @Test
    void anotherSocietyCannotReadOrWriteAmenities() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, SECRETARY);
        Member secretaryB = fixtures.member(tenantB, SECRETARY);
        UUID hallA = id(create(secretaryA, newKey(), "Party hall", EXCLUSIVE));
        send(post(UNITS, hallA), secretaryA, newKey(), Map.of("label", "Hall")).andExpect(status().isCreated());
        send(post(SLOTS, hallA), secretaryA, newKey(), slot(MONDAY, "10:00", 240, 1)).andExpect(status().isCreated());
        send(post(POLICIES, hallA), secretaryA, newKey(), rules(30, 0)).andExpect(status().isCreated());
        UUID closureA = id(send(post(CLOSURES, hallA), secretaryA, newKey(), Map.of("from", "2027-03-01T00:00:00Z",
                "to", "2027-03-02T00:00:00Z", "reason", "Painting")));

        perform(get(AMENITIES), secretaryB).andExpect(jsonPath(ITEMS).value(0));
        perform(get(ONE, hallA), secretaryB).andExpect(status().isNotFound());
        perform(get(POLICIES + "/1", hallA), secretaryB).andExpect(status().isNotFound());
        perform(get(AVAILABILITY, hallA, DAY), secretaryB).andExpect(status().isNotFound());
        send(post(UNITS, hallA), secretaryB, newKey(), Map.of("label", "Planted")).andExpect(status().isNotFound());
        send(post(SLOTS, hallA), secretaryB, newKey(), slot("FRIDAY", "10:00", 60, 1)).andExpect(status().isNotFound());
        send(post(POLICIES, hallA), secretaryB, newKey(), rules(1, 0)).andExpect(status().isNotFound());
        perform(post(CLOSURES + "/{closure}/cancel", hallA, closureA), secretaryB).andExpect(status().isNotFound());
        perform(patch(ONE, hallA).content(fixtures.json(Map.of("expectedVersion", 0, "name", "Taken"))), secretaryB)
                .andExpect(status().isNotFound());

        for (String table : List.of("amenity", "amenity_unit", "amenity_slot_template", "amenity_policy",
                "amenity_closure")) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(tenantB, table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        int taken = fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update amenity set name = 'Taken', version = version + 1 where id = ?", hallA));
        assertThat(taken).isZero();
        int cancelled = fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update amenity_closure set cancelled_at = clock_timestamp() where id = ?", closureA));
        assertThat(cancelled).isZero();
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into amenity (tenant_id, id, name, kind, created_by) values (?, ?, 'Planted', 'EXCLUSIVE', ?)",
                tenantA, UUID.randomUUID(), secretaryA.membershipId())));
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into amenity_unit (tenant_id, id, amenity_id, label) values (?, ?, ?, 'Planted')",
                tenantA, UUID.randomUUID(), hallA)));
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(tenantA, () -> jdbcTemplate.update(
                "delete from amenity where id = ?", hallA)));
    }

    private UUID lastId(UUID tenant) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from amenity order by created_at desc limit 1", UUID.class));
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static Map<String, Object> slot(String weekday, String localStart, int durationMinutes, int capacity) {
        return Map.of("weekday", weekday, "localStart", localStart, "durationMinutes", durationMinutes, "capacity",
                capacity);
    }

    private static Map<String, Object> rules(int advanceDays, long feeMinor) {
        Map<String, Object> rules = new HashMap<>();
        rules.put("advanceDays", advanceDays);
        rules.put("approvalRequired", false);
        rules.put("feeMinor", feeMinor);
        rules.put("depositMinor", 1_000_00);
        rules.put("guestAllowed", true);
        rules.put("guestFeeMinor", 50_00);
        rules.put("cooldownMinutes", 0);
        return rules;
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        body.put(field, value);
        return body;
    }

    private ResultActions create(Member member, String key, String name, String kind) throws Exception {
        return send(post(AMENITIES), member, key, Map.of("name", name, "kind", kind));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Member member, String key, Object body)
            throws Exception {
        return perform(request.header("Idempotency-Key", key).content(fixtures.json(body)), member);
    }

    private JsonNode json(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private UUID id(ResultActions result) throws Exception {
        return UUID.fromString(json(result).get("id").asString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).with(fixtures.as(member)));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
