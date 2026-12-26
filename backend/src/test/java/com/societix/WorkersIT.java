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
import com.societix.gate.api.GateController.Category;
import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.internal.GateOperations;
import com.societix.gate.internal.Workers;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** SOC-125 workers: society staff, household help and their passcode entries at the gate. */
// The tablet and society limits are lowered so one test can reach each of the three.
@SpringBootTest(properties = {"societix.outbox.poller.enabled=false",
        "societix.gate.passcode-attempts.per-device=6", "societix.gate.passcode-attempts.per-society=7"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WorkersIT {

    private static final String DEVICE_KEY = "ab".repeat(32);
    private static final String PHONE = "+919876543210";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final Workers workers;
    /** The schema owner, to move an arrival into the past; the runtime role cannot change it. */
    private final JdbcTemplate schemaOwner;

    @Autowired
    WorkersIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate, JsonMapper jsonMapper,
              PlatformTransactionManager transactionManager, Workers workers, Flyway flyway) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
        this.workers = workers;
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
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
                .andExpect(jsonPath("$.phone").doesNotExist())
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

        add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", PHONE, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.assignments.length()").value(0));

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

        // At rest the number is ciphertext, and the stored replay response does not hold it either.
        byte[] stored = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select phone_enc from worker where id = ?", byte[].class, help));
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("9876543210");
        assertThat(fixtures.count(tenant, "idempotency_record", "response_body::text like '%9876543210%'")).isZero();
    }

    // Acceptance: worker phone numbers are never shown in full; a resident sees only their own help.
    @Test
    void everyReaderSeesOnlyTheLastFourDigitsAndAResidentOnlyTheirOwnHelp() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        unit(tenant, neighbour);
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID gardener = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", PHONE, null)
                .andReturn().getResponse().getContentAsString());

        // Every reader, the committee included, sees only the last four digits.
        assertThat(perform(get("/api/v1/workers"), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[?(@.id == '%s')].phoneLast4".formatted(gardener)).value("3210"))
                .andReturn().getResponse().getContentAsString()).doesNotContain("9876543210");
        assertThat(perform(get("/api/v1/workers/{id}", help), secretary).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).doesNotContain("9876543210");
        perform(get("/api/v1/workers/{id}", help), fixtures.member(tenant, "AUDITOR"))
                .andExpect(jsonPath("$.phone").doesNotExist())
                .andExpect(jsonPath("$.phoneLast4").value("3210"));
        perform(get("/api/v1/workers"), owner).andExpect(status().isForbidden());
        perform(get("/api/v1/workers/{id}", help), owner).andExpect(jsonPath("$.phoneLast4").value("3210"));
        perform(get("/api/v1/workers/{id}", help), neighbour).andExpect(status().isNotFound());
        perform(get("/api/v1/workers/{id}", gardener), owner).andExpect(status().isNotFound());
        perform(get("/api/v1/me/workers"), owner)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].displayName").value("Sunita"))
                .andExpect(jsonPath("$.items[0].phone").doesNotExist());
        perform(get("/api/v1/me/workers"), neighbour).andExpect(jsonPath("$.items.length()").value(0));
    }

    // Review: the full number is read only through a reveal with a purpose, recorded as PHONE_REVEAL.
    @Test
    void theFullNumberIsReadOnlyThroughARecordedReveal() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID noPhone = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, null)
                .andReturn().getResponse().getContentAsString());
        String purpose = fixtures.json(Map.of("purpose", "Calling about a missed shift"));

        reveal(help, purpose, owner).andExpect(status().isForbidden());
        reveal(help, purpose, fixtures.member(tenant, "TREASURER")).andExpect(status().isForbidden());
        reveal(help, purpose, fixtures.member(tenant, "AUDITOR")).andExpect(status().isForbidden());
        reveal(help, "{}", secretary).andExpect(status().isBadRequest());
        reveal(noPhone, purpose, secretary).andExpect(status().isNotFound());
        reveal(UUID.randomUUID(), purpose, secretary).andExpect(status().isNotFound());
        reveal(help, purpose, fixtures.member(fixtures.society(), "SECRETARY")).andExpect(status().isNotFound());
        assertThat(fixtures.count(tenant, "access_log", "kind = 'PHONE_REVEAL'")).isZero();

        reveal(help, purpose, secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workerId").value(help.toString()))
                .andExpect(jsonPath("$.phoneNumber").value(PHONE));
        assertThat(fixtures.count(tenant, "access_log", "kind = 'PHONE_REVEAL' and subject_type = 'worker'"
                + " and subject_id = ? and actor_identity_id = ? and actor_membership_id = ?"
                + " and purpose = 'Calling about a missed shift'", help, secretary.userId(), secretary.membershipId()))
                .isEqualTo(1);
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
                .content(fixtures.json(Map.of("unitId", otherFlat))), secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerMembershipId").isEmpty())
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

        String passcode = passcode(secretary, help);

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

        assertThat(output.getAll()).doesNotContain("Sunita", "9876543210");
    }

    // Review: the outcome of every accepted entry id is kept, so a retry never becomes a second arrival.
    // Acceptance: attendance is derived from gate entries and exits.
    @Test
    void aRetryReturnsItsFirstAnswerAndTheNextArrivalIsANewEntry() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID device = UUID.randomUUID();
        String passcode = passcode(secretary, help);
        UUID entry = UUID.randomUUID();
        enter(guard, entry, device, passcode).andExpect(status().isOk());

        // Already inside: a second scan returns the open entry and creates nothing.
        UUID secondScan = UUID.randomUUID();
        enter(guard, secondScan, device, passcode).andExpect(jsonPath("$.entry.id").value(entry.toString()));
        // An entry id is bound to the passcode and tablet it was first used with.
        enter(guard, entry, device, "000000".equals(passcode) ? "000001" : "000000").andExpect(status().isConflict());
        enter(guard, entry, UUID.randomUUID(), passcode).andExpect(status().isConflict());
        // The exit closes the entry and its visit; repeating it changes nothing.
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/gate/worker-entries/{id}/exit", entry), guard)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.entry.exitedAt").isNotEmpty());
        }
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? and state = 'EXITED'", entry)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "worker_entry", "id = ? and exit_recorded_by = ?", entry, guard.userId())).isEqualTo(1);

        // A retry of either scan after the exit returns the closed entry, never a new arrival.
        for (UUID retried : List.of(entry, secondScan)) {
            enter(guard, retried, device, passcode)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.entry.id").value(entry.toString()))
                    .andExpect(jsonPath("$.entry.exitedAt").isNotEmpty());
        }
        assertThat(fixtures.count(tenant, "worker_entry", "worker_id = ?", help)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "worker_entry_request", "entry_id = ?", entry)).isEqualTo(2);
        assertThat(notices(tenant, owner)).hasSize(1);

        // The next day's arrival is a new entry; attendance is the list of entries and exits.
        UUID secondEntry = UUID.randomUUID();
        enter(guard, secondEntry, device, passcode).andExpect(jsonPath("$.entry.id").value(secondEntry.toString()));
        perform(get("/api/v1/workers/{id}/entries", help), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(secondEntry.toString()))
                .andExpect(jsonPath("$.items[0].exitedAt").isEmpty())
                .andExpect(jsonPath("$.items[1].exitedAt").isNotEmpty());
        assertThat(notices(tenant, owner)).hasSize(2);
    }

    @Test
    void aResidentCanAssignOnlyHouseholdHelpTheyEmploy() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID ownerUnit = unit(tenant, owner);
        UUID ownerOtherUnit = unit(tenant, owner);
        UUID neighbourUnit = unit(tenant, neighbour);
        UUID ownHelp = approvedHelp(owner, secretary, ownerUnit);
        UUID neighbourHelp = approvedHelp(neighbour, secretary, neighbourUnit);
        UUID societyStaff = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, null)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());

        perform(post("/api/v1/workers/{id}/assignments", societyStaff)
                        .content(fixtures.json(Map.of("unitId", ownerUnit))), owner)
                .andExpect(status().isNotFound());
        perform(post("/api/v1/workers/{id}/assignments", neighbourHelp)
                        .content(fixtures.json(Map.of("unitId", ownerUnit))), owner)
                .andExpect(status().isNotFound());
        assertThat(fixtures.count(tenant, "worker_assignment", "worker_id = ?", societyStaff)).isZero();
        assertThat(fixtures.count(tenant, "worker_assignment", "worker_id = ?", neighbourHelp)).isEqualTo(1);

        perform(post("/api/v1/workers/{id}/assignments", ownHelp)
                        .content(fixtures.json(Map.of("unitId", ownerOtherUnit))), owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workerId").value(ownHelp.toString()))
                .andExpect(jsonPath("$.unitId").value(ownerOtherUnit.toString()))
                .andExpect(jsonPath("$.employerMembershipId").value(owner.membershipId().toString()));
        assertThat(fixtures.count(tenant, "worker_assignment", "worker_id = ?", ownHelp)).isEqualTo(2);
    }

    @Test
    void workerEntriesUseCursorPaging() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        String code = passcode(secretary, help);
        UUID device = UUID.randomUUID();
        List<UUID> ids = new java.util.ArrayList<>();
        for (int index = 0; index < 3; index++) {
            UUID entry = UUID.randomUUID();
            ids.add(entry);
            enter(guard, entry, device, code).andExpect(status().isOk());
            perform(post("/api/v1/gate/worker-entries/{id}/exit", entry), guard).andExpect(status().isOk());
        }

        String firstBody = perform(get("/api/v1/workers/{id}/entries", help).param("limit", "2"), secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        var first = fixtures.read(firstBody);
        String cursor = first.get("nextCursor").asString();
        String secondBody = perform(get("/api/v1/workers/{id}/entries", help)
                        .param("limit", "2").param("cursor", cursor), secretary)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").isEmpty())
                .andReturn().getResponse().getContentAsString();
        var second = fixtures.read(secondBody);
        List<String> pageIds = new java.util.ArrayList<>();
        first.get("items").forEach(item -> pageIds.add(item.get("id").asString()));
        second.get("items").forEach(item -> pageIds.add(item.get("id").asString()));
        assertThat(pageIds).containsExactly(ids.get(2).toString(), ids.get(1).toString(), ids.get(0).toString())
                .doesNotHaveDuplicates();
        perform(get("/api/v1/workers/{id}/entries", help).param("cursor", "bad-cursor"), secretary)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
    }

    @Test
    void workerVisitsStayOutOfTabletSyncThroughExitAndExpiry(@Autowired GateOperations gate) throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID flat = unit(tenant, owner);
        String code = passcode(secretary, approvedHelp(owner, secretary, flat));
        UUID device = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        String visit = fixtures.read(enter(guard, first, device, code).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("visits").get(0).get("visitId").asString();
        assertEmptySync(guard);
        // A tablet cannot attach a CHECK_IN to an existing worker visit, even with the right unit.
        String routing = fixtures.read(perform(get("/api/v1/gate/units"), guard).andReturn().getResponse()
                .getContentAsString()).get("items").get(0).get("routingVersion").asString();
        CheckIn scan = new CheckIn(UUID.fromString(visit), flat, routing, guard.userId(), "Visitor",
                device + ":000000000001", System.currentTimeMillis() + ":000000000000", null, Category.DAILY_HELP, false);
        assertThat(fixtures.inTenant(tenant, () -> gate.push(tenant, guard.userId(),
                new Push(device, DEVICE_KEY, List.of(scan)))).rejected()).containsExactly(scan.operationId());
        perform(post("/api/v1/gate/visits/{id}/exit", visit), guard).andExpect(status().isNotFound());
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? AND state = 'ADMITTED'", first)).isOne();
        perform(post("/api/v1/gate/worker-entries/{id}/exit", first), guard).andExpect(status().isOk());
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? AND state = 'EXITED'", first)).isOne();
        assertEmptySync(guard);

        UUID missed = UUID.randomUUID();
        enter(guard, missed, device, code).andExpect(status().isOk());
        ageWorkerEntry(tenant, missed);
        // Pull itself runs expiry. It must still close attendance without emitting a standalone EXPIRED.
        assertEmptySync(guard);
        assertThat(fixtures.count(tenant, "worker_entry", "id = ? AND expired_at IS NOT NULL AND exited_at IS NULL",
                missed)).isOne();
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? AND state = 'EXPIRED'", missed)).isOne();
        assertThat(fixtures.count(tenant, "gate_operation", "true")).isZero();
        assertThat(notices(tenant, owner)).hasSize(2);
    }

    private void assertEmptySync(Member guard) throws Exception {
        perform(get("/api/v1/gate/sync"), guard).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    private void ageWorkerEntry(UUID tenant, UUID entry) {
        schemaOwner.update("UPDATE worker_entry SET arrived_at = arrived_at - interval '25 hours'"
                + " WHERE tenant_id = ? AND id = ?", tenant, entry);
        schemaOwner.update("UPDATE gate_visit SET arrived_at = arrived_at - interval '25 hours', decided_at = decided_at"
                + " - interval '25 hours' WHERE tenant_id = ? AND worker_entry_id = ?", tenant, entry);
    }

    // Review: a missed checkout must not swallow the next arrival, and is not recorded as an exit.
    @Test
    void anEntryWithNoRecordedExitExpiresAndTheNextArrivalIsRecorded() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID device = UUID.randomUUID();
        String passcode = passcode(secretary, help);
        UUID missed = UUID.randomUUID();
        enter(guard, missed, device, passcode).andExpect(status().isOk());
        ageWorkerEntry(tenant, missed);
        // A direct checkout after 24 hours runs expiry first and cannot fabricate an exit.
        perform(post("/api/v1/gate/worker-entries/{id}/exit", missed), guard)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        assertThat(fixtures.count(tenant, "worker_entry", "id = ? AND expired_at IS NOT NULL"
                + " AND exited_at IS NULL AND exit_recorded_by IS NULL", missed)).isOne();

        UUID next = UUID.randomUUID();
        enter(guard, next, device, passcode)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entry.id").value(next.toString()))
                .andExpect(jsonPath("$.visits.length()").value(1));

        assertThat(fixtures.count(tenant, "worker_entry", "id = ? and expired_at is not null and exited_at is null"
                + " and exit_recorded_by is null", missed)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? and state = 'EXPIRED'", missed)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "gate_visit", "worker_entry_id = ? and state = 'ADMITTED'", next)).isEqualTo(1);
        assertThat(notices(tenant, owner)).hasSize(2);
        // Attendance shows the difference, and an expired entry cannot be turned into an exit later.
        perform(get("/api/v1/workers/{id}/entries", help), secretary)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].expiredAt").isEmpty())
                .andExpect(jsonPath("$.items[1].id").value(missed.toString()))
                .andExpect(jsonPath("$.items[1].expiredAt").isNotEmpty())
                .andExpect(jsonPath("$.items[1].exitedAt").isEmpty());
        perform(post("/api/v1/gate/worker-entries/{id}/exit", missed), guard).andExpect(status().isConflict());
        assertSqlState("23514", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update worker_entry set exited_at = clock_timestamp(), exit_recorded_by = ? where id = ?",
                guard.userId(), missed)));
        // A retry of the missed scan still answers with the entry it created.
        enter(guard, missed, device, passcode).andExpect(jsonPath("$.entry.id").value(missed.toString()));
    }

    // Review: wrong passcodes are limited for the guard, the tablet and the society.
    @Test
    void wrongPasscodesAreLimitedForTheGuardTheTabletAndTheSociety() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        Member secondGuard = fixtures.member(tenant, "GUARD");
        Member thirdGuard = fixtures.member(tenant, "GUARD");
        UUID gardener = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, null)
                .andReturn().getResponse().getContentAsString());
        String passcode = passcode(secretary, gardener);
        String wrong = "000000".equals(passcode) ? "000001" : "000000";
        UUID tablet = UUID.randomUUID();
        UUID otherTablet = UUID.randomUUID();

        // A correct entry and its retries use up nothing.
        UUID entry = UUID.randomUUID();
        for (int attempt = 0; attempt < 8; attempt++) {
            enter(thirdGuard, entry, otherTablet, passcode).andExpect(status().isOk());
        }
        // The guard: five wrong passcodes, then refused even with the right one, on any tablet.
        for (int attempt = 0; attempt < 5; attempt++) {
            enter(guard, UUID.randomUUID(), tablet, wrong).andExpect(status().isNotFound());
        }
        enter(guard, UUID.randomUUID(), tablet, passcode)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SOC-429-RATE-LIMITED"))
                .andExpect(header().exists("Retry-After"));
        enter(guard, UUID.randomUUID(), UUID.randomUUID(), wrong).andExpect(status().isTooManyRequests());
        // The tablet: its sixth wrong passcode, from another guard, is its last.
        enter(secondGuard, UUID.randomUUID(), tablet, wrong).andExpect(status().isNotFound());
        enter(secondGuard, UUID.randomUUID(), tablet, wrong).andExpect(status().isTooManyRequests());
        // A known entry id cannot be used to test passcodes: a different passcode under it counts too.
        enter(secondGuard, entry, otherTablet, wrong).andExpect(status().isConflict());
        // The society: seven wrong passcodes in all, then nobody enters by passcode until the window ends.
        enter(secondGuard, UUID.randomUUID(), otherTablet, wrong).andExpect(status().isTooManyRequests());
        enter(thirdGuard, UUID.randomUUID(), UUID.randomUUID(), passcode).andExpect(status().isTooManyRequests());
        // Refused attempts reached no gate work.
        assertThat(fixtures.count(tenant, "worker_entry", "true")).isEqualTo(1);
        assertThat(fixtures.count(tenant, "worker_entry_request", "true")).isEqualTo(1);
    }

    // Review: an admission cannot slip past a deactivation that is under way.
    @Test
    void anEntryWaitsForADeactivationUnderWayAndIsThenRefused() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID gardener = id(add(secretary, UUID.randomUUID().toString(), "SOCIETY_STAFF", "Raju", null, null)
                .andReturn().getResponse().getContentAsString());
        String passcode = passcode(secretary, gardener);
        UUID device = UUID.randomUUID();
        // Registers the tablet first, so the entry below has nothing left to do before the worker check.
        UUID first = UUID.randomUUID();
        enter(guard, first, device, passcode).andExpect(status().isOk());
        perform(post("/api/v1/gate/worker-entries/{id}/exit", first), guard).andExpect(status().isOk());

        CompletableFuture<Integer> racing = transactions.execute(status -> {
            workers.deactivate(tenant, secretary.userId(), gardener);
            // The deactivation is not committed yet. An entry started now must wait for it.
            CompletableFuture<Integer> entry = CompletableFuture.supplyAsync(() -> entryStatus(guard, device, passcode));
            assertThatThrownBy(() -> entry.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            return entry;
        });

        assertThat(racing.get(20, TimeUnit.SECONDS)).isEqualTo(404);
        assertThat(fixtures.count(tenant, "worker_entry", "worker_id = ?", gardener)).isEqualTo(1);
    }

    private int entryStatus(Member guard, UUID device, String passcode) {
        try {
            return enter(guard, UUID.randomUUID(), device, passcode).andReturn().getResponse().getStatus();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void aNewPasscodeReplacesTheOldOneAndIsStoredOnlyAsAKeyedHash() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        Member guard = fixtures.member(tenant, "GUARD");
        UUID help = approvedHelp(owner, secretary, unit(tenant, owner));
        UUID device = UUID.randomUUID();
        perform(post("/api/v1/workers/{id}/passcode", help), owner).andExpect(status().isForbidden());
        String passcode = passcode(secretary, help);
        assertThat(passcode).matches("[0-9]{6}");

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
                where table_name in ('worker', 'worker_assignment', 'worker_credential', 'worker_entry',
                        'worker_entry_request')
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
        UUID deviceA = UUID.randomUUID();
        enter(guardA, entry, deviceA, passcode).andExpect(status().isOk());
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

        for (String table : List.of("worker", "worker_assignment", "worker_credential", "worker_entry",
                "worker_entry_request")) {
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.count(tenantB, "worker", "id = ?", help)).isZero();
        assertThat(fixtures.count(tenantB, "worker_entry", "true")).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update("""
                insert into worker_entry_request (tenant_id, request_id, entry_id, device_id, passcode_hash, recorded_by)
                values (?, ?, ?, ?, repeat('c', 64), ?)
                """, tenantA, UUID.randomUUID(), entry, deviceA, guardA.userId())));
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

    private ResultActions reveal(UUID worker, String body, Member member) throws Exception {
        return perform(post("/api/v1/workers/{id}/phone-reveal", worker).content(body), member);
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
