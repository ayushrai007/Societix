package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-112 acceptance coverage for the vendor master and vendor bank revisions. Contract criteria
 * (vendor_contract, renewal reminders) depend on PR #39, which has not merged.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class VendorIT {

    private static final String PAN = "ABCDE1234F";
    private static final String ACCOUNT = "50100123456789";

    private final MockMvc mockMvc;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

    @Autowired
    VendorIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** AC 1: list, create, PATCH with expectedVersion and deactivate work. */
    @Test
    void vendorEndpointsCreateListUpdateAndDeactivate() throws Exception {
        Fixture fixture = fixture();
        JsonNode created = json(createVendor(fixture, "crud-create", vendorBody("Sparkle Housekeeping LLP"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/api/v1/vendors/")))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.displayName").value("Sparkle"))
                .andExpect(jsonPath("$.pan").doesNotExist()));
        UUID vendorId = uuid(created.get("id"));

        mockMvc.perform(get("/api/v1/vendors").with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(vendorId.toString()))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(50))
                .andExpect(jsonPath("$.totalElements").value(1));
        mockMvc.perform(get("/api/v1/vendors/{id}", vendorId).with(actor(fixture.tenant(), fixture.maker(), "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.legalName").value("Sparkle Housekeeping LLP"));

        patchVendor(fixture, vendorId, """
                {"expectedVersion": 0, "displayName": "Sparkle HK", "tdsSectionDefault": "194J"}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.displayName").value("Sparkle HK"))
                .andExpect(jsonPath("$.tdsSectionDefault").value("194J"))
                .andExpect(jsonPath("$.gstin").value("27ABCDE1234F1Z5"));
        patchVendor(fixture, vendorId, """
                {"expectedVersion": 0, "displayName": "Lost update"}
                """)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/v1/vendors/{id}/deactivate", vendorId)
                            .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedVersion\": 1}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("INACTIVE"))
                    .andExpect(jsonPath("$.version").value(2));
        }
        mockMvc.perform(get("/api/v1/vendors").param("status", "ACTIVE")
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER")))
                .andExpect(jsonPath("$.totalElements").value(0));
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select display_name from vendor where id = ?", String.class, vendorId)))
                .isEqualTo("Sparkle HK");
    }

    /** AC 1: society B cannot read or change society A's vendors, through the API or in SQL. */
    @Test
    void vendorsAndBankRevisionsAreTenantIsolated() throws Exception {
        Fixture societyA = fixture();
        Fixture societyB = fixture();
        UUID vendorA = createdVendor(societyA, "isolation-a");
        UUID revisionA = proposed(societyA, vendorA, "isolation-a-bank");

        mockMvc.perform(get("/api/v1/vendors/{id}", vendorA).with(actor(societyB.tenant(), societyB.maker(), "TREASURER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-VENDOR"));
        mockMvc.perform(get("/api/v1/vendors").with(actor(societyB.tenant(), societyB.maker(), "TREASURER")))
                .andExpect(jsonPath("$.totalElements").value(0));
        patchVendor(societyB, vendorA, "{\"expectedVersion\": 0, \"displayName\": \"Hijacked\"}")
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/vendors/{id}/deactivate", vendorA)
                        .with(actor(societyB.tenant(), societyB.maker(), "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isNotFound());
        propose(societyB, vendorA, "isolation-b-bank").andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/vendors/{id}/bank-revisions/{rid}/approve", vendorA, revisionA)
                        .with(actor(societyB.tenant(), societyB.checker(), "COMMITTEE_MEMBER"))
                        .header("If-Match", "0"))
                .andExpect(status().isNotFound());

        assertThat(inTenant(societyB.tenant(), () -> jdbcTemplate.queryForObject(
                        "select count(*) from vendor_bank_revision where vendor_id = ?", Integer.class, vendorA)))
                .isZero();
        assertThatThrownBy(() -> inTenant(societyB.tenant(), () -> jdbcTemplate.update(
                        "insert into vendor (id, tenant_id, legal_name, display_name, category, created_by, "
                                + "idempotency_key) values (?, ?, 'Forged', 'Forged', 'OTHER', ?, 'forged')",
                        UUID.randomUUID(),
                        societyA.tenant(),
                        societyB.maker())))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThat(inTenant(societyA.tenant(), () -> jdbcTemplate.queryForObject(
                        "select display_name || ':' || status from vendor where id = ?", String.class, vendorA)))
                .isEqualTo("Sparkle:ACTIVE");
    }

    /** Idempotency: a repeated create or proposal returns the first result and adds no row. */
    @Test
    void creatingAVendorAndProposingABankAccountAreIdempotent() throws Exception {
        Fixture fixture = fixture();
        UUID first = uuid(json(createVendor(fixture, "idem-vendor", vendorBody("Sparkle Housekeeping LLP"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replayed"))).get("id"));
        // A client retrying after losing the first response gets the same resource URL back.
        UUID replay = uuid(json(createVendor(fixture, "idem-vendor", vendorBody("Sparkle Housekeeping LLP"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", "/api/v1/vendors/" + first))).get("id"));
        assertThat(replay).isEqualTo(first);
        // An edit after the create does not turn a replay of the original request into a conflict.
        patchVendor(fixture, first, "{\"expectedVersion\": 0, \"displayName\": \"Sparkle Services\", \"pan\": \"ZYXWV9876K\"}")
                .andExpect(status().isOk());
        createVendor(fixture, "idem-vendor", vendorBody("Sparkle Housekeeping LLP"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(first.toString()));
        createVendor(fixture, "idem-vendor", vendorBody("Sparkle Housekeeping LLP").replace("\"Sparkle\"", "\"Sparkle Services\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        createVendor(fixture, "idem-vendor", vendorBody("Another Vendor LLP"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));

        MvcResult proposal = propose(fixture, first, "idem-bank").andExpect(status().isCreated()).andReturn();
        UUID revision = uuid(jsonMapper.readTree(proposal.getResponse().getContentAsString()).get("id"));
        String revisionLocation = proposal.getResponse().getHeader("Location");
        assertThat(revisionLocation).isNotBlank().contains(revision.toString());
        propose(fixture, first, "idem-bank")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", revisionLocation))
                .andExpect(jsonPath("$.id").value(revision.toString()));
        propose(fixture, first, "idem-bank", "50100999999999")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));

        assertThat(count(fixture.tenant(), "vendor", "true")).isEqualTo(1);
        assertThat(count(fixture.tenant(), "vendor_bank_revision", "true")).isEqualTo(1);
    }

    /** AC 5: vendors store MSME Udyam and GSTIN in clear and the PAN only as ciphertext. */
    @Test
    void vendorStoresGstinUdyamAndAnEncryptedPan() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = uuid(json(createVendor(fixture, "tax-ids", vendorBody("Sparkle Housekeeping LLP"))
                .andExpect(jsonPath("$.gstin").value("27ABCDE1234F1Z5"))
                .andExpect(jsonPath("$.msmeUdyam").value("UDYAM-MH-01-0000001"))
                .andExpect(jsonPath("$.panOnFile").value(true))).get("id"));

        byte[] pan = inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                "select pan_enc from vendor where id = ?", byte[].class, vendorId));
        assertThat(pan).isNotNull().hasSizeGreaterThan(12);
        assertThat(new String(pan, StandardCharsets.ISO_8859_1)).doesNotContain(PAN);

        createVendor(fixture, "bad-gstin", vendorBody("Bad Vendor").replace("27ABCDE1234F1Z5", "NOT-A-GSTIN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-VENDOR"));
        createVendor(fixture, "same-gstin", vendorBody("Twin Vendor LLP"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
    }

    /** AC 2 and 5: a bank account is proposed, then approved by a different user only. */
    @Test
    void bankAccountNeedsApprovalByADifferentUser() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "maker-checker");
        JsonNode proposal = json(propose(fixture, vendorId, "maker-checker-bank")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andExpect(jsonPath("$.accountLast4").value("6789"))
                .andExpect(jsonPath("$.accountNumber").doesNotExist())
                .andExpect(jsonPath("$.current").value(false)));
        UUID revision = uuid(proposal.get("id"));
        byte[] account = inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                "select account_enc from vendor_bank_revision where id = ?", byte[].class, revision));
        assertThat(new String(account, StandardCharsets.ISO_8859_1)).doesNotContain(ACCOUNT);

        approveBank(fixture, vendorId, revision, fixture.maker())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-MAKER-CHECKER"));
        for (int attempt = 0; attempt < 2; attempt++) {
            approveBank(fixture, vendorId, revision, fixture.checker())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.revision.status").value("APPROVED"))
                    .andExpect(jsonPath("$.revision.current").value(true))
                    .andExpect(jsonPath("$.revision.approvedBy").value(fixture.checker().toString()));
        }
        approveBank(fixture, vendorId, revision, fixture.third())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR"));
        mockMvc.perform(get("/api/v1/vendors/{id}/bank-revisions", vendorId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER")))
                .andExpect(jsonPath("$.items.length()").value(1));
        // The proposal's Location is a readable revision, for this vendor only.
        String location = propose(fixture, vendorId, "maker-checker-bank").andReturn().getResponse().getHeader("Location");
        mockMvc.perform(get(location).with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(revision.toString()))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.accountLast4").value("6789"))
                .andExpect(jsonPath("$.accountNumber").doesNotExist());
        UUID otherVendor = createdVendor(fixture, "other-vendor");
        mockMvc.perform(get("/api/v1/vendors/{id}/bank-revisions/{rid}", otherVendor, revision)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(location).with(actor(fixture.tenant(), fixture.checker(), "OWNER")))
                .andExpect(status().isForbidden());

        // The runtime role cannot rewrite proposed bank details, and the database refuses self-approval.
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "update vendor_bank_revision set ifsc = 'ICIC0000001' where id = ?", revision)))
                .rootCause()
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "insert into vendor_bank_revision (id, tenant_id, vendor_id, account_last4, account_enc, ifsc, "
                                + "beneficiary_name, status, proposed_by, approved_by, approved_at, valid_during, "
                                + "idempotency_key) values (gen_random_uuid(), ?, ?, '0000', ?, 'HDFC0001234', 'Self', "
                                + "'APPROVED', ?, ?, now(), tstzrange(now(), NULL), 'self-approved')",
                        fixture.tenant(),
                        vendorId,
                        new byte[32],
                        fixture.maker(),
                        fixture.maker())))
                .hasMessageContaining("violates check constraint");
    }

    /** AC 2 and 3: a payout approved before a bank change goes back for a new approval. */
    @Test
    void payoutApprovedBeforeABankChangeMustBeApprovedAgain() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "rebank");
        UUID firstAccount = approvedAccount(fixture, vendorId, "rebank-first", ACCOUNT);
        JsonNode payout = json(requestPayout(fixture, vendorId, "rebank-payout")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vendorId").value(vendorId.toString()))
                .andExpect(jsonPath("$.vendorReference").value("Sparkle"))
                .andExpect(jsonPath("$.vendorBankRevisionId").doesNotExist()));
        UUID payoutId = uuid(payout.get("id"));
        approvePayout(fixture, payoutId, "rebank-approve")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorBankRevisionId").value(firstAccount.toString()));

        UUID secondAccount = proposed(fixture, vendorId, "rebank-second", "50100111122223333");
        approveBank(fixture, vendorId, secondAccount, fixture.checker())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapprovalRequiredPayoutIds[0]").value(payoutId.toString()));

        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select status || ':' || coalesce(checker_id::text, '-') || ':' "
                                + "|| coalesce(vendor_bank_revision_id::text, '-') from vendor_payout where id = ?",
                        String.class,
                        payoutId)))
                .isEqualTo("REQUESTED:-:-");
        assertThat(count(fixture.tenant(), "payout_action",
                        "payout_id = '" + payoutId + "' and action = 'APPROVAL_REVOKED'"))
                .isEqualTo(1);
        assertThat(count(fixture.tenant(), "audit_log", "action = 'PAYOUT_APPROVAL_REVOKED'")).isEqualTo(1);
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select upper_inf(valid_during) from vendor_bank_revision where id = ?",
                        Boolean.class,
                        firstAccount)))
                .isFalse();

        executePayout(fixture, payoutId, "rebank-execute-early")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("An unapproved payout cannot execute"));
        approvePayout(fixture, payoutId, "rebank-approve")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        approvePayout(fixture, payoutId, "rebank-approve-again")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.vendorBankRevisionId").value(secondAccount.toString()));
        executePayout(fixture, payoutId, "rebank-execute")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));
        assertThat(count(fixture.tenant(), "audit_log", "action = 'PAYOUT_APPROVED'")).isEqualTo(2);
    }

    /**
     * A second key that only repeated an approval cannot approve the payout again after a bank change
     * revoked that approval: K1 approves, K2 repeats it, the account changes, and K2 replayed is refused.
     */
    @Test
    void aRepeatedApprovalKeyCannotApproveAReplacementAccount() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "repeat");
        UUID firstAccount = approvedAccount(fixture, vendorId, "repeat-first", ACCOUNT);
        UUID payoutId = uuid(json(requestPayout(fixture, vendorId, "repeat-payout")
                .andExpect(status().isCreated())).get("id"));
        approvePayout(fixture, payoutId, "repeat-k1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorBankRevisionId").value(firstAccount.toString()));
        approvePayout(fixture, payoutId, "repeat-k2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorBankRevisionId").value(firstAccount.toString()));
        approvePayout(fixture, payoutId, "repeat-k2").andExpect(status().isOk());
        assertThat(count(fixture.tenant(), "payout_action",
                        "payout_id = '" + payoutId + "' and action = 'APPROVAL_REPEATED'"))
                .isEqualTo(1);

        UUID secondAccount = proposed(fixture, vendorId, "repeat-second", "50100111122223333");
        approveBank(fixture, vendorId, secondAccount, fixture.checker()).andExpect(status().isOk());

        approvePayout(fixture, payoutId, "repeat-k2")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        approvePayout(fixture, payoutId, "repeat-k1").andExpect(status().isConflict());
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select status from vendor_payout where id = ?", String.class, payoutId)))
                .isEqualTo("REQUESTED");

        approvePayout(fixture, payoutId, "repeat-k3")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorBankRevisionId").value(secondAccount.toString()));
        // Keys from the revoked approval stay refused while the new approval stands.
        approvePayout(fixture, payoutId, "repeat-k1").andExpect(status().isConflict());
        approvePayout(fixture, payoutId, "repeat-k2").andExpect(status().isConflict());
    }

    /**
     * SOC-50 review: a client that retries exactly what it sent, same key and same If-Match, gets 409
     * once a bank account change has revoked the approval, not the stored 200.
     */
    @Test
    void anExactRetryOfARevokedApprovalIsRefused() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "retry");
        approvedAccount(fixture, vendorId, "retry-first", ACCOUNT);
        UUID payoutId = uuid(json(requestPayout(fixture, vendorId, "retry-payout")
                .andExpect(status().isCreated())).get("id"));
        String k1Version = version(fixture.tenant(), "vendor_payout", payoutId);
        approvePayoutAt(fixture, payoutId, "retry-k1", k1Version).andExpect(status().isOk());
        String k2Version = version(fixture.tenant(), "vendor_payout", payoutId);
        approvePayoutAt(fixture, payoutId, "retry-k2", k2Version).andExpect(status().isOk());
        // Before any change, an exact retry still replays the stored approval.
        approvePayoutAt(fixture, payoutId, "retry-k1", k1Version)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));

        UUID secondAccount = proposed(fixture, vendorId, "retry-second", "50100111122223333");
        approveBank(fixture, vendorId, secondAccount, fixture.checker()).andExpect(status().isOk());

        approvePayoutAt(fixture, payoutId, "retry-k1", k1Version)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        approvePayoutAt(fixture, payoutId, "retry-k2", k2Version)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select status from vendor_payout where id = ?", String.class, payoutId)))
                .isEqualTo("REQUESTED");

        String k3Version = version(fixture.tenant(), "vendor_payout", payoutId);
        approvePayoutAt(fixture, payoutId, "retry-k3", k3Version)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorBankRevisionId").value(secondAccount.toString()));
        approvePayoutAt(fixture, payoutId, "retry-k1", k1Version).andExpect(status().isConflict());
        approvePayoutAt(fixture, payoutId, "retry-k3", k3Version)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.vendorBankRevisionId").value(secondAccount.toString()));
    }

    /** AC 3: payouts name a vendor; an unknown or inactive vendor, or one with no bank account, is refused. */
    @Test
    void payoutsUseTheVendorMaster() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "master");
        requestPayout(fixture, UUID.randomUUID(), "master-unknown")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The vendor does not exist"));
        UUID payoutId = uuid(json(requestPayout(fixture, vendorId, "master-payout")
                .andExpect(status().isCreated())).get("id"));
        approvePayout(fixture, payoutId, "master-approve")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The vendor has no approved bank account"));

        mockMvc.perform(post("/api/v1/vendors/{id}/deactivate", vendorId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isOk());
        requestPayout(fixture, vendorId, "master-inactive")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The vendor is inactive"));
    }

    /** A proposal made before a newer account was approved cannot silently replace that account. */
    @Test
    void anOlderProposalCannotReplaceANewerApprovedAccount() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = createdVendor(fixture, "stale");
        UUID older = proposed(fixture, vendorId, "stale-older", "50100444455556666");
        UUID newer = proposed(fixture, vendorId, "stale-newer", ACCOUNT);
        approveBank(fixture, vendorId, newer, fixture.checker()).andExpect(status().isOk());

        approveBank(fixture, vendorId, older, fixture.checker())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR"));
    }

    @Test
    void vendorEndpointsEnforceRoles() throws Exception {
        Fixture fixture = fixture();
        mockMvc.perform(post("/api/v1/vendors")
                        .with(actor(fixture.tenant(), fixture.maker(), "OWNER"))
                        .header("Idempotency-Key", "owner-denied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(vendorBody("Denied LLP")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/vendors").with(actor(fixture.tenant(), fixture.maker(), "OWNER")))
                .andExpect(status().isForbidden());
        UUID vendorId = createdVendor(fixture, "roles");
        UUID revision = proposed(fixture, vendorId, "roles-bank");
        mockMvc.perform(post("/api/v1/vendors/{id}/bank-revisions/{rid}/approve", vendorId, revision)
                        .with(actor(fixture.tenant(), fixture.checker(), "TREASURER"))
                        .header("If-Match", "0"))
                .andExpect(status().isForbidden());
    }

    private UUID createdVendor(Fixture fixture, String key) throws Exception {
        String body = vendorBody("Sparkle Housekeeping LLP").replace("27ABCDE1234F1Z5", gstin());
        return uuid(json(createVendor(fixture, key, body).andExpect(status().isCreated())).get("id"));
    }

    private UUID approvedAccount(Fixture fixture, UUID vendorId, String key, String account) throws Exception {
        UUID revision = proposed(fixture, vendorId, key, account);
        approveBank(fixture, vendorId, revision, fixture.checker()).andExpect(status().isOk());
        return revision;
    }

    private UUID proposed(Fixture fixture, UUID vendorId, String key) throws Exception {
        return proposed(fixture, vendorId, key, ACCOUNT);
    }

    private UUID proposed(Fixture fixture, UUID vendorId, String key, String account) throws Exception {
        return uuid(json(propose(fixture, vendorId, key, account).andExpect(status().isCreated())).get("id"));
    }

    private ResultActions createVendor(Fixture fixture, String key, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/vendors")
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions patchVendor(Fixture fixture, UUID vendorId, String body) throws Exception {
        return mockMvc.perform(patch("/api/v1/vendors/{id}", vendorId)
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions propose(Fixture fixture, UUID vendorId, String key) throws Exception {
        return propose(fixture, vendorId, key, ACCOUNT);
    }

    private ResultActions propose(Fixture fixture, UUID vendorId, String key, String account) throws Exception {
        return mockMvc.perform(post("/api/v1/vendors/{id}/bank-revisions", vendorId)
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"accountNumber": "%s", "ifsc": "hdfc0001234", "beneficiaryName": "Sparkle Housekeeping LLP"}
                        """.formatted(account)));
    }

    private ResultActions approveBank(Fixture fixture, UUID vendorId, UUID revision, UUID approver) throws Exception {
        return mockMvc.perform(post("/api/v1/vendors/{id}/bank-revisions/{rid}/approve", vendorId, revision)
                .with(actor(fixture.tenant(), approver, "COMMITTEE_MEMBER"))
                .header("If-Match", version(fixture.tenant(), "vendor_bank_revision", revision)));
    }

    private ResultActions requestPayout(Fixture fixture, UUID vendorId, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts")
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"vendorId": "%s", "payoutDate": "2026-11-23", "baseAmountMinor": 100000,
                         "gstInputTaxMinor": 18000, "tdsWithheldMinor": 2000}
                        """.formatted(vendorId)));
    }

    private ResultActions approvePayout(Fixture fixture, UUID payoutId, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                .with(actor(fixture.tenant(), fixture.third(), "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key)
                .header("If-Match", version(fixture.tenant(), "vendor_payout", payoutId)));
    }

    private ResultActions approvePayoutAt(Fixture fixture, UUID payoutId, String key, String ifMatch)
            throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                .with(actor(fixture.tenant(), fixture.third(), "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key)
                .header("If-Match", ifMatch));
    }

    private ResultActions executePayout(Fixture fixture, UUID payoutId, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .header("If-Match", version(fixture.tenant(), "vendor_payout", payoutId)));
    }

    private static String vendorBody(String legalName) {
        return """
                {
                  "legalName": "%s",
                  "displayName": "Sparkle",
                  "gstin": "27ABCDE1234F1Z5",
                  "pan": "%s",
                  "tdsSectionDefault": "194c",
                  "msmeUdyam": "UDYAM-MH-01-0000001",
                  "category": "housekeeping"
                }
                """.formatted(legalName, PAN);
    }

    /** A valid GSTIN that differs per call, so vendors in one test do not collide. */
    private static String gstin() {
        int digits = (int) (Math.random() * 9000) + 1000;
        return "27ABCDE" + digits + "F1Z5";
    }

    private Fixture fixture() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Vendor Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"));
        // Onboarding generates the society's accounting periods (SOC-100); add one only if it made none.
        inTenant(society.getId(), () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) select ?, '2026-04-01', '2027-03-31' "
                        + "where not exists (select 1 from accounting_period where tenant_id = ?)",
                society.getId(), society.getId()));
        return new Fixture(
                society.getId(), member(society.getId()), member(society.getId()), member(society.getId()));
    }

    /** Creates an approved society member so the SOC-12 membership filter accepts the token. */
    private UUID member(UUID tenantId) {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId,
                firebaseUid(userId),
                new byte[] {1});
        inTenant(tenantId, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, display_name, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(),
                tenantId,
                userId));
        return userId;
    }

    private static String firebaseUid(UUID userId) {
        return "vendor-it-" + userId;
    }

    private RequestPostProcessor actor(UUID tenantId, UUID userId, String role) {
        return jwt()
                .jwt(token -> token
                        .subject(firebaseUid(userId))
                        .claim("tenantId", tenantId.toString())
                        .claim("userId", userId.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private int count(UUID tenantId, String table, String predicate) {
        return inTenant(tenantId, () -> jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    /** A row's current version for If-Match, or 0 when this society cannot see it. */
    private String version(UUID tenantId, String table, UUID id) {
        return Long.toString(inTenant(tenantId, () -> jdbcTemplate.queryForList(
                        "select version from " + table + " where id = ?", Long.class, id))
                .stream().findFirst().orElse(0L));
    }

    private static UUID uuid(JsonNode node) {
        return UUID.fromString(node.asText());
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
            return work.get();
        });
    }

    private record Fixture(UUID tenant, UUID maker, UUID checker, UUID third) {}
}
