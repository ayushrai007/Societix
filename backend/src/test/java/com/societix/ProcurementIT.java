package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalLevelSpec;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.procurement.ProcurementQuotations;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-115 part 1 acceptance tests: purchase requests with lines and revisions, quotations per vendor,
 * submission freezing terms and approvers through SOC-114, rejection to a new revision, guarded
 * cancellation, structured quotation rows for SOC-183, idempotency and tenancy.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ProcurementIT {

    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);

    private final MockMvc mvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbc;
    private final ApprovalEngine engine;
    private final ProcurementQuotations quotationRows;
    private final JdbcTemplate owner;

    @Autowired
    ProcurementIT(MockMvc mvc, SocietyOnboardingService onboarding, JdbcTemplate jdbc, JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager, ApprovalEngine engine,
            ProcurementQuotations quotationRows, Flyway flyway) {
        this.mvc = mvc;
        // The migration owner, to exercise V62's triggers below the runtime role's grants.
        this.owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.jdbc = jdbc;
        this.engine = engine;
        this.quotationRows = quotationRows;
        this.fixtures = new SocietyFixtures(onboarding, jdbc, jsonMapper, transactionManager);
    }

    // AC 1: purchase_request and quotation (with lines) exist with revisions; approvers and commercial
    // terms freeze at submission.
    @Test
    void submissionFreezesTheTermsAndTheApproversAndTheLastApprovalApproves() throws Exception {
        Fixture f = fixture();
        JsonNode request = raise(f, f.treasurer, "raise-1").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.number").value(1))
                .andExpect(jsonPath("$.lines[0].estAmountMinor").value(1_850_000))
                .andExpect(jsonPath("$.lines[1].estAmountMinor").value(375_000))
                .andExpect(jsonPath("$.estimatedMinor").value(2_225_000))
                .andReturn().getResponse().getContentAsString().transform(fixtures::read);
        UUID requestId = id(request);
        List<UUID> quotations = threeQuotations(f, requestId);
        JsonNode selected = select(f, requestId, quotations.get(1));
        long amount = selected.get("totalMinor").asLong();
        assertThat(amount).isEqualTo(1_800_000 - 50_000 + 157_500 + 157_500);

        // A submit against a version the maker did not see is refused, and changes nothing.
        long version = version(f, requestId);
        submit(f, f.treasurer, requestId, version - 1, "stale-submit").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        submit(f, f.treasurer, requestId, version, "submit-1").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.revisions[0].revision").value(1))
                .andExpect(jsonPath("$.revisions[0].outcome").value("PENDING"))
                .andExpect(jsonPath("$.revisions[0].amountMinor").value(amount));

        JsonNode revision = read(perform(get("/api/v1/purchase-requests/{id}/revisions/1", requestId), f.auditor)
                .andExpect(status().isOk()));
        assertThat(revision.get("terms").get("quotations")).hasSize(3);
        assertThat(revision.get("terms").get("selectedQuotationId").asString()).isEqualTo(quotations.get(1).toString());
        assertThat(revision.get("minQuotations").asInt()).isEqualTo(3);
        assertThat(revision.get("minQuotationsSettingVersion").asLong()).isZero();
        UUID roundId = UUID.fromString(revision.get("approvalRoundId").asString());
        int pinned = revision.get("policyVersion").asInt();

        // Approvers froze: a policy that needs two approvals, stored after submission, does not apply.
        engine.definePolicy(f.tenant, f.secretary.userId(), "PURCHASE_REQUEST", List.of(new ApprovalLevelSpec(null, 2)));
        JsonNode round = read(perform(get("/api/v1/approvals/{id}", roundId), f.checker).andExpect(status().isOk()));
        assertThat(round.get("subjectType").asString()).isEqualTo("PURCHASE_REQUEST");
        assertThat(round.get("amountMinor").asLong()).isEqualTo(amount);
        assertThat(round.get("policyVersion").asInt()).isEqualTo(pinned);
        assertThat(round.get("makerId").asString()).isEqualTo(f.treasurer.userId().toString());

        // Commercial terms froze: the API refuses every change, and so does the database.
        perform(put("/api/v1/purchase-requests/{id}", requestId).contentType(MediaType.APPLICATION_JSON)
                .content(requestBody(version(f, requestId), "Changed title")), f.treasurer)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST"));
        recordQuotation(f, requestId, f.extraVendor, document(f.treasurer), "late-quote")
                .andExpect(status().isConflict());
        perform(post("/api/v1/purchase-requests/{id}/quotations/{q}/status", requestId, quotations.get(0))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"SELECTED\",\"expectedVersion\":"
                        + quotationVersion(f, quotations.get(0)) + "}"), f.treasurer)
                .andExpect(status().isConflict());
        for (String sql : List.of(
                "update quotation_line set rate_minor = 1 where quotation_id = '" + quotations.get(1) + "'",
                "update quotation set payment_terms = 'changed' where id = '" + quotations.get(1) + "'",
                "update purchase_request_line set est_rate_minor = 1 where request_id = '" + requestId + "'",
                "update purchase_request set title = 'changed' where id = '" + requestId + "'",
                "update purchase_request_revision set amount_minor = 1 where request_id = '" + requestId + "'",
                "delete from quotation where id = '" + quotations.get(1) + "'")) {
            assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(sql)))
                    .as(sql).isInstanceOf(DataAccessException.class);
        }

        Map<String, String> belowGrants = Map.of(
                "delete from quotation_line where quotation_id = '" + quotations.get(1) + "'",
                "change only while it is a draft",
                "update purchase_request_line set est_rate_minor = 1 where request_id = '" + requestId + "'",
                "change only while it is a draft",
                "update purchase_request_revision set amount_minor = 1 where request_id = '" + requestId + "'",
                "frozen terms never change",
                "delete from quotation where id = '" + quotations.get(1) + "'",
                "never deleted");
        belowGrants.forEach((sql, message) -> assertThatThrownBy(() -> owner.execute(sql)).as(sql)
                .hasStackTraceContaining(message));

        // Neither the person who raised it nor the one who submitted it may decide.
        decide(f.treasurer, roundId, "APPROVE", round.get("version").asLong(), null, "own")
                .andExpect(status().isConflict());
        decide(f.checker, roundId, "APPROVE", round.get("version").asLong(), null, "approve")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        perform(get("/api/v1/purchase-requests/{id}", requestId), f.checker).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.revisions[0].outcome").value("APPROVED"))
                .andExpect(jsonPath("$.revisions[0].decidedBy").value(f.checker.userId().toString()));

        assertThat(audit(f, requestId)).containsExactly("PURCHASE_REQUEST_SUBMITTED", "PURCHASE_REQUEST_APPROVED");
        assertThat(events(f, requestId)).containsExactly(
                "treasury.purchase-request.submitted", "treasury.purchase-request.approved");
    }

    // AC 2: a rejected request returns to draft as a new revision.
    @Test
    void aRejectionReturnsTheRequestToDraftAsTheNextRevision() throws Exception {
        Fixture f = fixture();
        UUID requestId = id(read(raise(f, f.treasurer, "raise-reject").andExpect(status().isCreated())));
        List<UUID> quotations = threeQuotations(f, requestId);
        select(f, requestId, quotations.get(0));
        submit(f, f.secretary, requestId, version(f, requestId), "submit-r1").andExpect(status().isOk());
        UUID firstRound = roundOf(f, requestId, 1);

        // The treasurer raised it and the secretary submitted it: neither decides.
        decide(f.treasurer, firstRound, "REJECT", roundVersion(f, firstRound), "No", "creator")
                .andExpect(status().isConflict());
        decide(f.secretary, firstRound, "REJECT", roundVersion(f, firstRound), "No", "submitter")
                .andExpect(status().isConflict());
        decide(f.checker, firstRound, "REJECT", roundVersion(f, firstRound), null, "no-reason")
                .andExpect(status().isBadRequest());
        decide(f.checker, firstRound, "REJECT", roundVersion(f, firstRound), "Get a quote with a warranty", "reject")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        JsonNode back = read(perform(get("/api/v1/purchase-requests/{id}", requestId), f.treasurer)
                .andExpect(status().isOk()));
        assertThat(back.get("status").asString()).isEqualTo("DRAFT");
        assertThat(back.get("revision").asInt()).isEqualTo(2);
        assertThat(back.get("revisions").get(0).get("outcome").asString()).isEqualTo("REJECTED");
        assertThat(back.get("revisions").get(0).get("decisionReason").asString()).isEqualTo("Get a quote with a warranty");

        // The draft is editable again; the next submission is revision 2 with a new round.
        select(f, requestId, quotations.get(0), "SHORTLISTED");
        select(f, requestId, quotations.get(2));
        submit(f, f.secretary, requestId, version(f, requestId), "submit-r2").andExpect(status().isOk())
                .andExpect(jsonPath("$.revisions.length()").value(2))
                .andExpect(jsonPath("$.revisions[1].revision").value(2))
                .andExpect(jsonPath("$.revisions[1].outcome").value("PENDING"));
        UUID secondRound = roundOf(f, requestId, 2);
        assertThat(secondRound).isNotEqualTo(firstRound);
        // Revision 1 keeps what it froze.
        JsonNode first = read(perform(get("/api/v1/purchase-requests/{id}/revisions/1", requestId), f.treasurer)
                .andExpect(status().isOk()));
        assertThat(first.get("selectedQuotationId").asString()).isEqualTo(quotations.get(0).toString());
        assertThat(first.get("outcome").asString()).isEqualTo("REJECTED");
        assertThat(audit(f, requestId)).containsExactly(
                "PURCHASE_REQUEST_SUBMITTED", "PURCHASE_REQUEST_RETURNED", "PURCHASE_REQUEST_SUBMITTED");
    }

    // AC 2: cancellation is guarded.
    @Test
    void cancellationNeedsAReasonAndTheCurrentVersionAndClosesTheRound() throws Exception {
        Fixture f = fixture();
        UUID requestId = id(read(raise(f, f.treasurer, "raise-cancel").andExpect(status().isCreated())));
        List<UUID> quotations = threeQuotations(f, requestId);
        select(f, requestId, quotations.get(2));
        submit(f, f.treasurer, requestId, version(f, requestId), "submit-cancel").andExpect(status().isOk());
        UUID roundId = roundOf(f, requestId, 1);
        long version = version(f, requestId);

        cancel(f, requestId, version, " ", "cancel-blank").andExpect(status().isBadRequest());
        cancel(f, requestId, version - 1, "Repaired under warranty", "cancel-stale").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        perform(post("/api/v1/purchase-requests/{id}/cancel", requestId).header("Idempotency-Key", "cancel-cm")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":" + version + ",\"reason\":\"x\"}"), f.checker)
                .andExpect(status().isForbidden());
        cancel(f, requestId, version, "Repaired under warranty", "cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.revisions[0].outcome").value("CANCELLED"));
        // A retry with the same key replays; another attempt is refused.
        cancel(f, requestId, version, "Repaired under warranty", "cancel").andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        cancel(f, requestId, version(f, requestId), "Again", "cancel-again").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST"));
        assertThat(fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select status from approval_round where id = ?", String.class, roundId))).isEqualTo("CLOSED");
        assertThat(audit(f, requestId)).containsExactly("PURCHASE_REQUEST_SUBMITTED", "PURCHASE_REQUEST_CANCELLED");
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update purchase_request set status = 'DRAFT' where id = ?", requestId)))
                .isInstanceOf(DataAccessException.class);

        // A draft can be cancelled too; an approved one is covered by the transition guard.
        UUID draft = id(read(raise(f, f.accountant, "raise-draft-cancel").andExpect(status().isCreated())));
        cancel(f, draft, version(f, draft), "Not needed", "cancel-draft").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void submissionNeedsTheSocietysMinimumOfDocumentedQuotationsAndOneSelection() throws Exception {
        Fixture f = fixture();
        UUID requestId = id(read(raise(f, f.treasurer, "raise-min").andExpect(status().isCreated())));
        UUID first = id(read(recordQuotation(f, requestId, f.vendors.get(0), document(f.treasurer), "min-q1")
                .andExpect(status().isCreated())));
        UUID second = id(read(recordQuotation(f, requestId, f.vendors.get(1), null, "min-q2")
                .andExpect(status().isCreated())));
        select(f, requestId, first);

        submit(f, f.treasurer, requestId, version(f, requestId), "min-1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("at least 3")));

        // The secretary lowers the society's minimum to 2.
        perform(put("/api/v1/society/settings/procurement.min_quotations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":2,\"expectedVersion\":0}"), f.secretary).andExpect(status().isOk());
        submit(f, f.treasurer, requestId, version(f, requestId), "min-2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("document")));

        // A second selection is refused; the document is added to the second quotation.
        select(f, requestId, second, "SELECTED", 409);
        JsonNode updated = read(perform(put("/api/v1/purchase-requests/{id}/quotations/{q}", requestId, second)
                .contentType(MediaType.APPLICATION_JSON)
                .content(quotationBody(null, document(f.treasurer), quotationVersion(f, second))), f.treasurer)
                .andExpect(status().isOk()));
        assertThat(updated.get("version").asLong()).isGreaterThan(0);

        submit(f, f.treasurer, requestId, version(f, requestId), "min-3").andExpect(status().isOk());
        JsonNode revision = read(perform(get("/api/v1/purchase-requests/{id}/revisions/1", requestId), f.treasurer)
                .andExpect(status().isOk()));
        assertThat(revision.get("minQuotations").asInt()).isEqualTo(2);
        assertThat(revision.get("minQuotationsSettingVersion").asLong()).isEqualTo(1);
        assertThat(revision.get("quotationCount").asInt()).isEqualTo(2);
    }

    // Review of #98: an edit of a quoted draft never makes a quotation price another item. Lines keep
    // their ids; a removed or changed line sends the quotations pricing it back for reconfirmation.
    @Test
    void editingAQuotedDraftKeepsLineIdentitiesAndAsksForReconfirmation() throws Exception {
        Fixture f = fixture();
        JsonNode raised = read(raise(f, f.treasurer, "raise-edit").andExpect(status().isCreated()));
        UUID requestId = id(raised);
        UUID pump = UUID.fromString(raised.get("lines").get(0).get("id").asString());
        UUID installation = UUID.fromString(raised.get("lines").get(1).get("id").asString());
        UUID first = id(read(recordQuotation(f, requestId, f.vendors.get(0), document(f.treasurer), "edit-q0")
                .andExpect(status().isCreated())));
        UUID second = id(read(recordQuotation(f, requestId, f.vendors.get(1), document(f.treasurer), "edit-q1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.lines[0].requestLineId").value(pump.toString()))));
        UUID third = id(read(perform(post("/api/v1/purchase-requests/{id}/quotations", requestId)
                .header("Idempotency-Key", "edit-q2").contentType(MediaType.APPLICATION_JSON)
                .content(installationQuotation("\"vendorId\": \"" + f.vendors.get(2) + "\"", installation,
                        document(f.treasurer))), f.treasurer)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.lines[0].requestLineNo").value(2))));
        select(f, requestId, second);

        // Reordering alone keeps every mapping: the pump line moves to position 2 and keeps its id.
        editLines(f, requestId, line(installation, "Installation", "1.5", 250_000),
                line(pump, "1.5 HP monoblock pump", "1", 1_850_000))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines[0].id").value(installation.toString()))
                .andExpect(jsonPath("$.lines[1].id").value(pump.toString()));
        JsonNode reordered = quotationsOf(f, requestId);
        for (JsonNode quotation : reordered.get("items")) {
            assertThat(quotation.get("needsReconfirmation").asBoolean()).as("reorder only").isFalse();
        }
        JsonNode secondAfter = find(reordered, second);
        assertThat(secondAfter.get("lines").get(0).get("requestLineId").asString()).isEqualTo(pump.toString());
        assertThat(secondAfter.get("lines").get(0).get("requestLineNo").asInt()).isEqualTo(2);

        // Changing the pump's quantity sends both pump quotations back; the installation one stands.
        editLines(f, requestId, line(installation, "Installation", "1.5", 250_000),
                line(pump, "1.5 HP monoblock pump", "2", 1_850_000)).andExpect(status().isOk());
        JsonNode changed = quotationsOf(f, requestId);
        assertThat(find(changed, first).get("needsReconfirmation").asBoolean()).isTrue();
        assertThat(find(changed, second).get("needsReconfirmation").asBoolean()).isTrue();
        assertThat(find(changed, third).get("needsReconfirmation").asBoolean()).isFalse();

        // Submission is refused while the selection waits, and a flagged quotation cannot be selected.
        submit(f, f.treasurer, requestId, version(f, requestId), "edit-submit-1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("reconfirm")));
        select(f, requestId, second, "SHORTLISTED");
        select(f, requestId, first, "SELECTED", 409);
        reconfirm(f, requestId, second).andExpect(status().isOk())
                .andExpect(jsonPath("$.needsReconfirmation").value(false));
        select(f, requestId, second);
        // Only two quotations count while the first still waits, below the minimum of three.
        submit(f, f.treasurer, requestId, version(f, requestId), "edit-submit-2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("this request has 2")));
        reconfirm(f, requestId, first).andExpect(status().isOk());
        submit(f, f.treasurer, requestId, version(f, requestId), "edit-submit-3").andExpect(status().isOk());
        JsonNode terms = read(perform(get("/api/v1/purchase-requests/{id}/revisions/1", requestId), f.treasurer)
                .andExpect(status().isOk())).get("terms");
        assertThat(terms.get("lines").get(1).get("lineId").asString()).isEqualTo(pump.toString());
        assertThat(terms.get("lines").get(1).get("qty").asString()).isEqualTo("2.000");
        assertThat(terms.get("quotations").get(1).get("lines").get(0).get("requestLineId").asString())
                .isEqualTo(pump.toString());
    }

    @Test
    void removingAQuotedLineNeedsTheQuotationsLinesUpdatedBeforeItCounts() throws Exception {
        Fixture f = fixture();
        JsonNode raised = read(raise(f, f.treasurer, "raise-remove").andExpect(status().isCreated()));
        UUID requestId = id(raised);
        UUID pump = UUID.fromString(raised.get("lines").get(0).get("id").asString());
        UUID installation = UUID.fromString(raised.get("lines").get(1).get("id").asString());
        List<UUID> quotations = threeQuotations(f, requestId);
        UUID installer = quotations.get(2);
        perform(put("/api/v1/purchase-requests/{id}/quotations/{q}", requestId, installer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(installationQuotation("\"expectedVersion\": " + quotationVersion(f, installer), installation,
                        null)), f.treasurer).andExpect(status().isOk());
        select(f, requestId, installer);

        // An id that is not a current line of this request is refused.
        editLines(f, requestId, line(UUID.randomUUID(), "Pump", "1", 1)).andExpect(status().isBadRequest());
        // The installation line is removed: it is kept as removed, never deleted, and its quotation waits.
        editLines(f, requestId, line(pump, "1.5 HP monoblock pump", "1", 1_850_000)).andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.estimatedMinor").value(1_850_000));
        assertThat(fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select removed_at is not null from purchase_request_line where id = ?", Boolean.class, installation)))
                .isTrue();
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "delete from purchase_request_line where id = ?", pump))).isInstanceOf(DataAccessException.class);
        JsonNode listed = quotationsOf(f, requestId);
        JsonNode waiting = find(listed, installer);
        assertThat(waiting.get("needsReconfirmation").asBoolean()).isTrue();
        assertThat(waiting.get("lines").get(0).get("requestLineNo").isNull()).isTrue();
        assertThat(find(listed, quotations.get(0)).get("needsReconfirmation").asBoolean()).isFalse();
        submit(f, f.treasurer, requestId, version(f, requestId), "remove-submit-1").andExpect(status().isConflict());

        // Reconfirming cannot keep a price for a removed line; the quotation's lines must be updated.
        reconfirm(f, requestId, installer).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("update its lines")));
        perform(put("/api/v1/purchase-requests/{id}/quotations/{q}", requestId, installer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(installationQuotation("\"expectedVersion\": " + quotationVersion(f, installer), installation,
                        null)), f.treasurer).andExpect(status().isBadRequest());
        perform(put("/api/v1/purchase-requests/{id}/quotations/{q}", requestId, installer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(quotationBody(null, null, quotationVersion(f, installer))), f.treasurer)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.needsReconfirmation").value(false))
                .andExpect(jsonPath("$.lines[0].requestLineId").value(pump.toString()));
        // The database refuses a quoted line that prices a removed line, even below the API.
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update("""
                insert into quotation_line (tenant_id, quotation_id, line_no, request_line_id, description, qty, uom,
                    rate_minor)
                values (?, ?, 2, ?, 'Installation', 1, 'JOB', 0)
                """, f.tenant, installer, installation)))
                .hasStackTraceContaining("current line of its own request");
        submit(f, f.treasurer, requestId, version(f, requestId), "remove-submit-2").andExpect(status().isOk());
    }

    // AC 4: SOC-183 can read structured quotation rows for a request.
    @Test
    void quotationRowsAreStructuredForTheTenderComparison() throws Exception {
        Fixture f = fixture();
        UUID requestId = id(read(raise(f, f.treasurer, "raise-rows").andExpect(status().isCreated())));
        List<UUID> quotations = threeQuotations(f, requestId);

        JsonNode listed = read(perform(get("/api/v1/purchase-requests/{id}/quotations", requestId), f.checker)
                .andExpect(status().isOk()));
        assertThat(listed.get("items")).hasSize(3);
        assertThat(listed.get("nextCursor").isNull()).isTrue();
        JsonNode line = listed.get("items").get(0).get("lines").get(0);
        assertThat(line.get("requestLineNo").asInt()).isEqualTo(1);
        assertThat(line.get("hsnSac").asString()).isEqualTo("8413");
        assertThat(line.get("taxableMinor").asLong()).isEqualTo(1_750_000);
        assertThat(line.get("cgstMinor").asLong()).isEqualTo(157_500);
        assertThat(line.get("lineTotalMinor").asLong()).isEqualTo(2_065_000);

        ProcurementQuotations.RequestQuotations rows = quotationRows.quotationsFor(f.tenant, requestId).orElseThrow();
        assertThat(rows.lines()).hasSize(2);
        assertThat(rows.quotations()).extracting(ProcurementQuotations.QuotationRow::quotationId)
                .containsExactlyElementsOf(quotations);
        assertThat(rows.quotations().getFirst().vendorName()).isEqualTo("pump-vendor-0");
        assertThat(rows.quotations().getFirst().hasDocument()).isTrue();
        assertThat(rows.quotations().getFirst().lines().getFirst().taxableMinor()).isEqualTo(1_750_000);
        assertThat(quotationRows.quotationsFor(fixtures.society(), requestId)).isEmpty();

        // The quotation's document is downloaded only through the quotation, with a short grant.
        JsonNode grant = read(perform(get("/api/v1/purchase-requests/{id}/quotations/{q}/document", requestId,
                quotations.getFirst()), f.auditor).andExpect(status().isOk()));
        mvc.perform(get(URI.create(grant.get("url").asString()))).andExpect(status().isOk());
    }

    // Mandatory idempotency: a repeated create makes nothing twice.
    @Test
    void repeatedCreatesWithTheSameKeyMakeNothingTwice() throws Exception {
        Fixture f = fixture();
        UUID first = id(read(raise(f, f.treasurer, "raise-same").andExpect(status().isCreated())));
        UUID again = id(read(raise(f, f.treasurer, "raise-same").andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))));
        assertThat(again).isEqualTo(first);
        assertThat(fixtures.count(f.tenant, "purchase_request", "true")).isEqualTo(1);

        UUID document = document(f.treasurer);
        UUID quotation = id(read(recordQuotation(f, first, f.vendors.get(0), document, "quote-same")
                .andExpect(status().isCreated())));
        assertThat(id(read(recordQuotation(f, first, f.vendors.get(0), document, "quote-same")
                .andExpect(status().isCreated())))).isEqualTo(quotation);
        recordQuotation(f, first, f.vendors.get(1), document, "quote-same").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        // One quotation per vendor per request.
        recordQuotation(f, first, f.vendors.get(0), null, "quote-other-key").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        assertThat(fixtures.count(f.tenant, "quotation", "request_id = ?", first)).isEqualTo(1);
    }

    @Test
    void rolesAndTheDatabaseKeepRequestsConsistent() throws Exception {
        Fixture f = fixture();
        Member manager = fixtures.member(f.tenant, "FACILITY_MANAGER");
        raise(f, manager, "fm").andExpect(status().isForbidden());
        raise(f, f.checker, "cm").andExpect(status().isForbidden());
        perform(get("/api/v1/purchase-requests"), manager).andExpect(status().isForbidden());
        UUID requestId = id(read(raise(f, f.accountant, "raise-acc").andExpect(status().isCreated())));
        perform(get("/api/v1/purchase-requests?status=DRAFT"), f.checker).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(requestId.toString()));

        // A quotation's header must match its lines at commit.
        UUID quotation = id(read(recordQuotation(f, requestId, f.vendors.get(0), null, "db-q")
                .andExpect(status().isCreated())));
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update quotation set amount_minor = amount_minor + 1 where id = ?", quotation)))
                .isInstanceOf(DataAccessException.class);
        // A request's estimate must match its lines too.
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update purchase_request set estimated_minor = 1 where id = ?", requestId)))
                .isInstanceOf(DataAccessException.class);
        // A line priced with both intra- and inter-state GST is refused.
        perform(put("/api/v1/purchase-requests/{id}/quotations/{q}", requestId, quotation)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"expectedVersion": %d, "quoteDate": "2026-12-20",
                         "lines": [{"description": "Pump", "qty": 1, "uom": "NOS", "rateMinor": 100,
                                    "discountMinor": 0, "cgstMinor": 9, "sgstMinor": 9, "igstMinor": 18}]}
                        """.formatted(quotationVersion(f, quotation))), f.accountant)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-PURCHASE-REQUEST"));
    }

    // Mandatory tenancy: society B can neither read nor write society A's requests and quotations.
    @Test
    void requestsAndQuotationsStayInTheirSociety() throws Exception {
        Fixture a = fixture();
        Fixture b = fixture();
        UUID requestId = id(read(raise(a, a.treasurer, "raise-a").andExpect(status().isCreated())));
        List<UUID> quotations = threeQuotations(a, requestId);
        select(a, requestId, quotations.getFirst());
        submit(a, a.treasurer, requestId, version(a, requestId), "submit-a").andExpect(status().isOk());

        perform(get("/api/v1/purchase-requests/{id}", requestId), b.treasurer).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PURCHASE-REQUEST"));
        perform(get("/api/v1/purchase-requests/{id}/quotations", requestId), b.treasurer)
                .andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-requests/{id}/revisions/1", requestId), b.treasurer)
                .andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-requests/{id}/quotations/{q}/document", requestId, quotations.getFirst()),
                b.treasurer).andExpect(status().isNotFound());
        recordQuotation(b, requestId, b.vendors.get(0), null, "b-quote").andExpect(status().isNotFound());
        cancel(b, requestId, version(a, requestId), "Not ours", "b-cancel").andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-requests"), b.treasurer).andExpect(jsonPath("$.items").isEmpty());
        decide(b.checker, roundOf(a, requestId, 1), "APPROVE", 1, null, "b-decide").andExpect(status().isNotFound());

        for (String table : List.of("purchase_request", "purchase_request_line", "quotation", "quotation_line",
                "purchase_request_revision")) {
            assertThat(fixtures.count(b.tenant, table, "tenant_id = ?", a.tenant)).as(table).isZero();
            assertThat(fixtures.count(a.tenant, table, "tenant_id = ?", a.tenant)).as(table).isPositive();
            assertThat(fixtures.count(null, table, "true")).as(table + " with no society").isZero();
        }
        assertThat(fixtures.inTenant(b.tenant, () -> jdbc.update(
                "update purchase_request set title = 'x' where id = ?", requestId))).isZero();
        assertThatThrownBy(() -> fixtures.inTenant(b.tenant, () -> jdbc.update("""
                insert into purchase_request (tenant_id, id, number, title, kind, priority, estimated_minor, created_by)
                values (?, ?, 99, 'x', 'GOODS', 'LOW', 0, ?)
                """, a.tenant, UUID.randomUUID(), b.treasurer.userId())))
                .isInstanceOf(DataAccessException.class);
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private record Fixture(UUID tenant, Member treasurer, Member secretary, Member accountant, Member checker,
            Member auditor, List<UUID> vendors, UUID extraVendor) {}

    private Fixture fixture() {
        UUID tenant = fixtures.society();
        List<UUID> vendors = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            int number = index;
            vendors.add(fixtures.inTenant(tenant, () ->
                    VendorTestData.vendorWithBankAccount(jdbc, tenant, "pump-vendor-" + number)));
        }
        UUID extra = fixtures.inTenant(tenant, () -> VendorTestData.vendorWithBankAccount(jdbc, tenant, "late-vendor"));
        return new Fixture(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"),
                fixtures.member(tenant, "ACCOUNTANT"), fixtures.member(tenant, "COMMITTEE_MEMBER"),
                fixtures.member(tenant, "AUDITOR"), vendors, extra);
    }

    private ResultActions raise(Fixture f, Member maker, String key) throws Exception {
        return perform(post("/api/v1/purchase-requests").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"title": "Replace terrace water pump", "kind": "GOODS", "priority": "HIGH",
                         "neededBy": "2027-01-15", "description": "Pump 2 failed twice",
                         "lines": [{"description": "1.5 HP monoblock pump", "qty": 1, "uom": "NOS",
                                    "estRateMinor": 1850000, "hsnSac": "8413"},
                                   {"description": "Installation", "qty": 1.5, "uom": "JOB", "estRateMinor": 250000}]}
                        """), maker);
    }

    private static String requestBody(long expectedVersion, String title) {
        return """
                {"expectedVersion": %d, "title": "%s", "kind": "GOODS", "priority": "HIGH",
                 "lines": [{"description": "Pump", "qty": 1, "uom": "NOS", "estRateMinor": 1}]}
                """.formatted(expectedVersion, title);
    }

    private List<UUID> threeQuotations(Fixture f, UUID requestId) throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            ids.add(id(read(recordQuotation(f, requestId, f.vendors.get(index), document(f.treasurer),
                    "quote-" + requestId + "-" + index).andExpect(status().isCreated())
                    .andExpect(jsonPath("$.status").value("RECEIVED")))));
        }
        return ids;
    }

    private ResultActions recordQuotation(Fixture f, UUID requestId, UUID vendorId, UUID document, String key)
            throws Exception {
        return perform(post("/api/v1/purchase-requests/{id}/quotations", requestId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(quotationBody(vendorId, document, null)), f.treasurer);
    }

    private static String quotationBody(UUID vendorId, UUID document, Long expectedVersion) {
        String head = vendorId != null ? "\"vendorId\": \"" + vendorId + "\"," : "\"expectedVersion\": " + expectedVersion + ",";
        return """
                {%s "vendorQuoteRef": "Q-4471", "quoteDate": "2026-12-20", "validUntil": "2099-01-19",
                 "paymentTerms": "50%% advance", "deliveryTerms": "7 days", "documentId": %s,
                 "lines": [{"requestLineNo": 1, "description": "1.5 HP monoblock pump", "hsnSac": "8413", "qty": 1,
                            "uom": "NOS", "rateMinor": 1800000, "discountMinor": 50000, "cgstMinor": 157500,
                            "sgstMinor": 157500, "igstMinor": 0}]}
                """.formatted(head, document == null ? "null" : "\"" + document + "\"");
    }

    private static String installationQuotation(String head, UUID installation, UUID document) {
        return """
                {%s, "quoteDate": "2026-12-20", "validUntil": "2099-01-19", "documentId": %s,
                 "lines": [{"requestLineId": "%s", "description": "Installation", "qty": 1.5, "uom": "JOB",
                            "rateMinor": 200000, "discountMinor": 0, "cgstMinor": 27000, "sgstMinor": 27000,
                            "igstMinor": 0}]}
                """.formatted(head, document == null ? "null" : "\"" + document + "\"", installation);
    }

    private static Map<String, Object> line(UUID id, String description, String qty, long estRateMinor) {
        return Map.of("id", id, "description", description, "qty", new java.math.BigDecimal(qty), "uom",
                description.startsWith("Install") ? "JOB" : "NOS", "estRateMinor", estRateMinor);
    }

    @SafeVarargs
    private ResultActions editLines(Fixture f, UUID requestId, Map<String, Object>... lines) throws Exception {
        return perform(put("/api/v1/purchase-requests/{id}", requestId).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version(f, requestId),
                        "title", "Replace terrace water pump", "kind", "GOODS", "priority", "HIGH",
                        "lines", List.of(lines)))), f.treasurer);
    }

    private ResultActions reconfirm(Fixture f, UUID requestId, UUID quotationId) throws Exception {
        return perform(post("/api/v1/purchase-requests/{id}/quotations/{q}/reconfirm", requestId, quotationId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":" + quotationVersion(f, quotationId) + "}"), f.treasurer);
    }

    private JsonNode quotationsOf(Fixture f, UUID requestId) throws Exception {
        return read(perform(get("/api/v1/purchase-requests/{id}/quotations", requestId), f.treasurer)
                .andExpect(status().isOk()));
    }

    private static JsonNode find(JsonNode list, UUID quotationId) {
        for (JsonNode item : list.get("items")) {
            if (item.get("id").asString().equals(quotationId.toString())) {
                return item;
            }
        }
        throw new AssertionError("quotation " + quotationId + " not listed");
    }

    private JsonNode select(Fixture f, UUID requestId, UUID quotationId) throws Exception {
        return select(f, requestId, quotationId, "SELECTED");
    }

    private JsonNode select(Fixture f, UUID requestId, UUID quotationId, String target) throws Exception {
        return select(f, requestId, quotationId, target, 200);
    }

    private JsonNode select(Fixture f, UUID requestId, UUID quotationId, String target, int expected) throws Exception {
        return read(perform(post("/api/v1/purchase-requests/{id}/quotations/{q}/status", requestId, quotationId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + target + "\",\"expectedVersion\":"
                        + quotationVersion(f, quotationId) + "}"), f.treasurer)
                .andExpect(status().is(expected)));
    }

    private ResultActions submit(Fixture f, Member submitter, UUID requestId, long version, String key)
            throws Exception {
        return perform(post("/api/v1/purchase-requests/{id}/submit", requestId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":" + version + "}"), submitter);
    }

    private ResultActions cancel(Fixture f, UUID requestId, long version, String reason, String key) throws Exception {
        return perform(post("/api/v1/purchase-requests/{id}/cancel", requestId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version, "reason", reason))), f.treasurer);
    }

    private ResultActions decide(Member decider, UUID roundId, String decision, long version, String reason,
            String key) throws Exception {
        return perform(post("/api/v1/approvals/{id}/decisions", roundId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + decision + "\",\"expectedVersion\":" + version + ",\"reason\":"
                        + (reason == null ? "null" : "\"" + reason + "\"") + "}"), decider);
    }

    /** An available CONTRACT file uploaded by the member. */
    private UUID document(Member member) throws Exception {
        JsonNode begun = read(perform(post("/api/v1/uploads").contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("purpose", "CONTRACT", "contentType", "application/pdf",
                        "size", PDF.length))), member).andExpect(status().isCreated()));
        mvc.perform(put(URI.create(begun.get("upload").get("url").asString()))
                .contentType(MediaType.APPLICATION_PDF).content(PDF)).andExpect(status().isNoContent());
        UUID fileId = UUID.fromString(begun.get("fileId").asString());
        perform(post("/api/v1/uploads/{id}/complete", fileId), member).andExpect(jsonPath("$.status").value("AVAILABLE"));
        return fileId;
    }

    private long version(Fixture f, UUID requestId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select version from purchase_request where id = ?", Long.class, requestId));
    }

    private long quotationVersion(Fixture f, UUID quotationId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select version from quotation where id = ?", Long.class, quotationId));
    }

    private UUID roundOf(Fixture f, UUID requestId, int revision) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select approval_round_id from purchase_request_revision where request_id = ? and revision = ?",
                UUID.class, requestId, revision));
    }

    private long roundVersion(Fixture f, UUID roundId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select version from approval_round where id = ?", Long.class, roundId));
    }

    private List<String> audit(Fixture f, UUID requestId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForList(
                "select action from audit_log where resource_type = 'purchase_request' and resource_id = ? "
                        + "order by chain_position", String.class, requestId));
    }

    private List<String> events(Fixture f, UUID requestId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForList(
                "select event_type from outbox where payload->>'requestId' = ? order by created_at, id",
                String.class, requestId.toString()));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mvc.perform(request.with(fixtures.as(member)));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
