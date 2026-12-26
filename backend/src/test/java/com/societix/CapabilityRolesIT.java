package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.capabilities.CapabilitiesDocument;
import com.societix.platform.capabilities.CapabilityCatalog;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** SOC-51: the facility-manager and accountant roles, the generated matrix and the caller's capabilities. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CapabilityRolesIT {

    private static final Path DOCUMENT = Path.of("../docs/api/capabilities.md");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired CapabilityCatalog catalog;
    @Autowired JsonMapper jsonMapper;

    @Test
    void anAccountantDraftsMoneyCommandsButNeverApprovesOrExecutesOne() throws Exception {
        UUID society = society();
        UUID vendor = inTenant(society, () -> VendorTestData.vendorWithBankAccount(jdbc, society, "Plumber"));
        RequestPostProcessor accountant = actor(society, member(society), "ACCOUNTANT");

        String created = mvc.perform(post("/api/v1/payouts").with(accountant)
                        .header("Idempotency-Key", "accountant-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vendorId\":\"" + vendor + "\",\"payoutDate\":\"2026-11-23\",\"baseAmountMinor\":1000,"
                                + "\"gstInputTaxMinor\":0,\"tdsWithheldMinor\":0}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID payout = UUID.fromString(jsonMapper.readTree(created).get("id").stringValue());

        mvc.perform(post("/api/v1/payouts/{id}/approve", payout).with(accountant)
                        .header("Idempotency-Key", "accountant-approve").header("If-Match", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/payouts/{id}/execute", payout).with(accountant)
                        .header("Idempotency-Key", "accountant-execute").header("If-Match", "1"))
                .andExpect(status().isForbidden());
        UUID revision = inTenant(society, () -> jdbc.queryForObject(
                "SELECT id FROM vendor_bank_revision WHERE vendor_id = ?", UUID.class, vendor));
        mvc.perform(post("/api/v1/vendors/{v}/bank-revisions/{r}/approve", vendor, revision).with(accountant)
                        .header("If-Match", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/vendors").with(accountant)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/ledger/trial-balance").with(accountant).param("from", "2026-04-01").param("to", "2026-12-31"))
                .andExpect(status().isOk());
    }

    @Test
    void aFacilityManagerHasNoFinanceAccess() throws Exception {
        UUID society = society();
        RequestPostProcessor manager = actor(society, member(society), "FACILITY_MANAGER");
        mvc.perform(get("/api/v1/vendors").with(manager)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/ledger/trial-balance").with(manager).param("from", "2026-04-01").param("to", "2026-12-31"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/payouts").with(manager).header("Idempotency-Key", "fm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vendorId\":\"" + UUID.randomUUID() + "\",\"payoutDate\":\"2026-11-23\",\"baseAmountMinor\":1000,"
                                + "\"gstInputTaxMinor\":0,\"tdsWithheldMinor\":0}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void theCallersCapabilitiesMatchWhatTheServerAllows() throws Exception {
        UUID society = society();
        mvc.perform(get("/api/v1/me/capabilities").with(actor(society, member(society), "ACCOUNTANT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(Matchers.contains("ACCOUNTANT")))
                .andExpect(jsonPath("$.actions").value(Matchers.hasItems(
                        "POST /api/v1/payouts", "GET /api/v1/vendors", "POST /api/v1/vendors/{vendorId}/bank-revisions")))
                .andExpect(jsonPath("$.actions").value(Matchers.not(Matchers.hasItem("POST /api/v1/payouts/{payoutId}/approve"))))
                .andExpect(jsonPath("$.actions").value(Matchers.not(Matchers.hasItem("POST /api/v1/payouts/{payoutId}/execute"))));
        mvc.perform(get("/api/v1/me/capabilities").with(actor(society, member(society), "FACILITY_MANAGER")))
                .andExpect(jsonPath("$.actions").value(Matchers.hasItems(
                        "GET /api/v1/asset-categories", "POST /api/v1/asset-categories", "GET /api/v1/assets",
                        "POST /api/v1/assets", "PATCH /api/v1/assets/{assetId}", "POST /api/v1/assets/{assetId}/retire")))
                .andExpect(jsonPath("$.actions").value(Matchers.everyItem(Matchers.not(Matchers.anyOf(
                        Matchers.containsString("/payouts"), Matchers.containsString("/vendors"),
                        Matchers.containsString("/ledger"))))));
        mvc.perform(get("/api/v1/me/capabilities").with(actor(society, member(society), "SECRETARY")))
                .andExpect(jsonPath("$.actions").value(Matchers.hasItem("GET /api/v1/units")));
    }

    @Test
    void theMatrixKeepsMakerAndCheckerApart() {
        for (CapabilityCatalog.Capability capability : catalog.capabilities()) {
            List<Role> roles = catalog.rolesFor(capability);
            if (capability.action().endsWith("/approve") || capability.action().endsWith("/execute")) {
                assertThat(roles).as(capability.action()).doesNotContain(Role.ACCOUNTANT);
            }
            if (capability.action().contains("/payouts") || capability.action().contains("/vendors")
                    || capability.action().contains("/ledger") || capability.action().contains("/purchase-requests")
                    || capability.action().contains("/purchase-orders")) {
                assertThat(roles).as(capability.action()).doesNotContain(Role.FACILITY_MANAGER);
            }
        }
    }

    /** docs/api/capabilities.md is generated; this fails when it drifts from the annotations. */
    @Test
    void theCapabilityDocumentMatchesTheAnnotations() throws Exception {
        String generated = CapabilitiesDocument.render(catalog);
        if ("true".equals(System.getenv("SOCIETIX_CAPABILITIES_WRITE"))) {
            Files.writeString(DOCUMENT, generated, StandardCharsets.UTF_8);
        }
        assertThat(Files.readString(DOCUMENT, StandardCharsets.UTF_8))
                .as("docs/api/capabilities.md is out of date; run this test with SOCIETIX_CAPABILITIES_WRITE=true")
                .isEqualTo(generated);
    }

    private RequestPostProcessor actor(UUID society, UUID identity, String role) {
        return jwt().jwt(token -> token.subject("capability-" + identity)
                        .claim("tenantId", society.toString()).claim("userId", identity.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private UUID member(UUID society) {
        UUID identity = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                identity, "capability-" + identity, new byte[] {1});
        // StaffOnboardingIT covers how staff join; these tests only need an approved member to call as.
        inTenant(society, () -> jdbc.update("INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, "
                + "status, authorization_version) VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', 1)", UUID.randomUUID(), society, identity));
        return identity;
    }

    private UUID society() {
        // Onboarding opens the society's accounting periods (SOC-104), so payouts have one to post in.
        return onboarding.onboard(new CreateSocietyRequest("Capabilities " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
