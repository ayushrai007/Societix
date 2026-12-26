package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.internal.PayoutService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-164 acceptance coverage for the committee handover, against real PostgreSQL.
 *
 * <ol>
 *   <li>An outgoing committee can generate a handover pack:
 *       {@link #outgoingCommitteeGeneratesDurableVersionedHandoverPack()}.</li>
 *   <li>It includes contracts, signatories, and open tickets:
 *       {@link #handoverPackIncludesContractsSignatoriesAndOpenTickets()}.</li>
 *   <li>Access transfers to the incoming committee:
 *       {@link #accessTransfersToIncomingCommittee()} and, for atomicity,
 *       {@link #failedTransferChangesNothing()}.</li>
 * </ol>
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CommitteeHandoverIT {

    private static final String[] GOVERNANCE_TABLES = {
        "committee_term", "committee_term_seat", "committee_handover", "committee_handover_signatory_plan",
        "committee_handover_pack", "committee_access_change", "committee_handover_acknowledgement"
    };

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final PayoutService payouts;
    private final PostgreSQLContainer postgres;
    private final OutboxEventProcessor processor;

    @Autowired
    CommitteeHandoverIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            PayoutService payouts,
            PostgreSQLContainer postgres,
            OutboxEventProcessor processor) {
        this.processor = processor;
        this.mockMvc = mockMvc;
        this.postgres = postgres;
        this.jdbcTemplate = jdbcTemplate;
        this.payouts = payouts;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    /** Acceptance criterion 1: an outgoing committee can generate a handover pack. */
    @Test
    void outgoingCommitteeGeneratesDurableVersionedHandoverPack() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();

        JsonNode first = json(perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.committeeMember())
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/committee-handovers/" + handover + "/packs/1"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.generatedByMembershipId").value(scenario.committeeMember().membershipId().toString()))
                .andExpect(jsonPath("$.content.schema").value("societix.committee-handover-pack/v1")));
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.treasurer())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(2));

        JsonNode page = json(perform(get("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isOk()));
        assertThat(page.get("nextCursor").isNull()).isTrue();
        JsonNode versions = page.get("items");
        assertThat(versions).hasSize(2);
        assertThat(versions.get(0).get("version").asInt()).isEqualTo(2);
        assertThat(versions.get(0).get("content").isNull()).isTrue();
        perform(get("/api/v1/committee-handovers/{id}/packs/1", handover), scenario.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentSha256").value(first.get("contentSha256").asString()))
                .andExpect(jsonPath("$.content.handoverId").value(handover.toString()));

        String recomputed = fixtures.inTenant(scenario.tenant(), () -> jdbcTemplate.queryForObject(
                "select encode(sha256(convert_to(content::text, 'UTF8')), 'hex') from committee_handover_pack "
                        + "where handover_id = ? and version = 1",
                String.class,
                handover));
        assertThat(recomputed).isEqualTo(first.get("contentSha256").asString());
        // The runtime role has no UPDATE on packs, and even the schema owner is stopped by the trigger.
        assertThatThrownBy(() -> fixtures.inTenant(scenario.tenant(), () -> jdbcTemplate.update(
                        "update committee_handover_pack set content = '{}'::jsonb where handover_id = ?", handover)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
        assertThatThrownBy(() -> ownerUpdate("update committee_handover_pack set content = '{}'::jsonb where handover_id = ?",
                        handover))
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");
        assertThatThrownBy(() -> ownerUpdate("delete from committee_handover_pack where handover_id = ?", handover))
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");

        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.resident())
                .andExpect(status().isForbidden());
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.incomingSecretary())
                .andExpect(status().isForbidden());
        Member outsider = fixtures.member(scenario.tenant(), "OWNER", "COMMITTEE_MEMBER");
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), outsider)
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-403-GOVERNANCE"));
        assertThat(fixtures.count(scenario.tenant(), "committee_handover_pack", "handover_id = ?", handover)).isEqualTo(2);
        assertThat(fixtures.count(scenario.tenant(), "outbox",
                        "event_type = 'governance.committee.handover.pack-generated' and payload ->> 'handoverId' = ?",
                        handover.toString()))
                .isEqualTo(2);
    }

    @Test
    void scheduledSignatoryChangePreventsHandoverCreation() throws Exception {
        Scenario scenario = preparedScenario();
        scheduleFutureSignatoryChange(scenario);

        perform(post("/api/v1/committee-handovers"), scenario.secretary(), handoverRequest(scenario))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(
                        scenario.bankAccount().toString())));
        assertThat(fixtures.count(scenario.tenant(), "committee_handover", "true")).isZero();
        assertThat(fixtures.count(scenario.tenant(), "committee_term", "status = 'PROPOSED'")).isZero();
    }

    @Test
    void scheduledSignatoryChangePreventsPackGeneration() throws Exception {
        Scenario scenario = scenario();
        scheduleFutureSignatoryChange(scenario);

        perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(
                        scenario.bankAccount().toString())));
        assertThat(fixtures.count(scenario.tenant(), "committee_handover_pack", "true")).isZero();
    }

    @Test
    void scheduledSignatoryChangePreventsTransferAtomically() throws Exception {
        Scenario scenario = scenario();
        perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                .andExpect(status().isCreated());
        scheduleFutureSignatoryChange(scenario);

        perform(post("/api/v1/committee-handovers/{id}/transfer", scenario.handover()), scenario.secretary(),
                        Map.of("packVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(
                        scenario.bankAccount().toString())));
        assertThat(fixtures.count(
                        scenario.tenant(), "committee_handover", "id = ? and status = 'DRAFT'", scenario.handover()))
                .isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change", "handover_id = ?", scenario.handover()))
                .isZero();
    }

    /** Acceptance criterion 2: the pack includes contracts, signatories, and open tickets. */
    @Test
    void handoverPackIncludesContractsSignatoriesAndOpenTickets() throws Exception {
        Scenario scenario = scenario();
        UUID liftVendor = vendor(scenario, "Lift Care Services");
        UUID contract = uuid(perform(post("/api/v1/vendor-contracts"), scenario.treasurer(), Map.of(
                        "vendorId", liftVendor.toString(),
                        "scope", "Annual maintenance of both lifts",
                        "contractValueMinor", 1_200_000,
                        "startsOn", "2025-04-01",
                        "endsOn", "2027-03-31",
                        "renewalType", "AUTO_RENEW",
                        "renewalNoticeDays", 30,
                        "documentReference", "contracts/2025/lift-amc.pdf"))
                .andExpect(status().isCreated()));
        UUID terminated = uuid(perform(post("/api/v1/vendor-contracts"), scenario.treasurer(), Map.of(
                        "vendorId", vendor(scenario, "Old Cleaning Co").toString(),
                        "scope", "Common area cleaning",
                        "contractValueMinor", 50_000,
                        "startsOn", "2024-04-01",
                        "renewalType", "NONE"))
                .andExpect(status().isCreated()));
        perform(post("/api/v1/vendor-contracts/{id}/termination", terminated), scenario.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(scenario.tenant(), "vendor_contract", terminated), "terminatedOn", "2025-03-31"))
                .andExpect(status().isOk());
        executedPayout(scenario, liftVendor, "executed-lift");
        payouts.request(scenario.tenant(), scenario.treasurer().userId(), liftVendor, LocalDate.parse("2026-11-30"),
                50_000, 9_000, 1_000, "pending-lift");

        UUID openTicket = raiseTicket(scenario.resident(), "Lift B stops between floors");
        UUID inProgress = raiseTicket(scenario.resident(), "Garden tap leaking");
        UUID closed = raiseTicket(scenario.resident(), "Gym light fixed");
        perform(put("/api/v1/tickets/{id}/assignee", inProgress), scenario.committeeMember(),
                        Map.of("assigneeMembershipId", scenario.committeeMember().membershipId().toString()))
                .andExpect(status().isOk());
        perform(put("/api/v1/tickets/{id}/status", inProgress), scenario.committeeMember(), Map.of("status", "IN_PROGRESS"))
                .andExpect(status().isOk());
        perform(put("/api/v1/tickets/{id}/status", closed), scenario.committeeMember(), Map.of("status", "CLOSED"))
                .andExpect(status().isOk());

        JsonNode pack = json(perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                        .andExpect(status().isCreated()))
                .get("content");

        JsonNode contracts = pack.get("vendorContracts");
        assertThat(contracts).hasSize(1);
        JsonNode lift = contracts.get(0);
        assertThat(lift.get("contractId").asString()).isEqualTo(contract.toString());
        assertThat(lift.get("vendorId").asString()).isEqualTo(liftVendor.toString());
        assertThat(lift.get("vendorReference").asString()).isEqualTo("Lift Care Services");
        assertThat(lift.get("contractValueMinor").asLong()).isEqualTo(1_200_000);
        assertThat(lift.get("endsOn").asString()).isEqualTo("2027-03-31");
        assertThat(lift.get("renewalType").asString()).isEqualTo("AUTO_RENEW");
        assertThat(lift.get("renewalNoticeDays").asInt()).isEqualTo(30);
        assertThat(lift.get("documentReference").asString()).isEqualTo("contracts/2025/lift-amc.pdf");
        assertThat(lift.get("executedPayoutCount").asInt()).isEqualTo(1);
        assertThat(lift.get("executedPayoutsNetMinor").asLong()).isEqualTo(116_000);
        assertThat(lift.get("pendingPayoutCount").asInt()).isEqualTo(1);

        JsonNode account = pack.get("bankAccounts").get(0);
        assertThat(pack.get("bankAccounts")).hasSize(1);
        assertThat(account.get("bankAccountId").asString()).isEqualTo(scenario.bankAccount().toString());
        assertThat(account.get("accountNumberLast4").asString()).isEqualTo("4321");
        assertThat(ids(account.get("currentSignatories"), "membershipId"))
                .containsExactlyInAnyOrder(scenario.secretary().membershipId(), scenario.treasurer().membershipId());
        assertThat(ids(account.get("plannedSignatoryMembershipIds"), null)).containsExactlyInAnyOrder(
                scenario.incomingSecretary().membershipId(), scenario.incomingTreasurer().membershipId());

        JsonNode tickets = pack.get("openTickets");
        assertThat(ids(tickets, "ticketId")).containsExactly(openTicket, inProgress);
        assertThat(tickets.get(1).get("status").asString()).isEqualTo("IN_PROGRESS");
        assertThat(tickets.get(1).get("assigneeMembershipId").asString())
                .isEqualTo(scenario.committeeMember().membershipId().toString());
        assertThat(tickets.get(0).has("description")).isFalse();

        assertThat(pack.get("openPayouts").get("snapshotAt").asString()).isEqualTo(pack.get("generatedAt").asString());
        assertThat(pack.get("openPayouts").get("items")).hasSize(1);
        assertThat(pack.get("openPayouts").get("items").get(0).get("status").asString()).isEqualTo("REQUESTED");
        assertThat(pack.get("committee").get("outgoing").get("seats")).hasSize(3);
        assertThat(pack.get("committee").get("incoming").get("seats")).hasSize(3);
        assertThat(pack.get("committee").get("outgoing").get("startsOn").asString()).isEqualTo("2025-04-01");
        assertThat(pack.get("financialReportLinks").get("kind").asString()).isEqualTo("live-report-link");
        assertThat(pack.get("financialReportLinks").get("trialBalance").asString())
                .startsWith("/api/v1/ledger/trial-balance?from=2025-04-01&to=");
        assertThat(pack.get("financialReportLinks").get("balanceSheet").asString())
                .startsWith("/api/v1/ledger/reports/balance-sheet?from=2025-04-01&to=");
        assertThat(pack.get("summary").get("openTicketCount").asInt()).isEqualTo(2);
        assertThat(pack.get("summary").get("vendorContractCount").asInt()).isEqualTo(1);
        assertThat(pack.toString()).doesNotContain("phone").doesNotContain("Garden tap leaking in detail");
    }

    /**
     * The pack carries the general meeting notices issued in the outgoing term and their proof of
     * delivery (SOC-160), with recipients identified by membership only.
     */
    @Test
    void handoverPackIncludesMeetingNoticesAndTheirDeliveryProof() throws Exception {
        Scenario scenario = scenario();
        perform(put("/api/v1/governance/notice-policy"), scenario.secretary(),
                        Map.of("minimumNoticeDays", 14, "confirmed", true))
                .andExpect(status().isOk());
        UUID meeting = UUID.fromString(json(mockMvc.perform(post("/api/v1/meetings")
                                .with(fixtures.as(scenario.secretary()))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(fixtures.json(Map.of(
                                        "type", "AGM",
                                        "title", "Annual General Meeting 2027",
                                        "agenda", "1. Adopt accounts",
                                        "venue", "Clubhouse",
                                        "scheduledAt", Instant.now().plus(Duration.ofDays(20)).toString()))))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString());
        JsonNode issued = json(perform(post("/api/v1/meetings/{id}/notices", meeting), scenario.secretary())
                .andExpect(status().isCreated()));
        int recipients = issued.get("recipientCount").asInt();
        assertThat(recipients).isGreaterThanOrEqualTo(6);
        processor.process(scenario.tenant(), noticeEventOf(scenario.tenant(), scenario.secretary()));

        JsonNode pack = json(perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                        .andExpect(status().isCreated()))
                .get("content");

        JsonNode section = pack.get("meetingNotices");
        assertThat(section.get("snapshotAt").asString()).isEqualTo(pack.get("generatedAt").asString());
        assertThat(section.get("issuedSince").asString()).isEqualTo("2025-04-01");
        assertThat(section.get("items")).hasSize(1);
        JsonNode notice = section.get("items").get(0);
        assertThat(notice.get("meetingId").asString()).isEqualTo(meeting.toString());
        assertThat(notice.get("meetingType").asString()).isEqualTo("AGM");
        assertThat(notice.get("noticeId").asString()).isEqualTo(issued.get("id").asString());
        assertThat(notice.get("requiredNoticeDays").asInt()).isEqualTo(14);
        assertThat(notice.get("recipientCount").asInt()).isEqualTo(recipients);
        assertThat(notice.get("delivery").get("DELIVERED").asInt()).isEqualTo(1);
        assertThat(notice.get("delivery").get("PENDING").asInt()).isEqualTo(recipients - 1);
        assertThat(notice.get("proofLink").asString()).isEqualTo("/api/v1/meetings/" + meeting + "/notices/proof");
        assertThat(notice.get("recipients")).hasSize(recipients);
        assertThat(ids(notice.get("recipients"), "membershipId")).contains(
                scenario.secretary().membershipId(), scenario.resident().membershipId(),
                scenario.incomingTreasurer().membershipId());
        JsonNode delivered = null;
        for (JsonNode recipient : notice.get("recipients")) {
            if (recipient.get("membershipId").asString().equals(scenario.secretary().membershipId().toString())) {
                delivered = recipient;
            }
        }
        assertThat(delivered).isNotNull();
        assertThat(delivered.get("outcome").asString()).isEqualTo("DELIVERED");
        assertThat(delivered.get("deliveredChannel").asString()).isEqualTo("in-app");
        assertThat(delivered.get("deliveredAt").isNull()).isFalse();
        assertThat(delivered.get("attemptCount").asInt()).isEqualTo(1);
        assertThat(pack.get("summary").get("meetingNoticeCount").asInt()).isEqualTo(1);
        assertThat(pack.toString())
                .doesNotContain(scenario.secretary().userId().toString())
                .doesNotContain("Adopt accounts");
    }

    /** A pack lists only the notices issued from the start of the outgoing term. */
    @Test
    void handoverPackLeavesOutNoticesIssuedBeforeTheOutgoingTerm() throws Exception {
        Scenario scenario = scenario();
        perform(put("/api/v1/governance/notice-policy"), scenario.secretary(),
                        Map.of("minimumNoticeDays", 14, "confirmed", true))
                .andExpect(status().isOk());
        UUID meeting = UUID.fromString(json(mockMvc.perform(post("/api/v1/meetings")
                                .with(fixtures.as(scenario.secretary()))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(fixtures.json(Map.of(
                                        "type", "EGM",
                                        "title", "Extraordinary General Meeting",
                                        "agenda", "1. Repairs",
                                        "venue", "Clubhouse",
                                        "scheduledAt", Instant.now().plus(Duration.ofDays(20)).toString()))))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString());
        perform(post("/api/v1/meetings/{id}/notices", meeting), scenario.secretary()).andExpect(status().isCreated());
        // Notices are append-only for the application role, so the test owner moves this one before the term.
        try (Connection owner = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                Statement statement = owner.createStatement()) {
            statement.execute("ALTER TABLE governance_meeting_notice DISABLE TRIGGER USER");
            try (var update = owner.prepareStatement(
                    "UPDATE governance_meeting_notice SET issued_at = timestamptz '2025-03-31 23:59:59+00' "
                            + "WHERE tenant_id = ? AND meeting_id = ?")) {
                update.setObject(1, scenario.tenant());
                update.setObject(2, meeting);
                assertThat(update.executeUpdate()).isEqualTo(1);
            } finally {
                statement.execute("ALTER TABLE governance_meeting_notice ENABLE TRIGGER USER");
            }
        }

        JsonNode pack = json(perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                        .andExpect(status().isCreated()))
                .get("content");

        assertThat(pack.get("meetingNotices").get("items")).isEmpty();
        assertThat(pack.get("summary").get("meetingNoticeCount").asInt()).isZero();
    }

    private UUID noticeEventOf(UUID tenant, Member member) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select notification_event_id from governance_notice_recipient where resident_id = ?",
                UUID.class,
                member.userId()));
    }

    /** Acceptance criterion 3: access transfers to the incoming committee. */
    @Test
    void accessTransfersToIncomingCommittee() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isCreated());
        RequestPostProcessor outgoingSecretaryToken = fixtures.as(scenario.secretary());
        RequestPostProcessor continuingMemberToken = fixtures.as(scenario.committeeMember());

        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of("packVersion", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TRANSFERRED"))
                .andExpect(jsonPath("$.transferredPackVersion").value(1))
                .andExpect(jsonPath("$.outgoingCommittee.status").value("ENDED"))
                .andExpect(jsonPath("$.incomingCommittee.status").value("ACTIVE"))
                .andExpect(jsonPath("$.accessChanges.length()").value(4));

        // Outgoing members lose committee roles; their old tokens stop working at once.
        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER");
        assertThat(fixtures.rolesOf(scenario.treasurer())).containsExactly("OWNER");
        assertThat(fixtures.versionOf(scenario.secretary())).isEqualTo(2);
        mockMvc.perform(get("/api/v1/committee-handovers/{id}", handover).with(outgoingSecretaryToken))
                .andExpect(status().isForbidden());
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), scenario.secretary())
                .andExpect(status().isForbidden());
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isForbidden());

        // Incoming members gain them; a re-elected member keeps working without a new token.
        assertThat(fixtures.rolesOf(scenario.incomingSecretary())).containsExactly("OWNER", "SECRETARY");
        assertThat(fixtures.rolesOf(scenario.incomingTreasurer())).containsExactly("TENANT", "TREASURER");
        assertThat(fixtures.rolesOf(scenario.committeeMember())).containsExactly("COMMITTEE_MEMBER", "OWNER");
        assertThat(fixtures.versionOf(scenario.committeeMember())).isEqualTo(1);
        mockMvc.perform(get("/api/v1/committee-handovers/{id}", handover).with(continuingMemberToken))
                .andExpect(status().isOk());
        perform(get("/api/v1/vendor-contracts"), scenario.incomingSecretary()).andExpect(status().isOk());
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), scenario.incomingSecretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        for (Member changed : List.of(scenario.secretary(), scenario.treasurer(), scenario.incomingSecretary(),
                scenario.incomingTreasurer())) {
            assertThat(fixtures.count(scenario.tenant(), "outbox",
                            "event_type = 'platform.membership.claims.sync' and payload ->> 'membershipId' = ?",
                            changed.membershipId().toString()))
                    .isEqualTo(1);
            assertThat(fixtures.count(scenario.tenant(), "committee_access_change",
                            "handover_id = ? and membership_id = ?", handover, changed.membershipId()))
                    .isEqualTo(1);
        }
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change",
                        "membership_id = ? and roles_before = '[\"OWNER\", \"SECRETARY\"]'::jsonb "
                                + "and roles_after = '[\"OWNER\"]'::jsonb",
                        scenario.secretary().membershipId()))
                .isEqualTo(1);

        // Terms close and open on the transfer date, and bank signatories move with the committee.
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(fixtures.count(scenario.tenant(), "committee_term", "status = 'ENDED' and ends_on = ?", today))
                .isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "committee_term", "status = 'ACTIVE' and starts_on = ?", today))
                .isEqualTo(1);
        perform(get("/api/v1/bank-accounts/{id}", scenario.bankAccount()), scenario.incomingSecretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSignatoryMembershipIds.length()").value(2))
                .andExpect(jsonPath("$.signatories.length()").value(4))
                // The handover replaced the list, so a write based on the old list is now stale.
                .andExpect(jsonPath("$.version").value(1));
        assertThat(fixtures.count(scenario.tenant(), "bank_signatory",
                        "effective_to is null and membership_id in (?, ?)",
                        scenario.incomingSecretary().membershipId(), scenario.incomingTreasurer().membershipId()))
                .isEqualTo(2);
        assertThat(fixtures.count(scenario.tenant(), "bank_signatory",
                        "effective_to = ? and ended_reference = ? and membership_id in (?, ?)",
                        today, "committee-handover:" + handover,
                        scenario.secretary().membershipId(), scenario.treasurer().membershipId()))
                .isEqualTo(2);

        // The transfer and the signatory change are in the tamper-evident audit log (SOC-40).
        assertThat(fixtures.count(scenario.tenant(), "audit_log",
                        "action = 'COMMITTEE_ACCESS_TRANSFERRED' and operation_id = ?", handover))
                .isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "audit_log", "action = 'BANK_SIGNATORIES_CHANGED'"))
                .isEqualTo(2);

        // The incoming committee acknowledges the pack; repeating it changes nothing.
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", handover), scenario.incomingSecretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.acknowledgements.length()").value(1))
                .andExpect(jsonPath("$.acknowledgements[0].packVersion").value(1));
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", handover), scenario.incomingSecretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acknowledgements.length()").value(1));
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", handover), scenario.incomingTreasurer())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acknowledgements.length()").value(2));
        assertThat(fixtures.count(scenario.tenant(), "outbox",
                        "event_type = 'governance.committee.handover.transferred' and payload ->> 'handoverId' = ?",
                        handover.toString()))
                .isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "outbox",
                        "event_type = 'governance.committee.handover.acknowledged' and payload ->> 'handoverId' = ?",
                        handover.toString()))
                .isEqualTo(2);
    }

    /** Access transfer is atomic: a failing step leaves roles, terms and signatories untouched. */
    @Test
    void failedTransferChangesNothing() throws Exception {
        Scenario scenario = scenario(true);
        UUID handover = scenario.handover();
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isCreated());
        // The planned signatory who is not on the committee is suspended before the transfer.
        fixtures.inTenant(scenario.tenant(), () -> jdbcTemplate.update(
                "update society_membership set status = 'SUSPENDED' where id = ?", scenario.resident().membershipId()));

        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of("packVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"));

        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER", "SECRETARY");
        assertThat(fixtures.rolesOf(scenario.incomingSecretary())).containsExactly("OWNER");
        assertThat(fixtures.versionOf(scenario.secretary())).isEqualTo(1);
        assertThat(fixtures.versionOf(scenario.incomingSecretary())).isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change", "true")).isZero();
        assertThat(fixtures.count(scenario.tenant(), "committee_handover", "status = 'DRAFT'")).isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "committee_term", "status = 'ACTIVE' and ends_on is null")).isEqualTo(1);
        assertThat(fixtures.count(scenario.tenant(), "bank_signatory", "effective_to is not null")).isZero();
        assertThat(fixtures.count(scenario.tenant(), "outbox", "event_type = 'platform.membership.claims.sync'")).isZero();
        assertThat(fixtures.count(scenario.tenant(), "audit_log", "action = 'COMMITTEE_ACCESS_TRANSFERRED'")).isZero();
        assertThat(fixtures.count(scenario.tenant(), "audit_log", "action = 'BANK_SIGNATORIES_CHANGED'")).isEqualTo(1);
    }

    /**
     * Review of #62: an ACCOUNTANT never also holds a committee role (SOC-51), so a handover can't give
     * them one. It is refused when the incoming committee is proposed, and again at the transfer if the
     * member became an accountant in between; the failed transfer changes nothing.
     */
    @Test
    void anAccountantCannotTakeACommitteeSeatThroughAHandover() throws Exception {
        Scenario prepared = preparedScenario();
        makeAccountant(prepared.tenant(), prepared.incomingSecretary());
        perform(post("/api/v1/committee-handovers"), prepared.secretary(), handoverRequest(prepared))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-GOVERNANCE"));

        Scenario scenario = scenario();
        perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                .andExpect(status().isCreated());
        makeAccountant(scenario.tenant(), scenario.incomingSecretary());
        perform(post("/api/v1/committee-handovers/{id}/transfer", scenario.handover()), scenario.secretary(),
                        Map.of("packVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"));
        assertThat(fixtures.rolesOf(scenario.incomingSecretary())).containsExactlyInAnyOrder("OWNER", "ACCOUNTANT");
        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER", "SECRETARY");
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change", "true")).isZero();
    }

    private void makeAccountant(UUID tenant, Member member) {
        fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update society_membership set roles = '[\"OWNER\", \"ACCOUNTANT\"]'::jsonb where id = ?",
                member.membershipId()));
    }

    @Test
    void transferNeedsTheOutgoingSecretaryAndTheLatestReviewedPack() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of("packVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Generate the handover pack before transferring access"));
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary()).andExpect(status().isCreated());
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary()).andExpect(status().isCreated());

        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of("packVersion", 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Pack version 2 is the latest; review it before transferring"));
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.treasurer(), Map.of("packVersion", 2))
                .andExpect(status().isForbidden());
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of())
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", handover), scenario.committeeMember())
                .andExpect(status().isConflict());
        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER", "SECRETARY");

        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(), Map.of("packVersion", 2))
                .andExpect(status().isOk());
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.incomingSecretary(),
                        Map.of("packVersion", 2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TRANSFERRED"));
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change", "handover_id = ?", handover)).isEqualTo(4);
    }

    @Test
    void cancelledHandoverWithdrawsIncomingTermAndAllowsANewOne() throws Exception {
        Scenario scenario = scenario();
        perform(post("/api/v1/committee-handovers"), scenario.secretary(), handoverBody(scenario))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The society already has a handover in progress"));

        perform(post("/api/v1/committee-handovers/{id}/cancel", scenario.handover()), scenario.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.incomingCommittee.status").value("WITHDRAWN"));
        perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                .andExpect(status().isConflict());
        perform(post("/api/v1/committee-handovers"), scenario.secretary(), handoverBody(scenario))
                .andExpect(status().isCreated());
        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER", "SECRETARY");
    }

    /**
     * The pack is read from the snapshot taken when generation starts. A ticket raised while the generation
     * waits for the handover lock is not half-included: it is left out of this pack altogether.
     */
    @Test
    void thePackIsReadFromOneSnapshot() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        raiseTicket(scenario.resident(), "Lift is noisy");
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            // Another session holds the handover row, as an overlapping generation or cancel would.
            java.util.concurrent.Future<?> holder = pool.submit(() -> {
                try (Connection owner = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                    owner.setAutoCommit(false);
                    try (PreparedStatement lock = owner.prepareStatement(
                            "SELECT id FROM committee_handover WHERE id = ? FOR UPDATE")) {
                        lock.setObject(1, handover);
                        lock.executeQuery();
                    }
                    locked.countDown();
                    release.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    owner.commit();
                }
                return null;
            });
            assertThat(locked.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.Future<ResultActions> generation = pool.submit(() ->
                    perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary()));
            Thread.sleep(1_000);
            assertThat(generation.isDone()).as("generation waits for the handover lock").isFalse();

            // Raised after the generation's snapshot was taken.
            raiseTicket(scenario.resident(), "Gate light is out");
            release.countDown();
            holder.get(30, java.util.concurrent.TimeUnit.SECONDS);
            JsonNode pack = json(generation.get(30, java.util.concurrent.TimeUnit.SECONDS)
                            .andExpect(status().isCreated()))
                    .get("content");
            assertThat(pack.get("openTickets")).hasSize(1);
            assertThat(pack.get("openTickets").get(0).get("title").asString()).isEqualTo("Lift is noisy");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cancellingAHandoverEndsTheIncomingCommitteesAccessToItsPack() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        Member auditor = fixtures.member(scenario.tenant(), "AUDITOR");
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isCreated());
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), scenario.incomingSecretary())
                .andExpect(status().isOk());

        perform(post("/api/v1/committee-handovers/{id}/cancel", handover), scenario.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        for (Member named : List.of(scenario.incomingSecretary(), scenario.incomingTreasurer())) {
            perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), named)
                    .andExpect(status().isForbidden());
            perform(get("/api/v1/committee-handovers/{id}/packs/1", handover), named)
                    .andExpect(status().isForbidden());
            perform(get("/api/v1/committee-handovers/{id}/packs", handover), named)
                    .andExpect(status().isForbidden());
        }
        // The outgoing committee is still in office and keeps its pack; auditors always read it.
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), scenario.secretary())
                .andExpect(status().isOk());
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", handover), auditor)
                .andExpect(status().isOk());
    }

    @Test
    void theDepartingSecretaryCanConfirmACompletedTransferWithTheirNewRoles() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        // A secretary with no other role, so the transfer leaves them with none.
        ownerUpdate("UPDATE society_membership SET roles = '[\"SECRETARY\"]'::jsonb WHERE id = ?",
                scenario.secretary().membershipId());
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isCreated());
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(),
                        Map.of("packVersion", 1))
                .andExpect(status().isOk());
        assertThat(fixtures.rolesOf(scenario.secretary())).isEmpty();

        // The response was lost: the retry with the refreshed token, which carries no role, confirms it.
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(),
                        Map.of("packVersion", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TRANSFERRED"))
                .andExpect(jsonPath("$.transferredByMembershipId").value(scenario.secretary().membershipId().toString()))
                .andExpect(jsonPath("$.transferredPackVersion").value(1));
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.treasurer(),
                        Map.of("packVersion", 1))
                .andExpect(status().isOk());
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.secretary(),
                        Map.of("packVersion", 2))
                .andExpect(status().isConflict());
        perform(post("/api/v1/committee-handovers/{id}/transfer", handover), scenario.resident(),
                        Map.of("packVersion", 1))
                .andExpect(status().isForbidden());
        assertThat(fixtures.count(scenario.tenant(), "committee_access_change", "handover_id = ?", handover))
                .isEqualTo(4);
    }

    @Test
    void aMemberWhoIsNotTheOutgoingSecretaryStillCannotTransfer() throws Exception {
        Scenario scenario = scenario();
        UUID handover = scenario.handover();
        perform(post("/api/v1/committee-handovers/{id}/packs", handover), scenario.secretary())
                .andExpect(status().isCreated());
        for (Member other : List.of(scenario.resident(), scenario.incomingSecretary(), scenario.committeeMember())) {
            perform(post("/api/v1/committee-handovers/{id}/transfer", handover), other, Map.of("packVersion", 1))
                    .andExpect(status().isForbidden());
        }
        assertThat(fixtures.rolesOf(scenario.secretary())).containsExactly("OWNER", "SECRETARY");
    }

    @Test
    void sittingCommitteeAndIncomingSeatsAreValidated() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member guard = fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD");

        perform(post("/api/v1/committee-terms"), secretary, Map.of(
                        "startsOn", "2025-04-01",
                        "seats", List.of(seat(secretary, "SECRETARY"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The seats must match the committee roles members currently hold"));
        perform(post("/api/v1/committee-terms"), secretary, Map.of(
                        "startsOn", "2025-04-01",
                        "seats", List.of(seat(secretary, "SECRETARY"), seat(treasurer, "OWNER"))))
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/committee-terms"), treasurer, Map.of(
                        "startsOn", "2025-04-01",
                        "seats", List.of(seat(secretary, "SECRETARY"), seat(treasurer, "TREASURER"))))
                .andExpect(status().isForbidden());
        perform(post("/api/v1/committee-handovers"), secretary, Map.of(
                        "electedOn", "2026-11-01",
                        "incomingSeats", List.of(seat(treasurer, "SECRETARY"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Record the sitting committee before starting a handover"));

        perform(post("/api/v1/committee-terms"), secretary, Map.of(
                        "startsOn", "2025-04-01",
                        "seats", List.of(seat(secretary, "SECRETARY"), seat(treasurer, "TREASURER"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        perform(post("/api/v1/committee-handovers"), secretary, Map.of(
                        "electedOn", "2026-11-01",
                        "incomingSeats", List.of(seat(treasurer, "TREASURER"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("A committee must include a secretary"));
        perform(post("/api/v1/committee-handovers"), secretary, Map.of(
                        "electedOn", "2026-11-01",
                        "incomingSeats", List.of(seat(guard, "SECRETARY"))))
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/committee-handovers"), secretary, Map.of(
                        "electedOn", "2026-11-01",
                        "incomingSeats", List.of(seat(treasurer, "SECRETARY")),
                        "signatoryPlan", List.of(Map.of(
                                "bankAccountId", UUID.randomUUID().toString(),
                                "signatoryMembershipIds", List.of(treasurer.membershipId().toString())))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Every planned bank account must belong to this society"));
    }

    /**
     * SOC-13 / mandatory tenancy test: every new governance table isolates societies for reads and
     * writes and returns nothing without a valid society. Another society's handover is not found
     * through the API.
     */
    @Test
    void governanceTablesIsolateSocietiesAndFailClosed() throws Exception {
        Scenario societyA = transferredAndAcknowledged();
        Scenario societyB = transferredAndAcknowledged();

        for (String table : GOVERNANCE_TABLES) {
            assertThat(fixtures.count(societyA.tenant(), table, "true")).as(table).isPositive();
            assertThat(fixtures.count(societyA.tenant(), table, "tenant_id = ?", societyB.tenant())).as(table).isZero();
            assertThat(fixtures.count(societyB.tenant(), table, "tenant_id = ?", societyA.tenant())).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-uuid", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update committee_handover set status = 'CANCELLED' where id = ?", societyB.handover())))
                .isZero();
        assertThat(fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update committee_term set status = 'ENDED' where tenant_id = ?", societyB.tenant())))
                .isZero();
        assertThatThrownBy(() -> fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "insert into committee_term(id, tenant_id, status, recorded_by_membership_id) "
                                + "values (?, ?, 'PROPOSED', ?)",
                        UUID.randomUUID(), societyB.tenant(), societyB.secretary().membershipId())))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
        assertThatThrownBy(() -> fixtures.inTenant(null, () -> jdbcTemplate.update(
                        "insert into committee_term(id, tenant_id, status, recorded_by_membership_id) "
                                + "values (?, ?, 'PROPOSED', ?)",
                        UUID.randomUUID(), societyB.tenant(), societyB.secretary().membershipId())))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
        assertThat(fixtures.count(societyB.tenant(), "committee_handover", "id = ? and status = 'ACKNOWLEDGED'",
                        societyB.handover()))
                .isEqualTo(1);

        perform(get("/api/v1/committee-handovers/{id}", societyB.handover()), societyA.incomingSecretary())
                .andExpect(status().isNotFound());
        perform(get("/api/v1/committee-handovers/{id}/packs/latest", societyB.handover()), societyA.incomingSecretary())
                .andExpect(status().isNotFound());
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", societyB.handover()), societyA.incomingSecretary())
                .andExpect(status().isNotFound());
        perform(get("/api/v1/committee-terms"), societyA.incomingSecretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
    }

    private void ownerUpdate(String sql, UUID argument) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, argument);
            statement.executeUpdate();
        }
    }

    private Scenario transferredAndAcknowledged() throws Exception {
        Scenario scenario = scenario();
        perform(post("/api/v1/committee-handovers/{id}/packs", scenario.handover()), scenario.secretary())
                .andExpect(status().isCreated());
        perform(post("/api/v1/committee-handovers/{id}/transfer", scenario.handover()), scenario.secretary(),
                        Map.of("packVersion", 1))
                .andExpect(status().isOk());
        perform(post("/api/v1/committee-handovers/{id}/acknowledgements", scenario.handover()),
                        scenario.incomingSecretary())
                .andExpect(status().isOk());
        return scenario;
    }

    /**
     * A society whose sitting committee (secretary, treasurer, committee member) hands over to an
     * incoming committee (a new secretary and treasurer, with the committee member re-elected), moving
     * the bank account's signatories from the outgoing to the incoming secretary and treasurer.
     */
    private Scenario scenario() throws Exception {
        return scenario(false);
    }

    private Scenario scenario(boolean residentAlsoPlannedSignatory) throws Exception {
        Scenario partial = preparedScenario();
        List<String> plannedSignatories = new ArrayList<>(List.of(
                partial.incomingSecretary().membershipId().toString(),
                partial.incomingTreasurer().membershipId().toString()));
        if (residentAlsoPlannedSignatory) {
            plannedSignatories.add(partial.resident().membershipId().toString());
        }
        Map<String, Object> body = new HashMap<>(handoverBody(partial));
        body.put("signatoryPlan", List.of(Map.of(
                "bankAccountId", partial.bankAccount().toString(), "signatoryMembershipIds", plannedSignatories)));
        UUID handover = uuid(perform(post("/api/v1/committee-handovers"), partial.secretary(), body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.outgoingCommittee.status").value("ACTIVE"))
                .andExpect(jsonPath("$.incomingCommittee.status").value("PROPOSED")));
        return new Scenario(
                partial.tenant(),
                partial.secretary(),
                partial.treasurer(),
                partial.committeeMember(),
                partial.incomingSecretary(),
                partial.incomingTreasurer(),
                partial.resident(),
                partial.bankAccount(),
                handover);
    }

    private Scenario preparedScenario() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member committeeMember = fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER");
        Member incomingSecretary = fixtures.member(tenant, "OWNER");
        Member incomingTreasurer = fixtures.member(tenant, "TENANT");
        Member resident = fixtures.member(tenant, "OWNER");

        perform(post("/api/v1/committee-terms"), secretary, Map.of(
                        "electedOn", "2025-03-15",
                        "startsOn", "2025-04-01",
                        "seats", List.of(
                                seat(secretary, "SECRETARY"), seat(treasurer, "TREASURER"),
                                seat(committeeMember, "COMMITTEE_MEMBER"))))
                .andExpect(status().isCreated());
        UUID bankAccount = uuid(perform(post("/api/v1/bank-accounts"), treasurer, Map.of(
                        "accountLabel", "Maintenance collections",
                        "bankName", "State Bank of India",
                        "ifsc", "SBIN0001234",
                        "accountNumberLast4", "4321",
                        "signatoryMembershipIds", List.of(
                                secretary.membershipId().toString(), treasurer.membershipId().toString()),
                        "signatoriesEffectiveFrom", "2025-04-01"))
                .andExpect(status().isCreated()));

        return new Scenario(tenant, secretary, treasurer, committeeMember, incomingSecretary, incomingTreasurer,
                resident, bankAccount, null);
    }

    private Map<String, Object> handoverRequest(Scenario scenario) {
        Map<String, Object> body = new HashMap<>(handoverBody(scenario));
        body.put("signatoryPlan", List.of(Map.of(
                "bankAccountId", scenario.bankAccount().toString(),
                "signatoryMembershipIds", List.of(
                        scenario.incomingSecretary().membershipId().toString(),
                        scenario.incomingTreasurer().membershipId().toString()))));
        return body;
    }

    private void scheduleFutureSignatoryChange(Scenario scenario) throws Exception {
        perform(put("/api/v1/bank-accounts/{id}/signatories", scenario.bankAccount()), scenario.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(scenario.tenant(), "bank_account", scenario.bankAccount()),
                        "signatoryMembershipIds", List.of(scenario.resident().membershipId().toString()),
                        "effectiveFrom", LocalDate.now(ZoneOffset.UTC).plusDays(30).toString()))
                .andExpect(status().isOk());
    }

    private Map<String, Object> handoverBody(Scenario scenario) {
        return Map.of(
                "electedOn", "2026-11-01",
                "incomingSeats", List.of(
                        seat(scenario.incomingSecretary(), "SECRETARY"),
                        seat(scenario.incomingTreasurer(), "TREASURER"),
                        seat(scenario.committeeMember(), "COMMITTEE_MEMBER")));
    }

    private UUID vendor(Scenario scenario, String displayName) {
        return fixtures.inTenant(scenario.tenant(),
                () -> VendorTestData.vendorWithBankAccount(jdbcTemplate, scenario.tenant(), displayName));
    }

    private void executedPayout(Scenario scenario, UUID vendorId, String key) {
        // Onboarding generates the society's accounting periods (SOC-100); add one only where none covers the date.
        fixtures.inTenant(scenario.tenant(), () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) select ?, '2026-04-01', '2027-03-31' "
                        + "where not exists (select 1 from accounting_period where tenant_id = ? "
                        + "and date '2026-11-23' between starts_on and ends_on)",
                scenario.tenant(), scenario.tenant()));
        UUID payout = payouts.request(scenario.tenant(), scenario.treasurer().userId(), vendorId,
                        LocalDate.parse("2026-11-23"), 100_000, 18_000, 2_000, key)
                .id();
        payouts.approve(scenario.tenant(), scenario.committeeMember().userId(), payout, 0, key + "-approve");
        payouts.submitForExecution(scenario.tenant(), scenario.treasurer().userId(), payout, 1, key + "-submit");
        payouts.confirmProviderExecution(
                scenario.tenant(), new ProviderPayoutConfirmation(payout, "UTR-" + key, "pa-" + key, 116_000));
    }

    private UUID raiseTicket(Member reporter, String title) throws Exception {
        return uuid(perform(post("/api/v1/tickets"), reporter, Map.of(
                        "title", title, "description", "Reported by a resident", "category", "MAINTENANCE",
                        "locationLabel", "Clubhouse"))
                .andExpect(status().isCreated()));
    }

    private Map<String, String> seat(Member member, String role) {
        return Map.of("membershipId", member.membershipId().toString(), "role", role);
    }

    private ResultActions perform(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, Member member)
            throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, Member member, Object body)
            throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private UUID uuid(ResultActions result) throws Exception {
        return UUID.fromString(json(result).get("id").asString());
    }

    private List<UUID> ids(JsonNode array, String field) {
        List<UUID> ids = new ArrayList<>();
        array.forEach(node -> ids.add(UUID.fromString((field == null ? node : node.get(field)).asString())));
        return ids;
    }

    private record Scenario(
            UUID tenant,
            Member secretary,
            Member treasurer,
            Member committeeMember,
            Member incomingSecretary,
            Member incomingTreasurer,
            Member resident,
            UUID bankAccount,
            UUID handover) {}

    @Autowired
    List<OutboxEventHandler> outboxHandlers;

    @Test
    void everyCommitteeTicketAndTreasuryRecordEventHasAHandler() {
        // Review item PLT-08: an event type without a handler is retried and then parked.
        assertThat(outboxHandlers.stream().map(OutboxEventHandler::eventType))
                .contains(
                        "governance.committee.term.recorded",
                        "governance.committee.handover.created",
                        "governance.committee.handover.pack-generated",
                        "governance.committee.handover.transferred",
                        "governance.committee.handover.acknowledged",
                        "governance.committee.handover.cancelled",
                        "helpdesk.ticket.raised",
                        "helpdesk.ticket.assigned",
                        "helpdesk.ticket.status-changed",
                        "treasury.contract.recorded",
                        "treasury.contract.terminated",
                        "treasury.bank-account.recorded",
                        "treasury.bank-signatories.changed");
    }

}
