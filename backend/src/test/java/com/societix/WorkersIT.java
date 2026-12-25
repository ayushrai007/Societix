package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** SOC-125 workers: society staff, household help and their passcode entries at the gate. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WorkersIT {

    private static final String DEVICE_KEY = "ab".repeat(32);
    private static final String PHONE = "+919876543210";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    WorkersIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate, JsonMapper jsonMapper,
              PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    // Acceptance: a resident adds their own help (pending approval); the committee adds society staff.
    // Acceptance: worker phone numbers are encrypted.
    @Test
    void aResidentsHelpWaitsForApprovalAndTheCommitteeAddsStaffDirectly() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);
        String key = UUID.randomUUID().toString();

        String created = add(owner, key, "DAILY_HELP", "Sunita", PHONE, flat)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.kind").value("DAILY_HELP"))
                .andExpect(jsonPath("$.phone").isEmpty())
                .andExpect(jsonPath("$.phoneLast4").value("3210"))
                .andExpect(jsonPath("$.assignments[0].unitId").value(flat.toString()))
                .andExpect(jsonPath("$.assignments[0].employerMembershipId").value(owner.membershipId().toString()))
                .andReturn().getResponse().getContentAsString();
        UUID help = id(created);
        // Mandatory idempotency: the same key and request returns the same worker and adds nothing.
        add(owner, key, "DAILY_HELP", "Sunita", PHONE, flat)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(help.toString()));
        add(owner, key, "DAILY_HELP", "Someone else", PHONE, flat)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(fixtures.count(tenant, "worker", "true")).isEqualTo(1);

        // A resident adds help only for a unit they live in, and cannot add staff.
        add(owner, UUID.randomUUID().toString(), "DAILY_HELP", "Sunita", null, otherFlat).andExpect(status().isNotFound());
        add(owner, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, flat).andExpect(status().isBadRequest());
        add(owner, UUID.randomUUID().toString(), "DAILY_HELP", "Sunita", null, null).andExpect(status().isBadRequest());
        add(owner, UUID.randomUUID().toString(), "DAILY_HELP", "Sunita", "12345", flat).andExpect(status().isBadRequest());
        add(fixtures.member(tenant, "GUARD"), UUID.randomUUID().toString(), "DAILY_HELP", "X", null, flat)
                .andExpect(status().isForbidden());
        perform(post("/api/v1/workers").content(body("DAILY_HELP", "Sunita", null, flat)), owner).andExpect(status().isBadRequest());

        UUID gardener = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", PHONE, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.assignments.length()").value(0))
                .andReturn().getResponse().getContentAsString());

        // A pending worker cannot have a passcode; approval is the committee's, and is made once.
        perform(post("/api/v1/workers/{id}/passcode", help), secretary).andExpect(status().isConflict());
        perform(post("/api/v1/workers/{id}/decision", help).content("{\"decision\":\"APPROVED\"}"), owner)
                .andExpect(status().isForbidden());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/workers/{id}/decision", help).content("{\"decision\":\"APPROVED\"}"), secretary)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACTIVE"));
        }
        perform(post("/api/v1/workers/{id}/decision", help).content("{\"decision\":\"REJECTED\"}"), secretary)
                .andExpect(status().isConflict());

        // The committee sees the full number; the auditor and the resident see the last four digits.
        perform(get("/api/v1/workers"), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[?(@.id == '%s')].phone".formatted(gardener)).value(PHONE));
        perform(get("/api/v1/workers/{id}", help), fixtures.member(tenant, "AUDITOR"))
                .andExpect(jsonPath("$.phone").isEmpty())
                .andExpect(jsonPath("$.phoneLast4").value("3210"));
        perform(get("/api/v1/workers"), owner).andExpect(status().isForbidden());
        perform(get("/api/v1/workers/{id}", help), owner).andExpect(jsonPath("$.phone").isEmpty());
        perform(get("/api/v1/workers/{id}", help), neighbour).andExpect(status().isNotFound());
        perform(get("/api/v1/workers/{id}", gardener), owner).andExpect(status().isNotFound());
        perform(get("/api/v1/me/workers"), owner)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].displayName").value("Sunita"))
                .andExpect(jsonPath("$.items[0].phone").isEmpty());
        perform(get("/api/v1/me/workers"), neighbour).andExpect(jsonPath("$.items.length()").value(0));

        // At rest the number is ciphertext, and the stored replay response does not hold it either.
        byte[] stored = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select phone_enc from worker where id = ?", byte[].class, help));
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("9876543210");
        assertThat(fixtures.count(tenant, "idempotency_record", "response_body::text like '%9876543210%'")).isZero();
    }

    // Acceptance: removing one assignment keeps the worker's other assignments.
    @Test
    void removingOneAssignmentKeepsTheWorkersOtherAssignments() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "TENANT");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);
        UUID help = approvedHelp(owner, secretary, flat);

        String second = perform(post("/api/v1/workers/{id}/assignments", help)
                .content(fixtures.json(Map.of("unitId", otherFlat))), neighbour)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerMembershipId").value(neighbour.membershipId().toString()))
                .andReturn().getResponse().getContentAsString();
        // Assigning again returns the assignment that already holds.
        perform(post("/api/v1/workers/{id}/assignments", help).content(fixtures.json(Map.of("unitId", otherFlat))), secretary)
                .andExpect(jsonPath("$.id").value(id(second).toString()));
        assertThat(fixtures.count(tenant, "worker_assignment", "worker_id = ?", help)).isEqualTo(2);
        perform(post("/api/v1/workers/{id}/assignments", help).content(fixtures.json(Map.of("unitId", flat))), neighbour)
                .andExpect(status().isNotFound());

        UUID first = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from worker_assignment where worker_id = ? and unit_id = ?", UUID.class, help, flat));
        // A resident ends only their own unit's assignment.
        perform(delete("/api/v1/workers/{id}/assignments/{assignment}", help, first), neighbour).andExpect(status().isNotFound());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(delete("/api/v1/workers/{id}/assignments/{assignment}", help, id(second)), neighbour)
                    .andExpect(status().isNoContent());
        }

        perform(get("/api/v1/workers/{id}", help), secretary)
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.assignments.length()").value(1))
                .andExpect(jsonPath("$.assignments[0].unitId").value(flat.toString()));
        perform(get("/api/v1/me/workers"), owner).andExpect(jsonPath("$.items.length()").value(1));
        // Ended, not deleted: the row stays with its last day and who ended it.
        assertThat(fixtures.count(tenant, "worker_assignment",
                "id = ? and ended_by = ? and upper(valid_during) is not null", id(second), neighbour.membershipId())).isEqualTo(1);
        assertThat(fixtures.count(tenant, "worker_assignment", "id = ? and ended_by is null", first)).isEqualTo(1);
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "delete from worker_assignment where id = ?", first)));
    }

    // Acceptance: a STAFF_PASSCODE check-in creates one DAILY_HELP visit per assigned unit and notifies
    // residents of arrival. Acceptance: attendance is derived from gate entries and exits.
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aPasscodeEntryAdmitsTheWorkerOncePerAssignedUnitAndTellsTheResidents(CapturedOutput output) throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "TENANT");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);
        UUID help = approvedHelp(owner, secretary, flat);
        perform(post("/api/v1/workers/{id}/assignments", help).content(fixtures.json(Map.of("unitId", otherFlat))), secretary)
                .andExpect(status().isOk());
        UUID device = UUID.randomUUID();

        perform(post("/api/v1/workers/{id}/passcode", help), owner).andExpect(status().isForbidden());
        String passcode = passcode(secretary, help);
        assertThat(passcode).matches("[0-9]{6}");

        enter(guard, UUID.randomUUID(), device, "000000".equals(passcode) ? "000001" : "000000").andExpect(status().isNotFound());
        enter(owner, UUID.randomUUID(), device, passcode).andExpect(status().isForbidden());
        UUID entry = UUID.randomUUID();
        for (int attempt = 0; attempt < 2; attempt++) {
            enter(guard, entry, device, passcode)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.entry.id").value(entry.toString()))
                    .andExpect(jsonPath("$.displayName").value("Sunita"))
                    .andExpect(jsonPath("$.kind").value("DAILY_HELP"))
                    .andExpect(jsonPath("$.visits.length()").value(2));
        }
        // Already inside: a second scan returns the open entry and creates nothing.
        enter(guard, UUID.randomUUID(), device, passcode).andExpect(jsonPath("$.entry.id").value(entry.toString()));

        assertThat(fixtures.count(tenant, "worker_entry", "worker_id = ?", help)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? and category = 'DAILY_HELP'"
                + " and state = 'ADMITTED' and entry_mode = 'STAFF_PASSCODE' and unit_id in (?, ?)", entry, flat, otherFlat))
                .isEqualTo(2);
        // An arrival notice for each resident, and no approval prompt.
        assertThat(notices(tenant, owner)).containsExactly("Household help arrived");
        assertThat(notices(tenant, neighbour)).containsExactly("Household help arrived");
        assertThat(fixtures.count(tenant, "gate_visit", "state = 'AWAITING_HOST'")).isZero();
        perform(get("/api/v1/me/visits"), owner)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].state").value("ADMITTED"));

        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/gate/worker-entries/{id}/exit", entry), guard)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.entry.exitedAt").isNotEmpty());
        }
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? and state = 'EXITED'", entry)).isEqualTo(2);
        assertThat(fixtures.count(tenant, "worker_entry", "id = ? and exit_recorded_by = ?", entry, guard.userId())).isEqualTo(1);

        // The next day's arrival is a new entry; attendance is the list of entries and exits.
        UUID secondEntry = UUID.randomUUID();
        enter(guard, secondEntry, device, passcode).andExpect(jsonPath("$.entry.id").value(secondEntry.toString()));
        perform(get("/api/v1/workers/{id}/entries", help), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(secondEntry.toString()))
                .andExpect(jsonPath("$.items[0].exitedAt").isEmpty())
                .andExpect(jsonPath("$.items[1].exitedAt").isNotEmpty());
        perform(post("/api/v1/gate/worker-entries/{id}/exit", secondEntry), guard).andExpect(status().isOk());

        assertThat(output.getAll()).doesNotContain("Sunita", "9876543210");
    }

    @Test
    void aNewPasscodeReplacesTheOldOneAndIsStoredOnlyAsAKeyedHash() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID device = UUID.randomUUID();
        String passcode = passcode(secretary, help);

        // A new passcode replaces the old one, and an inactive worker's passcode stops working.
        String rotated = passcode(secretary, help);
        if (!rotated.equals(passcode)) {
            enter(guard, UUID.randomUUID(), device, passcode).andExpect(status().isNotFound());
        }
        assertThat(fixtures.count(tenant, "worker_credential", "worker_id = ?", help)).isEqualTo(1);
        perform(post("/api/v1/workers/{id}/deactivate", help), secretary).andExpect(jsonPath("$.status").value("INACTIVE"));
        enter(guard, UUID.randomUUID(), device, rotated).andExpect(status().isNotFound());

        // The passcode is stored only as a keyed hash.
        assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select passcode_hash from worker_credential where worker_id = ?", String.class, help)))
                .matches("[0-9a-f]{64}").doesNotContain(rotated);
        // No biometric data is captured: no column could hold a photo, fingerprint or face.
        assertThat(jdbcTemplate.queryForList("""
                select column_name from information_schema.columns
                where table_name in ('worker', 'worker_assignment', 'worker_credential', 'worker_entry')
                    and column_name ~ '(photo|image|biometric|finger|face|selfie)'
                """, String.class)).isEmpty();
    }

    @Test
    void helpWithNoUnitTodayIsRefusedAndStaffEnterWithoutAVisit() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID device = UUID.randomUUID();
        UUID unassignedHelp = id(add(secretary, UUID.randomUUID().toString(), "DAILY_HELP", "Sunita", null, null)
                .andExpect(jsonPath("$.status").value("ACTIVE")).andReturn().getResponse().getContentAsString());
        UUID gardener = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, null)
                .andReturn().getResponse().getContentAsString());

        enter(guard, UUID.randomUUID(), device, passcode(secretary, unassignedHelp))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        assertThat(fixtures.count(tenant, "worker_entry", "worker_id = ?", unassignedHelp)).isZero();

        UUID entry = UUID.randomUUID();
        enter(guard, entry, device, passcode(secretary, gardener))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("SOCIETY_STAFF"))
                .andExpect(jsonPath("$.visits.length()").value(0));
        assertThat(fixtures.count(tenant, "worker_entry", "id = ? and exited_at is null", entry)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "gate_visit", "true")).isZero();
    }

    // Mandatory tenancy isolation, and acceptance: phone numbers are never shown across societies.
    @Test
    void anotherSocietyCannotReachAWorkerTheirPasscodeOrTheirPhoneNumber() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member ownerA = fixtures.member(tenantA, "OWNER");
        Member secretaryA = fixtures.member(tenantA, "SECRETARY");
        Member guardA = fixtures.member(tenantA, "GUARD");
        Member ownerB = fixtures.member(tenantB, "OWNER");
        Member secretaryB = fixtures.member(tenantB, "SECRETARY");
        Member guardB = fixtures.member(tenantB, "GUARD");
        UUID flatA = unit(tenantA, ownerA);
        UUID flatB = unit(tenantB, ownerB);
        UUID help = approvedHelp(ownerA, secretaryA, flatA);
        String passcode = passcode(secretaryA, help);
        UUID entry = UUID.randomUUID();
        enter(guardA, entry, UUID.randomUUID(), passcode).andExpect(status().isOk());
        // The same person also works in society B: a separate record with its own number.
        UUID sameHelpInB = approvedHelp(ownerB, secretaryB, flatB);

        perform(get("/api/v1/workers/{id}", help), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/workers/{id}/entries", help), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/workers/{id}/decision", help).content("{\"decision\":\"REJECTED\"}"), secretaryB)
                .andExpect(status().isNotFound());
        perform(post("/api/v1/workers/{id}/deactivate", help), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/workers/{id}/passcode", help), secretaryB).andExpect(status().isNotFound());
        perform(post("/api/v1/workers/{id}/assignments", help).content(fixtures.json(Map.of("unitId", flatB))), secretaryB)
                .andExpect(status().isNotFound());
        perform(post("/api/v1/gate/worker-entries/{id}/exit", entry), guardB).andExpect(status().isNotFound());
        // Society A's passcode opens nothing in society B.
        enter(guardB, UUID.randomUUID(), UUID.randomUUID(), passcode).andExpect(status().isNotFound());
        String listB = perform(get("/api/v1/workers"), secretaryB)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(sameHelpInB.toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(listB).doesNotContain(help.toString());

        for (String table : List.of("worker", "worker_assignment", "worker_credential", "worker_entry")) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.count(tenantB, "worker", "id = ?", help)).isZero();
        assertThat(fixtures.count(tenantB, "worker_entry", "true")).isZero();
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update worker set status = 'INACTIVE' where id = ?", help))).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into worker (tenant_id, id, kind, display_name, status, requested_by)
                values (?, ?, 'DAILY_HELP', 'Planted', 'PENDING_APPROVAL', ?)
                """, tenantA, UUID.randomUUID(), ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into worker_assignment (tenant_id, id, worker_id, unit_id, valid_during, created_by)
                values (?, ?, ?, ?, daterange(current_date + 900, null), ?)
                """, tenantA, UUID.randomUUID(), help, flatA, ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into worker_credential (tenant_id, worker_id, passcode_hash, valid_until, issued_by)
                values (?, ?, repeat('b', 64), now() + interval '1 day', ?)
                """, tenantA, sameHelpInB, secretaryA.membershipId())));
    }

    private UUID approvedHelp(Member resident, Member secretary, UUID unit) throws Exception {
        UUID help = id(add(resident, UUID.randomUUID().toString(), "DAILY_HELP", "Sunita", PHONE, unit)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        perform(post("/api/v1/workers/{id}/decision", help).content("{\"decision\":\"APPROVED\"}"), secretary)
                .andExpect(status().isOk());
        return help;
    }

    private String passcode(Member secretary, UUID worker) throws Exception {
        return fixtures.read(perform(post("/api/v1/workers/{id}/passcode", worker), secretary)
                .andExpect(status().isOk()).andExpect(jsonPath("$.validUntil").isNotEmpty())
                .andReturn().getResponse().getContentAsString()).get("passcode").asString();
    }

    private ResultActions enter(Member guard, UUID entry, UUID device, String passcode) throws Exception {
        return perform(put("/api/v1/gate/worker-entries/{id}", entry).content(fixtures.json(
                Map.of("deviceId", device, "deviceKey", DEVICE_KEY, "passcode", passcode))), guard);
    }

    private ResultActions add(Member member, String key, String kind, String name, String phone, UUID unit) throws Exception {
        return perform(post("/api/v1/workers").header("Idempotency-Key", key).content(body(kind, name, phone, unit)), member);
    }

    private String body(String kind, String name, String phone, UUID unit) {
        Map<String, Object> body = new HashMap<>(Map.of("kind", kind, "displayName", name));
        if (phone != null) {
            body.put("phone", phone);
        }
        if (unit != null) {
            body.put("unitId", unit);
        }
        return fixtures.json(body);
    }

    private List<String> notices(UUID tenant, Member resident) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForList("""
                select payload ->> 'title' from outbox where event_type = 'notification.requested'
                    and payload ->> 'residentId' = ?
                """, String.class, resident.userId().toString()));
    }

    private UUID unit(UUID tenant, Member occupant) {
        UUID unit = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("insert into society_unit (id, tenant_id, unit_label, wing, floor_label)"
                    + " values (?, ?, ?, 'North', '2')", unit, tenant, "Flat " + unit);
            return jdbcTemplate.update("insert into unit_occupancy (id, tenant_id, unit_id, membership_id, relationship)"
                    + " values (?, ?, ?, ?, 'TENANT')", UUID.randomUUID(), tenant, unit, occupant.membershipId());
        });
        return unit;
    }

    private UUID id(String json) {
        return UUID.fromString(fixtures.read(json).get("id").asString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).with(fixtures.as(member)));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
