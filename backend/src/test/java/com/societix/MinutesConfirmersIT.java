package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.governance.domain.DocumentFolder;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.FolderVisibility;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.MinutesConfirmers;
import com.societix.governance.domain.SocietyDocument;
import com.societix.governance.internal.DocumentService;
import com.societix.governance.internal.MinutesService;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.jobs.BusinessCalendar;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-168 follow-up, decided 2026-12-26: the Secretary names who may confirm minutes, as a society
 * default and per minutes record, and only a named committee member confirms.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MinutesConfirmersIT {

    private static final String BODY = "1. The accounts were adopted.";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final TransactionTemplate ownerTransactions;
    private final TransactionTemplate transactions;
    private final MinutesService minutesService;
    private final DocumentService documents;
    private final StoredFiles files;
    private final BusinessCalendar calendar;

    @Autowired
    MinutesConfirmersIT(
            MockMvc mockMvc,
            com.societix.platform.society.internal.SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Flyway flyway,
            MinutesService minutesService,
            DocumentService documents,
            StoredFiles files,
            BusinessCalendar calendar) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        // The migration owner, to exercise V64's triggers below the runtime role's grants.
        this.owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.ownerTransactions = new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource()));
        this.transactions = new TransactionTemplate(transactionManager);
        this.minutesService = minutesService;
        this.documents = documents;
        this.files = files;
        this.calendar = calendar;
    }

    /** A minuted meeting, the later meeting that confirms its minutes, and the minutes' id. */
    private record Minuted(UUID meeting, UUID later, UUID minutes) {}

    // Naming confirmers: a society default, replayed when repeated; only a named committee member confirms.
    @Test
    void theSecretaryNamesWhoConfirmsAndOnlyANamedCommitteeMemberConfirms() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member committeeMember = fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER");
        Member auditor = fixtures.member(tenant, "AUDITOR");
        fixtures.member(tenant, "OWNER");

        perform(get("/api/v1/minutes-confirmers"), auditor).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.membershipIds").isEmpty());
        Minuted minuted = circulated(tenant, secretary);
        perform(get("/api/v1/meetings/{id}/minutes", minuted.meeting()), treasurer)
                .andExpect(jsonPath("$.confirmers.source").value("SECRETARY"))
                .andExpect(jsonPath("$.confirmers.own.version").value(0));
        // With no one named, the Secretary alone confirms, as before.
        confirm(treasurer, minuted, 2).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SOC-403-GOVERNANCE"));

        for (Member notSecretary : List.of(treasurer, committeeMember, auditor)) {
            nameDefault(notSecretary, 0, treasurer).andExpect(status().isForbidden());
        }
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.membershipIds[0]").value(treasurer.membershipId().toString()))
                .andExpect(jsonPath("$.namedBy").value(secretary.membershipId().toString()));
        // The same members again change nothing, so a retried request answers the list it made.
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        nameDefault(secretary, 0, committeeMember).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        perform(get("/api/v1/meetings/{id}/minutes", minuted.meeting()), auditor)
                .andExpect(jsonPath("$.confirmers.source").value("SOCIETY"))
                .andExpect(jsonPath("$.confirmers.membershipIds[0]").value(treasurer.membershipId().toString()));

        // Members who are not named are refused, the Secretary among them.
        confirm(secretary, minuted, 2).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("You are not named to confirm these minutes"));
        confirm(committeeMember, minuted, 2).andExpect(status().isForbidden());
        confirm(auditor, minuted, 2).andExpect(status().isForbidden());
        assertThat(stateOf(tenant, minuted)).isEqualTo("CIRCULATED");

        confirm(treasurer, minuted, 2).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(treasurer.membershipId().toString()));
        assertThat(fixtures.count(tenant, "governance_minutes_confirmers", "true")).isOne();
        assertThat(fixtures.count(tenant, "audit_log", "action = 'MINUTES_CONFIRMERS_NAMED' "
                + "and resource_type = 'governance_minutes_confirmers' and actor_membership_id = ?",
                secretary.membershipId())).isOne();
    }

    // A record's own list replaces the default while it is a draft; the Secretary confirms when named.
    @Test
    void aListForOneMinutesReplacesTheDefaultAndTheSecretaryConfirmsWhenNamed() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member committeeMember = fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER");
        Member resident = fixtures.member(tenant, "OWNER");
        Member auditor = fixtures.member(tenant, "AUDITOR");
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk());
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));
        Minuted minuted = new Minuted(meeting, later, null);
        revise(secretary, meeting, 0).andExpect(status().isCreated());

        // Only approved committee members of this society, each once, can be named.
        nameFor(secretary, meeting, 0, resident).andExpect(status().isBadRequest());
        nameFor(secretary, meeting, 0, auditor).andExpect(status().isBadRequest());
        nameFor(secretary, meeting, 0, secretary, secretary).andExpect(status().isBadRequest());
        nameForIds(secretary, meeting, 0, List.of(UUID.randomUUID())).andExpect(status().isBadRequest());
        List<UUID> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooMany.add(UUID.randomUUID());
        }
        nameForIds(secretary, meeting, 0, tooMany).andExpect(status().isBadRequest());
        nameFor(treasurer, meeting, 0, treasurer).andExpect(status().isForbidden());

        nameFor(secretary, meeting, 0, secretary, committeeMember).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.confirmers.source").value("MINUTES"))
                .andExpect(jsonPath("$.confirmers.membershipIds.length()").value(2))
                .andExpect(jsonPath("$.confirmers.own.version").value(1));
        nameFor(secretary, meeting, 0, committeeMember).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        // Circulated minutes keep their list until a new revision reopens the draft.
        circulate(secretary, meeting, 1).andExpect(status().isOk());
        nameFor(secretary, meeting, 1, treasurer).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"));
        confirm(treasurer, minuted, 2).andExpect(status().isForbidden());

        // An empty list returns the record to the society's default; then the Secretary names themself.
        revise(secretary, meeting, 2).andExpect(status().isCreated());
        nameFor(secretary, meeting, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmers.source").value("SOCIETY"))
                .andExpect(jsonPath("$.confirmers.own.version").value(2));
        nameFor(secretary, meeting, 2, secretary).andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmers.source").value("MINUTES"));
        circulate(secretary, meeting, 3).andExpect(status().isOk());
        confirm(committeeMember, minuted, 4).andExpect(status().isForbidden());
        confirm(secretary, minuted, 4).andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(secretary.membershipId().toString()));
        assertThat(fixtures.count(tenant, "audit_log", "action = 'MINUTES_CONFIRMERS_NAMED' "
                + "and resource_type = 'governance_minutes'")).isEqualTo(3);
    }

    // A named member must hold a committee role when confirming, not only when named.
    @Test
    void aNamedMemberWhoLeftTheCommitteeCannotConfirm() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member committeeMember = fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER");
        nameDefault(secretary, 0, committeeMember).andExpect(status().isOk());
        Minuted minuted = circulated(tenant, secretary);
        ownerTransactions.executeWithoutResult(status -> owner.update("""
                update society_membership set roles = '["OWNER"]'::jsonb, authorization_version = authorization_version + 1
                where id = ?""", committeeMember.membershipId()));

        assertThatThrownBy(() -> minutesService.confirm(tenant, committeeMember.userId(), minuted.meeting(), 2,
                minuted.later()))
                .isInstanceOf(GovernanceException.class).hasMessageContaining("no longer hold a committee role");
        confirm(secretary, minuted, 2).andExpect(status().isForbidden());
        // A member who is no longer on the committee cannot be named again either.
        nameDefault(secretary, 1, secretary, committeeMember).andExpect(status().isBadRequest());
        nameDefault(secretary, 1, secretary).andExpect(status().isOk());
        confirm(secretary, minuted, 2).andExpect(status().isOk());
    }

    // Confirmed minutes take no new list, lists are append-only, and the database keeps every rule.
    @Test
    void changesAfterConfirmationAreRefusedAndTheDatabaseKeepsTheRules() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member resident = fixtures.member(tenant, "OWNER");
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));
        revise(secretary, meeting, 0).andExpect(status().isCreated());
        nameFor(secretary, meeting, 0, treasurer).andExpect(status().isOk());
        circulate(secretary, meeting, 1).andExpect(status().isOk());
        Minuted minuted = new Minuted(meeting, later, minutesId(tenant, meeting));
        confirm(treasurer, minuted, 2).andExpect(status().isOk());

        nameFor(secretary, meeting, 1, secretary).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Confirmed minutes cannot change"));
        // The society default still changes; it no longer reaches confirmed minutes.
        nameDefault(secretary, 0, secretary).andExpect(status().isOk());
        perform(get("/api/v1/meetings/{id}/minutes", meeting), treasurer)
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(treasurer.membershipId().toString()));

        assertThat(jdbcTemplate.queryForObject("select has_table_privilege('societix_app', "
                + "'governance_minutes_confirmers', 'DELETE')", Boolean.class)).isFalse();
        assertThat(jdbcTemplate.queryForObject("select relrowsecurity and relforcerowsecurity from pg_class "
                + "where oid = 'governance_minutes_confirmers'::regclass", Boolean.class)).isTrue();
        for (String sql : List.of("update governance_minutes_confirmers set membership_ids = '{}'",
                "delete from governance_minutes_confirmers")) {
            assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(sql)))
                    .as(sql).isInstanceOf(DataAccessException.class).hasStackTraceContaining("permission denied");
        }

        UUID open = meeting(tenant, secretary, "EGM", "Open", Duration.ofDays(-5));
        revise(secretary, open, 0).andExpect(status().isCreated());
        UUID openMinutes = minutesId(tenant, open);
        UUID circulatedMeeting = meeting(tenant, secretary, "EGM", "Circulated", Duration.ofDays(-4));
        revise(secretary, circulatedMeeting, 0).andExpect(status().isCreated());
        circulate(secretary, circulatedMeeting, 1).andExpect(status().isOk());
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("update governance_minutes_confirmers set membership_ids = '{}'", "cannot be changed or removed");
        refused.put("delete from governance_minutes_confirmers", "cannot be changed or removed");
        refused.put(insert(tenant, minuted.minutes(), 2, secretary.membershipId(), secretary), "confirmed minutes cannot change");
        refused.put(insert(tenant, minutesId(tenant, circulatedMeeting), 1, secretary.membershipId(), secretary),
                "named while the minutes are a draft");
        refused.put(insert(tenant, openMinutes, 2, secretary.membershipId(), secretary), "must follow the newest list");
        refused.put(insert(tenant, null, 3, secretary.membershipId(), secretary), "must follow the newest list");
        refused.put(insert(tenant, openMinutes, 1, resident.membershipId(), secretary), "approved committee members");
        refused.put("insert into governance_minutes_confirmers (tenant_id, id, minutes_id, version, membership_ids, "
                + "named_by) values ('" + tenant + "', gen_random_uuid(), '" + openMinutes + "', 1, array['"
                + treasurer.membershipId() + "', '" + treasurer.membershipId() + "']::uuid[], '"
                + secretary.membershipId() + "')", "names each member once");
        for (var entry : refused.entrySet()) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(entry.getKey())))
                    .as(entry.getKey()).hasStackTraceContaining(entry.getValue());
        }

        // A confirmation written straight to the table, with a valid PDF document, is still refused unless
        // the minutes allow the member who confirms.
        nameFor(secretary, open, 0, treasurer).andExpect(status().isOk());
        circulate(secretary, open, 1).andExpect(status().isOk());
        assertThatThrownBy(() -> confirmDirectly(tenant, secretary, openMinutes, later, secretary.membershipId()))
                .hasStackTraceContaining("confirmed by a committee member named to confirm them");
        UUID unnamed = meeting(tenant, secretary, "EGM", "Unnamed", Duration.ofDays(-3));
        revise(secretary, unnamed, 0).andExpect(status().isCreated());
        circulate(secretary, unnamed, 1).andExpect(status().isOk());
        nameDefault(secretary, 1).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        assertThatThrownBy(() -> confirmDirectly(tenant, secretary, minutesId(tenant, unnamed), later,
                treasurer.membershipId()))
                .hasStackTraceContaining("with no one named, minutes are confirmed by the Secretary");
        assertThat(stateOf(tenant, new Minuted(open, later, null))).isEqualTo("CIRCULATED");
        assertThat(stateOf(tenant, new Minuted(unnamed, later, null))).isEqualTo("CIRCULATED");
    }

    // Tenant isolation: one society's confirmers are invisible to another and name only its own members.
    @Test
    void anotherSocietyCannotSeeOrChangeTheConfirmers() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, "OWNER", "SECRETARY");
        Member treasurerA = fixtures.member(tenantA, "OWNER", "TREASURER");
        Member secretaryB = fixtures.member(tenantB, "OWNER", "SECRETARY");
        nameDefault(secretaryA, 0, treasurerA).andExpect(status().isOk());
        UUID meetingA = meeting(tenantA, secretaryA, "AGM", "AGM of A", Duration.ofDays(-10));
        revise(secretaryA, meetingA, 0).andExpect(status().isCreated());
        nameFor(secretaryA, meetingA, 0, secretaryA).andExpect(status().isOk());

        perform(get("/api/v1/minutes-confirmers"), secretaryB).andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.membershipIds").isEmpty());
        nameDefault(secretaryB, 0, treasurerA).andExpect(status().isBadRequest());
        nameFor(secretaryB, meetingA, 1, secretaryB).andExpect(status().isNotFound());

        assertThat(fixtures.count(tenantA, "governance_minutes_confirmers", "true")).isEqualTo(2);
        assertThat(fixtures.count(tenantB, "governance_minutes_confirmers", "tenant_id = ?", tenantA)).isZero();
        assertThat(fixtures.count(null, "governance_minutes_confirmers", "true")).isZero();
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                        "insert into governance_minutes_confirmers (tenant_id, id, minutes_id, version, membership_ids, "
                                + "named_by) values (?, ?, null, 2, '{}', ?)",
                        tenantA, UUID.randomUUID(), secretaryA.membershipId())))
                .isInstanceOf(DataAccessException.class);
        // B's own default cannot name A's member even below the service: the trigger looks only in B.
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(insert(tenantB, null, 1,
                        treasurerA.membershipId(), secretaryB))))
                .isInstanceOf(DataAccessException.class);
    }

    // A change of the society's confirmers and a confirmation never interleave: the confirmation waits for
    // the change and then reads it.
    @Test
    void aConfirmationWaitsForAChangeOfConfirmersAndReadsIt() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk());
        Minuted minuted = circulated(tenant, secretary);

        CompletableFuture<?> confirmation = transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            // The change that removes the treasurer holds the society's confirmers lock until it commits.
            jdbcTemplate.update(insert(tenant, null, 2, secretary.membershipId(), secretary));
            CompletableFuture<?> confirming = CompletableFuture.runAsync(() -> minutesService.confirm(tenant,
                    treasurer.userId(), minuted.meeting(), 2, minuted.later()));
            awaitAdvisoryWaiter();
            assertThat(confirming).isNotDone();
            return confirming;
        });

        assertThatThrownBy(() -> confirmation.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(GovernanceException.class).hasMessage("You are not named to confirm these minutes");
        assertThat(stateOf(tenant, minuted)).isEqualTo("CIRCULATED");
        confirm(secretary, minuted, 2).andExpect(status().isOk());
    }

    // The same for a confirmation written straight to the table: V64's trigger takes the society's
    // confirmers lock shared before it reads the default, so it waits for the uncommitted change that drops
    // the treasurer, reads it and refuses the treasurer; the member the change named then confirms.
    @Test
    void aDirectConfirmationWaitsForAnUncommittedChangeOfTheDefaultAndReadsIt() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk());
        Minuted minuted = circulated(tenant, secretary);

        CompletableFuture<?> confirmation = transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            jdbcTemplate.update(insert(tenant, null, 2, secretary.membershipId(), secretary));
            CompletableFuture<?> confirming = CompletableFuture.runAsync(() -> confirmDirectly(tenant, secretary,
                    minuted.minutes(), minuted.later(), treasurer.membershipId()));
            awaitAdvisoryWaiter();
            assertThat(confirming).as("the direct confirmation waits for the change").isNotDone();
            return confirming;
        });

        assertThatThrownBy(() -> confirmation.get(30, TimeUnit.SECONDS))
                .hasStackTraceContaining("confirmed by a committee member named to confirm them");
        assertThat(stateOf(tenant, minuted)).isEqualTo("CIRCULATED");
        confirmDirectly(tenant, secretary, minuted.minutes(), minuted.later(), secretary.membershipId());
        perform(get("/api/v1/meetings/{id}/minutes", minuted.meeting()), secretary)
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(secretary.membershipId().toString()));
    }

    // The other order: a direct confirmation that has not committed holds the lock shared, so a change of
    // the default waits for it; the confirmation stands under the list it read, and the change follows.
    @Test
    void aChangeOfTheDefaultWaitsForAnUncommittedDirectConfirmation() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        nameDefault(secretary, 0, treasurer).andExpect(status().isOk());
        Minuted minuted = circulated(tenant, secretary);

        CompletableFuture<MinutesConfirmers> change = transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            writeConfirmation(tenant, secretary, minuted.minutes(), minuted.later(), treasurer.membershipId());
            CompletableFuture<MinutesConfirmers> changing = CompletableFuture.supplyAsync(() -> minutesService
                    .nameSocietyConfirmers(tenant, secretary.userId(), 1, List.of(secretary.membershipId())));
            awaitAdvisoryWaiter();
            assertThat(changing).as("the change waits for the direct confirmation").isNotDone();
            return changing;
        });

        assertThat(change.get(30, TimeUnit.SECONDS).version()).isEqualTo(2);
        perform(get("/api/v1/meetings/{id}/minutes", minuted.meeting()), secretary)
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.confirmation.confirmedBy").value(treasurer.membershipId().toString()));
        perform(get("/api/v1/minutes-confirmers"), secretary)
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.membershipIds[0]").value(secretary.membershipId().toString()));
    }

    private void awaitAdvisoryWaiter() {
        Instant deadline = Instant.now().plusSeconds(20);
        while (owner.queryForObject("select count(*) from pg_locks where locktype = 'advisory' and not granted",
                Long.class) == 0) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("The confirmation never waited for the confirmers lock");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(exception);
            }
        }
    }

    /**
     * Records a confirmation straight in the table, as the runtime role, with a real MINUTES document of a
     * PDF, so that only V64's confirmer rule can refuse it, in a transaction of its own: a refusal rolls it
     * all back.
     */
    private void confirmDirectly(UUID tenant, Member secretary, UUID minutesId, UUID later, UUID confirmedBy) {
        transactions.executeWithoutResult(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            writeConfirmation(tenant, secretary, minutesId, later, confirmedBy);
        });
    }

    /** As {@link #confirmDirectly}, in the caller's transaction, whose tenant is already set. */
    private void writeConfirmation(UUID tenant, Member secretary, UUID minutesId, UUID later, UUID confirmedBy) {
        StoredFiles.Stored stored = files.store(tenant, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, pdf(),
                secretary.membershipId());
        DocumentFolder folder = documents.createFolder(tenant, secretary.userId(), "Direct " + UUID.randomUUID(),
                FolderVisibility.COMMITTEE);
        SocietyDocument document = documents.create(tenant, secretary.userId(), folder.id(), DocumentKind.MINUTES,
                "Direct", stored.fileId(), calendar.today(tenant), null);
        jdbcTemplate.update("""
                update governance_minutes set status = 'CONFIRMED', confirmed_revision = current_revision,
                    confirming_meeting_id = ?, confirmed_by = ?, confirmed_at = clock_timestamp(), text_sha256 = ?,
                    document_id = ?, document_version_id = ?, pdf_file_id = ?, pdf_sha256 = ?
                where id = ?""", later, confirmedBy, sha256(BODY), document.id(),
                document.version(1).orElseThrow().id(), stored.fileId(), stored.sha256(), minutesId);
    }

    private static byte[] pdf() {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(out);
            return out.toByteArray();
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String insert(UUID tenant, UUID minutesId, long version, UUID named, Member namedBy) {
        return "insert into governance_minutes_confirmers (tenant_id, id, minutes_id, version, membership_ids, named_by) "
                + "values ('" + tenant + "', gen_random_uuid(), " + (minutesId == null ? "null" : "'" + minutesId + "'")
                + ", " + version + ", array['" + named + "']::uuid[], '" + namedBy.membershipId() + "')";
    }

    /** Draft minutes of a meeting ten days ago, circulated (version 2), with a meeting yesterday to confirm them. */
    private Minuted circulated(UUID tenant, Member secretary) throws Exception {
        UUID meeting = meeting(tenant, secretary, "AGM", "AGM", Duration.ofDays(-10));
        UUID later = meeting(tenant, secretary, "EGM", "EGM", Duration.ofDays(-1));
        revise(secretary, meeting, 0).andExpect(status().isCreated());
        circulate(secretary, meeting, 1).andExpect(status().isOk());
        return new Minuted(meeting, later, minutesId(tenant, meeting));
    }

    private UUID minutesId(UUID tenant, UUID meeting) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select id from governance_minutes where meeting_id = ?", UUID.class, meeting));
    }

    private String stateOf(UUID tenant, Minuted minuted) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select status from governance_minutes where meeting_id = ?", String.class, minuted.meeting()));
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

    private ResultActions revise(Member member, UUID meeting, long expectedVersion) throws Exception {
        return perform(post("/api/v1/meetings/{id}/minutes/revisions", meeting).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion, "bodyMarkdown", BODY))), member);
    }

    private ResultActions circulate(Member member, UUID meeting, long expectedVersion) throws Exception {
        return perform(post("/api/v1/meetings/{id}/minutes/circulate", meeting).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion))), member);
    }

    private ResultActions confirm(Member member, Minuted minuted, long expectedVersion) throws Exception {
        return perform(post("/api/v1/meetings/{id}/minutes/confirm", minuted.meeting()).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion,
                        "confirmingMeetingId", minuted.later().toString()))), member);
    }

    private ResultActions nameDefault(Member member, long expectedVersion, Member... named) throws Exception {
        return perform(put("/api/v1/minutes-confirmers").contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion, "membershipIds", ids(named)))), member);
    }

    private ResultActions nameFor(Member member, UUID meeting, long expectedVersion, Member... named) throws Exception {
        return nameForIds(member, meeting, expectedVersion, ids(named));
    }

    private ResultActions nameForIds(Member member, UUID meeting, long expectedVersion, List<UUID> named)
            throws Exception {
        return perform(put("/api/v1/meetings/{id}/minutes/confirmers", meeting).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", expectedVersion,
                        "membershipIds", named.stream().map(UUID::toString).toList()))), member);
    }

    private static List<UUID> ids(Member... members) {
        return java.util.Arrays.stream(members).map(Member::membershipId).toList();
    }

    private static String key() {
        return "minutes-confirmers-" + UUID.randomUUID();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }
}
