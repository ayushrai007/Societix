package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.MinutesRevision;
import com.societix.governance.internal.MinutesService;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-168 minutes as versioned records: revisions, circulation, confirmation and its PDF. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MinutesIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final TransactionTemplate ownerTransactions;
    private final MinutesService minutesService;

    @Autowired
    MinutesIT(
            MockMvc mockMvc,
            com.societix.platform.society.internal.SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Flyway flyway,
            MinutesService minutesService) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        // The migration owner, to exercise V57's triggers below the runtime role's grants.
        this.owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.ownerTransactions = new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource()));
        this.minutesService = minutesService;
    }

    // Acceptance: minutes are stored per meeting with revisions; confirmation at a later meeting freezes
    // the text and stores a PDF in the document repository.
    @Test
    void revisionsAreKeptCirculatedAsANoticeAndConfirmedAtALaterMeetingWithAFrozenPdf() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member resident = fixtures.member(tenant, "OWNER");
        fixtures.member(tenant, "TENANT");
        UUID earlier = meeting(tenant, secretary, "AGM", "AGM 2025", Duration.ofDays(-400));
        UUID agm = meeting(tenant, secretary, "AGM", "AGM 2026", Duration.ofDays(-30));
        UUID egm = meeting(tenant, secretary, "EGM", "Lift repairs", Duration.ofDays(-2));
        UUID upcoming = meeting(tenant, secretary, "EGM", "Water tank", Duration.ofDays(30));

        perform(get("/api/v1/meetings/{id}/minutes", agm), secretary).andExpect(status().isNotFound());
        // Minutes are written only once the meeting has started.
        revise(secretary, upcoming, 0, "Too early", key()).andExpect(status().isConflict());

        String first = "1. The accounts were adopted.\n2. The auditor was appointed.";
        JsonNode created = read(revise(secretary, agm, 0, first, key())
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/meetings/" + agm + "/minutes/revisions/1"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.current.revision").value(1))
                .andExpect(jsonPath("$.current.source").value("HUMAN"))
                .andExpect(jsonPath("$.current.createdBy").value(secretary.membershipId().toString())));
        assertThat(created.get("circulation").isNull()).isTrue();
        revise(secretary, agm, 0, "A stale edit", key())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        String second = first + "\n3. The maintenance charge was kept.";
        revise(secretary, agm, 1, second, key()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.current.revision").value(2));

        // Every revision stays readable, newest first.
        JsonNode page = read(perform(get("/api/v1/meetings/{id}/minutes/revisions?limit=1", agm), secretary));
        assertThat(page.get("items").get(0).get("revision").asLong()).isEqualTo(2);
        JsonNode rest = read(perform(get("/api/v1/meetings/{id}/minutes/revisions?limit=1&cursor="
                + page.get("nextCursor").asString(), agm), secretary));
        assertThat(rest.get("items").get(0).get("bodyMarkdown").asString()).isEqualTo(first);
        assertThat(rest.get("nextCursor").isNull()).isTrue();
        perform(get("/api/v1/meetings/{id}/minutes/revisions/1", agm), secretary)
                .andExpect(jsonPath("$.bodyMarkdown").value(first));
        perform(get("/api/v1/meetings/{id}/minutes/revisions/9", agm), secretary).andExpect(status().isNotFound());

        // Draft minutes cannot be confirmed; circulating publishes a MINUTES notice to a frozen audience.
        confirm(secretary, agm, 2, egm, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"));
        circulate(secretary, agm, 1, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        JsonNode circulated = read(circulate(secretary, agm, 2, key())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CIRCULATED"))
                .andExpect(jsonPath("$.version").value(3))
                .andExpect(jsonPath("$.circulation.revision").value(2))
                .andExpect(jsonPath("$.circulation.count").value(1)));
        UUID notice = UUID.fromString(circulated.get("circulation").get("noticeId").asString());
        Map<String, Object> noticeRow = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap(
                "select kind, audience, status, body_markdown, recipient_count, title from governance_notice where id = ?",
                notice));
        assertThat(noticeRow).containsEntry("kind", "MINUTES").containsEntry("audience", "ALL_RESIDENTS")
                .containsEntry("status", "PUBLISHED").containsEntry("body_markdown", second)
                .containsEntry("recipient_count", 3);
        assertThat(noticeRow.get("title").toString()).isEqualTo("Minutes of the Annual General Meeting: AGM 2026");
        assertThat(fixtures.count(tenant, "governance_notice_delivery", "notice_id = ?", notice)).isEqualTo(3);
        perform(get("/api/v1/me/notices/{id}", notice), resident).andExpect(status().isOk());
        circulate(secretary, agm, 3, key()).andExpect(status().isConflict());

        // Confirmation needs a later meeting that has been held.
        confirm(secretary, agm, 3, earlier, key()).andExpect(status().isBadRequest());
        confirm(secretary, agm, 3, agm, key()).andExpect(status().isBadRequest());
        confirm(secretary, agm, 3, upcoming, key()).andExpect(status().isConflict());
        confirm(secretary, agm, 3, UUID.randomUUID(), key()).andExpect(status().isBadRequest());
        confirm(secretary, agm, 2, egm, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        // A revision after circulation reopens the draft; circulating again corrects the first notice and
        // reaches its frozen recipients only, not a member who joined since.
        fixtures.member(tenant, "OWNER");
        String third = second + "\n4. Correction: the auditor is M/s Rao & Co.";
        revise(secretary, agm, 3, third, key()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.circulation.noticeId").value(notice.toString()));
        JsonNode recirculated = read(circulate(secretary, agm, 4, key()).andExpect(status().isOk())
                .andExpect(jsonPath("$.circulation.count").value(2))
                .andExpect(jsonPath("$.circulation.revision").value(3)));
        UUID correction = UUID.fromString(recirculated.get("circulation").get("noticeId").asString());
        assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select corrects_notice_id from governance_notice where id = ?", UUID.class, correction)))
                .isEqualTo(notice);
        assertThat(fixtures.count(tenant, "governance_notice_delivery", "notice_id = ?", correction)).isEqualTo(3);

        JsonNode confirmed = read(confirm(secretary, agm, 5, egm, key())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.version").value(6))
                .andExpect(jsonPath("$.confirmation.revision").value(3))
                .andExpect(jsonPath("$.confirmation.confirmingMeetingId").value(egm.toString()))
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(secretary.membershipId().toString())));
        JsonNode confirmation = confirmed.get("confirmation");
        assertThat(confirmation.get("textSha256").asString()).isEqualTo(sha256(third.getBytes(StandardCharsets.UTF_8)));

        // The PDF is version 1 of a MINUTES document in the members' Minutes folder, and its hash is kept.
        String documentId = confirmation.get("documentId").asString();
        JsonNode document = read(perform(get("/api/v1/documents/{id}", documentId), resident).andExpect(status().isOk()));
        assertThat(document.get("kind").asString()).isEqualTo("MINUTES");
        assertThat(document.get("versions").get(0).get("id").asString())
                .isEqualTo(confirmation.get("documentVersionId").asString());
        assertThat(document.get("versions").get(0).get("fileId").asString())
                .isEqualTo(confirmation.get("pdfFileId").asString());
        JsonNode folder = read(perform(get("/api/v1/document-folders/{id}", document.get("folderId").asString()),
                secretary));
        assertThat(folder.get("name").asString()).isEqualTo("Minutes");
        assertThat(folder.get("visibility").asString()).isEqualTo("ALL_MEMBERS");
        assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select sha256 from stored_file where id = ?::uuid and purpose = 'DOCUMENT' "
                        + "and owner_record_type = 'society_document_version' and owner_record_id = ?::uuid",
                String.class, confirmation.get("pdfFileId").asString(), confirmation.get("documentVersionId").asString())))
                .isEqualTo(confirmation.get("pdfSha256").asString());
        JsonNode grant = read(perform(get("/api/v1/documents/{id}/download", documentId), resident)
                .andExpect(status().isOk()));
        byte[] pdf = mockMvc.perform(get(URI.create(grant.get("url").asString())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(sha256(pdf)).isEqualTo(confirmation.get("pdfSha256").asString());
        try (PDDocument parsed = Loader.loadPDF(pdf)) {
            String text = new PDFTextStripper().getText(parsed);
            assertThat(text).contains("Minutes of the Annual General Meeting: AGM 2026",
                    "Confirmed at the Extraordinary General Meeting: Lift repairs", "1. The accounts were adopted.",
                    "4. Correction: the auditor is M/s Rao & Co.", confirmation.get("textSha256").asString());
        }
        assertThat(fixtures.count(tenant, "outbox", "event_type = 'governance.document.published'")).isOne();

        // Confirmed minutes are frozen.
        revise(secretary, agm, 6, "Rewritten", key()).andExpect(status().isConflict());
        circulate(secretary, agm, 6, key()).andExpect(status().isConflict());
        confirm(secretary, agm, 6, egm, key()).andExpect(status().isConflict());
        assertThatThrownBy(() -> minutesService.draftFromAi(tenant, secretary.userId(), agm, "AI text", null))
                .isInstanceOf(GovernanceException.class);
        assertThat(fixtures.count(tenant, "governance_minutes_revision", "true")).isEqualTo(3);
        assertThat(fixtures.count(tenant, "audit_log",
                "action = 'MINUTES_CIRCULATED' and resource_type = 'governance_minutes'")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "audit_log",
                "action = 'MINUTES_CONFIRMED' and resource_id = ?::uuid", confirmed.get("id").asString())).isOne();
    }

    // Review of #93: the confirmed PDF never differs from the approved text. Text the PDF cannot show is
    // refused at confirmation, naming where it is, and nothing is frozen or stored; text it can show comes
    // back out of the stored PDF unchanged.
    @Test
    void confirmationRefusesTextThePdfCannotShowAndTheStoredPdfKeepsTheApprovedTextExactly() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member resident = fixtures.member(tenant, "OWNER");
        UUID agm = meeting(tenant, secretary, "AGM", "AGM 2026", Duration.ofDays(-10));
        UUID egm = meeting(tenant, secretary, "EGM", "Lift repairs", Duration.ofDays(-1));

        // Marathi: "The meeting approved the annual report. Shri Kshitij Deshmukh was appointed treasurer."
        String marathi = "1. The accounts were adopted.\n\n"
                + "सभेने वार्षिक अहवाल मंजूर केला. श्री. क्षितिज देशमुख यांची खजिनदार म्हणून नियुक्ती झाली.";
        revise(secretary, agm, 0, marathi, key()).andExpect(status().isCreated());
        circulate(secretary, agm, 1, key()).andExpect(status().isOk());
        String detail = read(confirm(secretary, agm, 2, egm, key())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-GOVERNANCE"))).get("detail").asString();
        assertThat(detail).contains("not confirmed", "In revision 1: Devanagari script at line 3, column 1 (स U+0938",
                "Indian scripts among them, are not supported in the PDF yet");
        perform(get("/api/v1/meetings/{id}/minutes", agm), secretary)
                .andExpect(jsonPath("$.status").value("CIRCULATED"))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.confirmation").isEmpty());
        assertThat(fixtures.count(tenant, "society_document", "kind = 'MINUTES'")).isZero();
        assertThat(fixtures.count(tenant, "stored_file", "purpose = 'DOCUMENT'")).isZero();
        assertThat(fixtures.count(tenant, "audit_log", "action = 'MINUTES_CONFIRMED'")).isZero();
        assertThat(fixtures.count(tenant, "outbox", "event_type = 'governance.document.published'")).isZero();

        // A meeting's own title is printed too, so it is checked the same way.
        UUID named = meeting(tenant, secretary, "EGM", "वार्षिक सभा", Duration.ofDays(-5));
        revise(secretary, named, 0, "The minutes.", key()).andExpect(status().isCreated());
        circulate(secretary, named, 1, key()).andExpect(status().isOk());
        confirm(secretary, named, 2, egm, key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString(
                        "In the meeting title: Devanagari script at line 1, column 1")));

        // A revision in English with the rupee sign and accented names is confirmed and kept exactly.
        String english = """
                1. The members adopted the audited accounts for 2025–26 and fixed the maintenance charge at \
                ₹ 3,250 a month, with a sinking-fund levy of ₹12,000 per flat.
                2. Zoë D’Souza, Renée Fernandes, José Álvarez, Śrī Āśā Ṭhākur and Łukasz Nowak were elected \
                to the committee — “unopposed”.""";
        revise(secretary, agm, 2, english, key()).andExpect(status().isCreated());
        circulate(secretary, agm, 3, key()).andExpect(status().isOk());
        JsonNode confirmation = read(confirm(secretary, agm, 4, egm, key()).andExpect(status().isOk()))
                .get("confirmation");
        JsonNode grant = read(perform(get("/api/v1/documents/{id}/download", confirmation.get("documentId").asString()),
                resident).andExpect(status().isOk()));
        byte[] pdf = mockMvc.perform(get(URI.create(grant.get("url").asString())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(sha256(pdf)).isEqualTo(confirmation.get("pdfSha256").asString());
        try (PDDocument parsed = Loader.loadPDF(pdf)) {
            String text = new PDFTextStripper().getText(parsed).replaceAll("\\s+", " ");
            assertThat(text).contains(english.replaceAll("\\s+", " "));
            assertThat(text).doesNotContain("?");
        }
    }

    // Acceptance: an AI draft from SOC-183 lands as a DRAFT revision that a person edits and approves.
    @Test
    void anAiDraftLandsOnlyAsADraftAndAPersonSavesItBeforeCirculation() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID meeting = meeting(tenant, secretary, "EGM", "Parking rules", Duration.ofDays(-5));

        MinutesService.View drafted = minutesService.draftFromAi(tenant, secretary.userId(), meeting,
                "  Draft: the parking rules were approved.  ", "From the meeting notes");
        assertThat(drafted.minutes().status().name()).isEqualTo("DRAFT");
        assertThat(drafted.current().source()).isEqualTo(MinutesRevision.Source.AI_DRAFT);
        assertThat(drafted.current().bodyMarkdown()).isEqualTo("Draft: the parking rules were approved.");
        perform(get("/api/v1/meetings/{id}/minutes", meeting), secretary)
                .andExpect(jsonPath("$.current.source").value("AI_DRAFT"))
                .andExpect(jsonPath("$.current.note").value("From the meeting notes"));

        // The AI text cannot be circulated as it is.
        circulate(secretary, meeting, 1, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("AI draft")));
        // A second AI draft is another draft revision; a person then saves the text as their own.
        minutesService.draftFromAi(tenant, secretary.userId(), meeting, "Draft two", null);
        revise(secretary, meeting, 2, "The parking rules were approved, with visitor slots.", key())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.current.source").value("HUMAN"))
                .andExpect(jsonPath("$.current.revision").value(3));
        circulate(secretary, meeting, 3, key()).andExpect(status().isOk());

        // Once circulated, an AI draft is refused, so it can never reopen or replace circulated text.
        assertThatThrownBy(() -> minutesService.draftFromAi(tenant, secretary.userId(), meeting, "Late AI", null))
                .isInstanceOf(GovernanceException.class).hasMessageContaining("draft minutes");
        assertThat(fixtures.count(tenant, "governance_minutes_revision", "source = 'AI_DRAFT'")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "governance_minutes", "status = 'CIRCULATED'")).isOne();

        // An AI draft for a meeting with no minutes yet creates them as a draft.
        UUID other = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-3));
        assertThat(minutesService.draftFromAi(tenant, secretary.userId(), other, "AI only", null).minutes().version())
                .isEqualTo(1);
    }

    @Test
    void onlyTheSecretaryWritesAndTheCommitteeAndAuditorRead() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));
        revise(secretary, meeting, 0, "Minutes", key()).andExpect(status().isCreated());

        for (String role : List.of("TREASURER", "COMMITTEE_MEMBER", "AUDITOR")) {
            Member reader = fixtures.member(tenant, role);
            perform(get("/api/v1/meetings/{id}/minutes", meeting), reader).andExpect(status().isOk());
            perform(get("/api/v1/meetings/{id}/minutes/revisions", meeting), reader).andExpect(status().isOk());
            revise(reader, meeting, 1, "Mine", key()).andExpect(status().isForbidden());
            circulate(reader, meeting, 1, key()).andExpect(status().isForbidden());
            confirm(reader, meeting, 1, later, key()).andExpect(status().isForbidden());
        }
        for (Member outsider : List.of(fixtures.member(tenant, "OWNER"), fixtures.member(tenant, "TENANT"),
                fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD"),
                fixtures.memberOfType(tenant, "STAFF", "FACILITY_MANAGER"))) {
            perform(get("/api/v1/meetings/{id}/minutes", meeting), outsider).andExpect(status().isForbidden());
            perform(get("/api/v1/meetings/{id}/minutes/revisions/1", meeting), outsider)
                    .andExpect(status().isForbidden());
            revise(outsider, meeting, 1, "Mine", key()).andExpect(status().isForbidden());
        }
        assertThat(fixtures.count(tenant, "governance_minutes_revision", "true")).isOne();
    }

    @Test
    void anotherSocietyCannotSeeOrChangeTheMinutes() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, "OWNER", "SECRETARY");
        Member secretaryB = fixtures.member(tenantB, "OWNER", "SECRETARY");
        UUID meetingA = meeting(tenantA, secretaryA, "AGM", "AGM of A", Duration.ofDays(-10));
        UUID laterA = meeting(tenantA, secretaryA, "EGM", "EGM of A", Duration.ofDays(-1));
        UUID meetingB = meeting(tenantB, secretaryB, "AGM", "AGM of B", Duration.ofDays(-10));
        revise(secretaryA, meetingA, 0, "Minutes of A", key()).andExpect(status().isCreated());
        circulate(secretaryA, meetingA, 1, key()).andExpect(status().isOk());

        perform(get("/api/v1/meetings/{id}/minutes", meetingA), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/meetings/{id}/minutes/revisions", meetingA), secretaryB).andExpect(status().isNotFound());
        revise(secretaryB, meetingA, 2, "Into A", key()).andExpect(status().isNotFound());
        circulate(secretaryB, meetingA, 2, key()).andExpect(status().isNotFound());
        confirm(secretaryB, meetingA, 2, laterA, key()).andExpect(status().isNotFound());
        // A's meeting cannot confirm B's minutes.
        revise(secretaryB, meetingB, 0, "Minutes of B", key()).andExpect(status().isCreated());
        circulate(secretaryB, meetingB, 1, key()).andExpect(status().isOk());
        confirm(secretaryB, meetingB, 2, laterA, key()).andExpect(status().isBadRequest());

        assertThat(fixtures.count(tenantA, "governance_minutes", "status = 'CIRCULATED'")).isOne();
        assertThat(fixtures.count(tenantA, "governance_minutes_revision", "true")).isOne();
        for (String table : List.of("governance_minutes", "governance_minutes_revision")) {
            assertThat(fixtures.count(tenantB, table, "tenant_id = ?", tenantA)).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table + " with no society bound").isZero();
        }
        UUID minutesA = fixtures.inTenant(tenantA, () -> jdbcTemplate.queryForObject(
                "select id from governance_minutes where meeting_id = ?", UUID.class, meetingA));
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                        "insert into governance_minutes_revision (tenant_id, id, minutes_id, revision_number, body_markdown, "
                                + "source, created_by) values (?, ?, ?, 2, 'x', 'HUMAN', ?)",
                        tenantA, UUID.randomUUID(), minutesA, secretaryA.membershipId())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                        "insert into governance_minutes (tenant_id, id, meeting_id, created_by) values (?, ?, ?, ?)",
                        tenantA, UUID.randomUUID(), laterA, secretaryA.membershipId())))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void repeatedCommandsWithTheSameKeyAreReplayedNotRepeated() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));

        String reviseKey = key();
        revise(secretary, meeting, 0, "Minutes", reviseKey).andExpect(status().isCreated());
        revise(secretary, meeting, 0, "Minutes", reviseKey)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", "/api/v1/meetings/" + meeting + "/minutes/revisions/1"));
        revise(secretary, meeting, 0, "Other minutes", reviseKey)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(fixtures.count(tenant, "governance_minutes_revision", "true")).isOne();

        String circulateKey = key();
        circulate(secretary, meeting, 1, circulateKey).andExpect(status().isOk());
        circulate(secretary, meeting, 1, circulateKey)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.status").value("CIRCULATED"));
        assertThat(fixtures.count(tenant, "governance_notice", "kind = 'MINUTES'")).isOne();

        String confirmKey = key();
        String pdfSha = read(confirm(secretary, meeting, 2, later, confirmKey).andExpect(status().isOk()))
                .get("confirmation").get("pdfSha256").asString();
        confirm(secretary, meeting, 2, later, confirmKey)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.confirmation.pdfSha256").value(pdfSha));
        assertThat(fixtures.count(tenant, "society_document", "kind = 'MINUTES'")).isOne();
        assertThat(fixtures.count(tenant, "society_document_folder", "true")).isOne();
        assertThat(fixtures.count(tenant, "stored_file", "purpose = 'DOCUMENT'")).isOne();
        assertThat(fixtures.count(tenant, "audit_log", "action = 'MINUTES_CONFIRMED'")).isOne();
    }

    // Revisions are append-only and the database keeps the state machine, whoever writes.
    @Test
    void theDatabaseKeepsMinutesAppendOnlyAndTheirStatesInOrder() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));
        revise(secretary, meeting, 0, "Minutes", key()).andExpect(status().isCreated());
        UUID minutes = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from governance_minutes where meeting_id = ?", UUID.class, meeting));

        for (String table : List.of("governance_minutes", "governance_minutes_revision")) {
            assertThat(jdbcTemplate.queryForObject(
                    "select has_table_privilege('societix_app', ?, 'DELETE')", Boolean.class, table)).as(table).isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "select relrowsecurity and relforcerowsecurity from pg_class where oid = ?::regclass",
                    Boolean.class, table)).as(table).isTrue();
        }
        for (String sql : List.of(
                "update governance_minutes_revision set body_markdown = 'Changed'",
                "delete from governance_minutes_revision",
                "delete from governance_minutes",
                "update governance_minutes set meeting_id = '" + later + "'")) {
            assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(sql)))
                    .as(sql).isInstanceOf(DataAccessException.class).hasStackTraceContaining("permission denied");
        }

        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("update governance_minutes_revision set body_markdown = 'Changed'", "cannot be changed or removed");
        refused.put("delete from governance_minutes_revision", "cannot be changed or removed");
        refused.put("truncate governance_minutes cascade", "cannot be changed or removed");
        refused.put("delete from governance_minutes", "cannot be changed or removed");
        refused.put("insert into governance_minutes_revision (tenant_id, id, minutes_id, revision_number, body_markdown, "
                + "source, created_by) values ('" + tenant + "', gen_random_uuid(), '" + minutes + "', 5, 'x', 'HUMAN', '"
                + secretary.membershipId() + "')", "must follow the newest revision");
        refused.put("update governance_minutes set current_revision = 0 where id = '" + minutes + "'",
                "current revision of minutes is their newest");
        refused.put("update governance_minutes set meeting_id = '" + later + "' where id = '" + minutes + "'",
                "keep their meeting");
        refused.put("update governance_minutes set status = 'CONFIRMED', confirmed_at = now() where id = '" + minutes
                + "'", "only circulated minutes can be confirmed");
        refused.put("insert into governance_minutes (tenant_id, id, meeting_id, created_by, status) values ('" + tenant
                + "', gen_random_uuid(), '" + later + "', '" + secretary.membershipId() + "', 'DRAFT')",
                "need at least one revision");
        refused.put("insert into governance_minutes (tenant_id, id, meeting_id, created_by, version) values ('" + tenant
                + "', gen_random_uuid(), '" + later + "', '" + secretary.membershipId() + "', 4)",
                "start as an empty draft");
        for (var entry : refused.entrySet()) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(entry.getKey())))
                    .as(entry.getKey()).hasStackTraceContaining(entry.getValue());
        }

        // The database itself refuses to circulate an AI draft: a revision written straight to the table
        // reopens the draft, and recording its circulation is refused, so both roll back.
        circulate(secretary, meeting, 1, key()).andExpect(status().isOk());
        assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> {
                    owner.update("insert into governance_minutes_revision (tenant_id, id, minutes_id, revision_number, "
                            + "body_markdown, source, created_by) values (?, gen_random_uuid(), ?, 2, 'AI text', "
                            + "'AI_DRAFT', ?)", tenant, minutes, secretary.membershipId());
                    owner.update("""
                            update governance_minutes set status = 'CIRCULATED', circulated_revision = 2,
                                circulated_at = now(), circulation_count = circulation_count + 1
                            where id = ?""", minutes);
                }))
                .hasStackTraceContaining("AI draft must be saved by a person");
        assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(
                        "update governance_minutes set circulated_at = now() where id = '" + minutes + "'")))
                .hasStackTraceContaining("circulated minutes change only");
        assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(
                        "update governance_minutes set status = 'DRAFT' where id = '" + minutes + "'")))
                .hasStackTraceContaining("return to draft only with a new revision");
        confirm(secretary, meeting, 2, later, key()).andExpect(status().isOk());

        Map<String, String> frozen = new LinkedHashMap<>();
        frozen.put("update governance_minutes set pdf_sha256 = repeat('0', 64) where id = '" + minutes + "'",
                "confirmed minutes cannot change");
        frozen.put("insert into governance_minutes_revision (tenant_id, id, minutes_id, revision_number, body_markdown, "
                + "source, created_by) values ('" + tenant + "', gen_random_uuid(), '" + minutes + "', 2, 'x', 'HUMAN', '"
                + secretary.membershipId() + "')", "confirmed minutes take no new revision");
        for (var entry : frozen.entrySet()) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(entry.getKey())))
                    .as(entry.getKey()).hasStackTraceContaining(entry.getValue());
        }
        assertThat(owner.queryForObject("select count(*) from governance_minutes_revision where minutes_id = ?",
                Long.class, minutes)).isOne();
        assertThat(owner.queryForObject("select status from governance_minutes where id = ?", String.class, minutes))
                .isEqualTo("CONFIRMED");
    }

    private UUID meeting(UUID tenant, Member scheduledBy, String type, String title, Duration fromNow) {
        UUID id = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("""
                insert into governance_meeting (id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                    required_notice_days, scheduled_by, idempotency_key)
                values (?, ?, ?, ?, 'Accounts and elections', 'Clubhouse', ?, 14, ?, ?)
                """, id, tenant, type, title, Timestamp.from(Instant.now().plus(fromNow)), scheduledBy.membershipId(),
                "meeting-" + id));
        return id;
    }

    private ResultActions revise(Member member, UUID meeting, long expectedVersion, String body, String key)
            throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("expectedVersion", expectedVersion);
        request.put("bodyMarkdown", body);
        return perform(post("/api/v1/meetings/{id}/minutes/revisions", meeting).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(request)), member);
    }

    private ResultActions circulate(Member member, UUID meeting, long expectedVersion, String key) throws Exception {
        return perform(post("/api/v1/meetings/{id}/minutes/circulate", meeting).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion))), member);
    }

    private ResultActions confirm(Member member, UUID meeting, long expectedVersion, UUID confirmingMeeting, String key)
            throws Exception {
        return perform(post("/api/v1/meetings/{id}/minutes/confirm", meeting).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion,
                        "confirmingMeetingId", confirmingMeeting.toString()))), member);
    }

    private static String key() {
        return "minutes-" + UUID.randomUUID();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }
}
