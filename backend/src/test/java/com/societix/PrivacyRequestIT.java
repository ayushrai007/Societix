package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-143 privacy requests, erasure and the replay of deletion records after a restore. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PrivacyRequestIT {

    private static final String MINE = "/api/v1/me/privacy/requests";
    private static final String ALL = "/api/v1/privacy/requests";
    private static final String ONE = ALL + "/{id}";
    private static final String DECISION = ONE + "/decision";
    private static final String RECORDS = "/api/v1/platform/privacy/deletion-records";
    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final String SECRETARY = "SECRETARY";
    private static final String OWNER = "OWNER";
    private static final String ERASURE = "ERASURE";
    private static final String KIND = "kind";
    private static final String DETAILS = "details";
    private static final String STATUS = "$.status";
    private static final String ITEMS = "$.items.length()";
    private static final String VERSION = "expectedVersion";
    private static final String DECIDE = "decision";
    private static final String OUTCOME = "outcome";
    private static final String ERASED_NAME = "Erased member";
    private static final String NAME_OF = "select display_name from society_membership where id = ?";
    private static final String RECORD_TABLE = "deletion_record";
    private static final String ANY = "true";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    /** The schema owner, to put erased data back the way a restore from an older backup would. */
    private final JdbcTemplate schemaOwner;
    private final DueWorkJob erasureJob;

    @Autowired
    PrivacyRequestIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                     JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway,
                     List<DueWorkJob> jobs) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.erasureJob = jobs.stream().filter(job -> job.jobKey().equals("privacy.erasures")).findFirst().orElseThrow();
    }

    // Acceptance: POST /api/v1/me/privacy/requests and GET /api/v1/privacy/requests (grievance officer)
    // work with due dates. Mandatory idempotency for the create.
    @Test
    void aMemberRaisesRequestsAndTheSecretarySeesThemWithTheirDueDates() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = named(fixtures.member(tenant, OWNER), "Asha Rao");
        Member tenantMember = fixtures.member(tenant, "TENANT");
        LocalDate today = LocalDate.now(ZONE);
        String key = UUID.randomUUID().toString();
        Map<String, Object> access = Map.of(KIND, "ACCESS", DETAILS, "Please send what you hold about me");

        UUID request = id(send(post(MINE), owner, key, access)
                .andExpect(status().isCreated())
                .andExpect(jsonPath(STATUS).value("OPEN"))
                .andExpect(jsonPath("$.dueOn").value(today.plusDays(7).toString()))
                .andExpect(jsonPath("$.overdue").value(false)));
        send(post(MINE), owner, key, access)
                .andExpect(header().string("Idempotent-Replayed", ANY))
                .andExpect(jsonPath("$.id").value(request.toString()));
        send(post(MINE), owner, newKey(), Map.of(KIND, "GRIEVANCE", DETAILS, "My phone number was shown to a vendor"))
                .andExpect(jsonPath("$.dueOn").value(today.plusDays(30).toString()));
        send(post(MINE), tenantMember, newKey(), Map.of(KIND, "NOMINATION")).andExpect(status().isCreated());
        assertThat(fixtures.count(tenant, "data_rights_request", ANY)).isEqualTo(3);

        // A member sees their own requests only.
        perform(get(MINE), owner).andExpect(jsonPath(ITEMS).value(2));
        perform(get(MINE + "/{id}", request), tenantMember).andExpect(status().isNotFound());
        perform(get(ALL), owner).andExpect(status().isForbidden());

        // The Secretary sees all of them, the one due first at the top; the Auditor may read.
        perform(get(ALL), secretary)
                .andExpect(jsonPath(ITEMS).value(3))
                .andExpect(jsonPath("$.items[0].id").value(request.toString()))
                .andExpect(jsonPath("$.items[0].memberName").value("Asha Rao"));
        perform(get(ALL + "?kind=GRIEVANCE&status=OPEN"), fixtures.member(tenant, "AUDITOR"))
                .andExpect(jsonPath(ITEMS).value(1));
        perform(get(ALL + "?limit=2"), secretary).andExpect(jsonPath("$.nextCursor").isNotEmpty());
        // A request that has passed its due date unanswered is shown as overdue.
        UUID late = UUID.randomUUID();
        schemaOwner.update("insert into data_rights_request (tenant_id, id, membership_id, kind, due_on)"
                + " values (?, ?, ?, 'ACCESS', ?)", tenant, late, owner.membershipId(), today.minusDays(1));
        perform(get(ONE, late), secretary).andExpect(jsonPath("$.overdue").value(true));
    }

    @Test
    void theSecretaryAnswersARequestOnceAgainstItsVersion() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = fixtures.member(tenant, OWNER);
        UUID request = id(send(post(MINE), owner, newKey(), Map.of(KIND, "CORRECTION", DETAILS, "My name is misspelt")));

        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "COMPLETE")).andExpect(status().isBadRequest());
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isBadRequest());
        decide(fixtures.member(tenant, "AUDITOR"), request, Map.of(VERSION, 0, DECIDE, "REJECT", OUTCOME, "No"))
                .andExpect(status().isForbidden());
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "COMPLETE", OUTCOME, "Name corrected to Asha Rao"))
                .andExpect(jsonPath(STATUS).value("COMPLETED"))
                .andExpect(jsonPath("$.handledBy").value(secretary.membershipId().toString()))
                .andExpect(jsonPath("$.handledAt").isNotEmpty())
                .andExpect(jsonPath("$.version").value(1));
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "REJECT", OUTCOME, "Late"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        decide(secretary, request, Map.of(VERSION, 1, DECIDE, "REJECT", OUTCOME, "Again")).andExpect(status().isConflict());
        perform(get(MINE + "/{id}", request), owner).andExpect(jsonPath("$.outcome").value("Name corrected to Asha Rao"));
        // An answered request is final in the database too.
        assertSqlState("23514", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update data_rights_request set outcome = 'Changed', version = version + 1 where id = ?", request)));
    }

    // Acceptance: the grievance contact is published in-app.
    @Test
    void everyMemberCanSeeWhoAnswersPrivacyRequestsAndByWhen() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = named(fixtures.member(tenant, SECRETARY), "Meera Iyer");
        Member guard = fixtures.member(tenant, "GUARD");

        perform(get("/api/v1/privacy/grievance-contact"), guard)
                .andExpect(jsonPath("$.officerRole").value(SECRETARY))
                .andExpect(jsonPath("$.officers[0]").value("Meera Iyer"))
                .andExpect(jsonPath("$.contact").isEmpty())
                .andExpect(jsonPath("$.answerWithinDays.ACCESS").value(7))
                .andExpect(jsonPath("$.answerWithinDays.CORRECTION").value(7))
                .andExpect(jsonPath("$.answerWithinDays.ERASURE").value(30));
        perform(put("/api/v1/society/settings/privacy.grievance_contact").content(fixtures.json(
                Map.of("value", "Society office, 10am to 6pm, office@example.org", VERSION, 0))), secretary)
                .andExpect(status().isOk());
        perform(get("/api/v1/privacy/grievance-contact"), guard)
                .andExpect(jsonPath("$.contact").value("Society office, 10am to 6pm, office@example.org"));
    }

    // Acceptance: an erasure tombstones personal fields, removes files, keeps statutory accounting
    // records, and writes a deletion record. Decided: only after approval, and only after the member left.
    @Test
    void anApprovedErasureRemovesAFormerMembersPersonalDataAndKeepsTheSocietysRecords() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = named(fixtures.member(tenant, OWNER), "Asha Rao");
        UUID file = file(owner, "TICKET_PHOTO");
        UUID societyFile = file(owner, "DOCUMENT");
        UUID ticket = id(send(post("/api/v1/tickets"), owner, newKey(), Map.of("title", "Tap leaking", "description",
                "Kitchen tap", "category", "MAINTENANCE")));
        int accounts = fixtures.count(tenant, "ledger_account", ANY);
        UUID request = id(send(post(MINE), owner, newKey(), Map.of(KIND, ERASURE)));
        send(post(MINE), owner, newKey(), Map.of(KIND, ERASURE)).andExpect(status().isConflict());

        // Still a member: the society needs the data, so approval is refused and nothing is erased.
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isConflict());
        leave(owner);
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(jsonPath(STATUS).value("APPROVED"));
        assertThat(nameOf(owner)).isEqualTo("Asha Rao");

        erasureJob.runDueWork();
        perform(get(ONE, request), secretary)
                .andExpect(jsonPath(STATUS).value("COMPLETED"))
                .andExpect(jsonPath("$.memberName").value(ERASED_NAME))
                .andExpect(jsonPath("$.outcome").value("Personal data erased, including the login account"));
        Map<String, Object> member = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap(
                "select m.display_name, m.email_cipher, i.firebase_uid, i.phone_number_cipher from society_membership m"
                        + " join identity_account i on i.id = m.identity_id where m.id = ?", owner.membershipId()));
        assertThat(member).containsEntry("display_name", ERASED_NAME).containsEntry("email_cipher", null)
                .containsEntry("firebase_uid", "erased:" + owner.userId());
        assertThat((byte[]) member.get("phone_number_cipher")).containsExactly(0);
        // The member's own file is due for deletion now; the society's document is not.
        assertThat(fixtures.count(tenant, "stored_file", "id = ? and delete_after <= clock_timestamp()", file)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "stored_file", "id = ? and delete_after is null", societyFile)).isEqualTo(1);
        // The society's records stay: the books, and the ticket, which now points at a member with no name.
        assertThat(fixtures.count(tenant, "ledger_account", ANY)).isEqualTo(accounts);
        assertThat(fixtures.count(tenant, "ticket", "id = ? and raised_by_membership_id = ?", ticket,
                owner.membershipId())).isEqualTo(1);
        assertThat(fixtures.count(tenant, RECORD_TABLE, "membership_id = ? and identity_erased", owner.membershipId()))
                .isEqualTo(1);
        assertThat(fixtures.count(tenant, "audit_log", "action = 'DATA_DELETED' and resource_id = ?",
                owner.membershipId())).isEqualTo(1);

        // A second run finds nothing to do.
        erasureJob.runDueWork();
        assertThat(fixtures.count(tenant, RECORD_TABLE, ANY)).isEqualTo(1);
    }

    @Test
    void theLoginAccountIsKeptWhileThePersonBelongsToAnotherSociety() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        UUID elsewhere = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = named(fixtures.member(tenant, OWNER), "Asha Rao");
        fixtures.inTenant(elsewhere, () -> jdbcTemplate.update("insert into society_membership (id, tenant_id,"
                + " identity_id, membership_type, status, roles, authorization_version)"
                + " values (?, ?, ?, 'RESIDENT', 'APPROVED', '[\"OWNER\"]'::jsonb, 1)", UUID.randomUUID(), elsewhere,
                owner.userId()));
        UUID request = id(send(post(MINE), owner, newKey(), Map.of(KIND, ERASURE)));
        leave(owner);
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isOk());

        erasureJob.runDueWork();
        assertThat(nameOf(owner)).isEqualTo(ERASED_NAME);
        assertThat(jdbcTemplate.queryForObject("select firebase_uid from identity_account where id = ?", String.class,
                owner.userId())).isEqualTo(owner.firebaseUid());
        assertThat(fixtures.count(tenant, RECORD_TABLE, "not identity_erased")).isEqualTo(1);
    }

    @Test
    void anErasureApprovedBeforeThePersonCameBackIsNotCarriedOut() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = named(fixtures.member(tenant, OWNER), "Asha Rao");
        UUID request = id(send(post(MINE), owner, newKey(), Map.of(KIND, ERASURE)));
        leave(owner);
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isOk());
        fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update society_membership set status = 'APPROVED' where id = ?", owner.membershipId()));

        erasureJob.runDueWork();
        perform(get(ONE, request), secretary).andExpect(jsonPath(STATUS).value("REJECTED"));
        assertThat(nameOf(owner)).isEqualTo("Asha Rao");
        assertThat(fixtures.count(tenant, RECORD_TABLE, ANY)).isZero();
    }

    // Acceptance: a restore drill re-applies deletion records before the system goes live.
    @Test
    void deletionRecordsAreExportedAndAppliedAgainAfterARestore() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member owner = named(fixtures.member(tenant, OWNER), "Asha Rao");
        UUID request = id(send(post(MINE), owner, newKey(), Map.of(KIND, ERASURE)));
        leave(owner);
        decide(secretary, request, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isOk());
        erasureJob.runDueWork();

        // The operator copies the records out of the database. They hold ids and times, no personal data.
        mockMvc.perform(get(RECORDS).with(fixtures.as(secretary))).andExpect(status().isForbidden());
        JsonNode exported = null;
        for (JsonNode candidate : json(mockMvc.perform(get(RECORDS + "?limit=500").with(operator()))
                .andExpect(status().isOk())).get("items")) {
            if (candidate.get("membershipId").asString().equals(owner.membershipId().toString())) {
                exported = candidate;
            }
        }
        assertThat(exported).isNotNull();
        assertThat(exported.propertyNames()).containsExactlyInAnyOrder("seq", "tenantId", "id", "requestId",
                "membershipId", "identityId", "identityErased", "erasedAt");

        // A restore from a backup taken before the erasure brings the personal data back and loses the record.
        schemaOwner.update("delete from deletion_record where tenant_id = ?", tenant);
        schemaOwner.update("update society_membership set display_name = 'Asha Rao', email_cipher = ? where id = ?",
                new byte[] {7}, owner.membershipId());
        schemaOwner.update("update identity_account set firebase_uid = ?, phone_number_cipher = ? where id = ?",
                owner.firebaseUid(), new byte[] {1}, owner.userId());

        mockMvc.perform(post(RECORDS + "/replay").contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(replayable(exported))).with(operator()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1));
        assertThat(nameOf(owner)).isEqualTo(ERASED_NAME);
        assertThat(jdbcTemplate.queryForObject("select firebase_uid from identity_account where id = ?", String.class,
                owner.userId())).isEqualTo("erased:" + owner.userId());
        assertThat(fixtures.count(tenant, RECORD_TABLE, "id = ?", UUID.fromString(exported.get("id").asString())))
                .isEqualTo(1);
        // Replaying again changes nothing, and a record for a membership the backup never had is skipped.
        mockMvc.perform(post(RECORDS + "/replay").contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(replayable(exported))).with(operator()))
                .andExpect(jsonPath("$.applied").value(0))
                .andExpect(jsonPath("$.alreadyRecorded").value(1));
        mockMvc.perform(post(RECORDS + "/replay").contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(Map.of("records", List.of(Map.of("tenantId", tenant, "id",
                                UUID.randomUUID(), "requestId", UUID.randomUUID(), "membershipId", UUID.randomUUID(),
                                "identityId", UUID.randomUUID(), "identityErased", false, "erasedAt",
                                "2026-12-01T00:00:00Z"))))).with(operator()))
                .andExpect(jsonPath("$.membershipNotFound").value(1));
        mockMvc.perform(post(RECORDS + "/replay").contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(replayable(exported))).with(fixtures.as(secretary)))
                .andExpect(status().isForbidden());
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's requests or records.
    @Test
    void anotherSocietyCannotReadOrWritePrivacyRequests() throws Exception {
        UUID tenantA = fixtures.society(ZONE.getId());
        UUID tenantB = fixtures.society(ZONE.getId());
        Member secretaryA = fixtures.member(tenantA, SECRETARY);
        Member secretaryB = fixtures.member(tenantB, SECRETARY);
        Member ownerA = fixtures.member(tenantA, OWNER);
        UUID requestA = id(send(post(MINE), ownerA, newKey(), Map.of(KIND, ERASURE)));
        leave(ownerA);
        decide(secretaryA, requestA, Map.of(VERSION, 0, DECIDE, "APPROVE")).andExpect(status().isOk());
        erasureJob.runDueWork();

        perform(get(ALL), secretaryB).andExpect(jsonPath(ITEMS).value(0));
        perform(get(ONE, requestA), secretaryB).andExpect(status().isNotFound());
        decide(secretaryB, requestA, Map.of(VERSION, 1, DECIDE, "REJECT", OUTCOME, "Not ours"))
                .andExpect(status().isNotFound());
        for (String table : List.of("data_rights_request", RECORD_TABLE)) {
            assertThat(fixtures.count(tenantA, table, ANY)).as(table).isEqualTo(1);
            assertThat(fixtures.count(tenantB, table, ANY)).as(table).isZero();
            assertThat(fixtures.count(null, table, ANY)).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, ANY)).as(table).isZero();
        }
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into data_rights_request (tenant_id, id, membership_id, kind, due_on)"
                        + " values (?, ?, ?, 'ACCESS', current_date)", tenantA, UUID.randomUUID(), ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantA, () -> jdbcTemplate.update(
                "delete from deletion_record where membership_id = ?", ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantA, () -> jdbcTemplate.update(
                "update deletion_record set identity_erased = false where membership_id = ?", ownerA.membershipId())));
    }

    private static Map<String, Object> replayable(JsonNode exported) {
        return Map.of("records", List.of(Map.of("tenantId", exported.get("tenantId").asString(), "id",
                exported.get("id").asString(), "requestId", exported.get("requestId").asString(), "membershipId",
                exported.get("membershipId").asString(), "identityId", exported.get("identityId").asString(),
                "identityErased", exported.get("identityErased").asBoolean(), "erasedAt",
                exported.get("erasedAt").asString())));
    }

    /** A signed-in platform operator with an active platform-admin account. */
    private RequestPostProcessor operator() {
        UUID admin = UUID.randomUUID();
        jdbcTemplate.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                admin, "operator-" + admin, new byte[] {1});
        jdbcTemplate.update("insert into platform_admin_account (identity_id, status, authorization_version)"
                + " values (?, 'ACTIVE', 1)", admin);
        return jwt().jwt(token -> token.subject("operator-" + admin).claim("userId", admin.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of("PLATFORM_ADMIN")))
                .authorities(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"));
    }

    private Member named(Member member, String name) {
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update(
                "update society_membership set display_name = ?, email_cipher = ? where id = ?", name, new byte[] {7},
                member.membershipId()));
        return member;
    }

    /** The member leaves the society: the membership is no longer in use. */
    private void leave(Member member) {
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update(
                "update society_membership set status = 'SUSPENDED' where id = ?", member.membershipId()));
    }

    private String nameOf(Member member) {
        return fixtures.inTenant(member.tenant(), () -> jdbcTemplate.queryForObject(NAME_OF, String.class,
                member.membershipId()));
    }

    private UUID file(Member member, String purpose) {
        UUID file = UUID.randomUUID();
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update("insert into stored_file (tenant_id, id, purpose,"
                + " declared_type, size_bytes, retention_class, object_key, created_by) values (?, ?, ?, 'image/jpeg', 1,"
                + " 'PERMANENT', ?, ?)", member.tenant(), file, purpose, UUID.randomUUID(), member.membershipId()));
        return file;
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private ResultActions decide(Member member, UUID request, Map<String, Object> answer) throws Exception {
        return perform(post(DECISION, request).content(fixtures.json(answer)), member);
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
