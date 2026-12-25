package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.internal.BankAccountService;
import com.societix.treasury.internal.PayoutService;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.data.VendorContractRepository;
import com.societix.treasury.internal.VendorContractRenewalReminderJob;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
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

/** SOC-164 vendor contracts and bank signatories, the treasury records a handover pack carries. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class TreasuryRecordsIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final PayoutService payouts;
    private final BankAccountService bankAccounts;
    private final java.util.function.Function<LocalDate, VendorContractRenewalReminderJob> reminderJobOn;
    private final java.util.function.Function<java.time.Instant, VendorContractRenewalReminderJob> reminderJobAt;

    @Autowired
    TreasuryRecordsIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            PayoutService payouts,
            BankAccountService bankAccounts,
            TenantSql tenantSql,
            AccountingPeriodRepository societies,
            VendorContractRepository contracts,
            OutboxWriter outbox,
            com.societix.platform.jobs.BusinessCalendar calendar) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.payouts = payouts;
        this.bankAccounts = bankAccounts;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.reminderJobAt = instant -> new VendorContractRenewalReminderJob(tenantSql, societies, contracts, outbox,
                jsonMapper, transactionManager, calendar, java.time.Clock.fixed(instant, ZoneOffset.UTC));
        this.reminderJobOn = day -> reminderJobAt.apply(
                day.atTime(9, 0).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant());
    }

    @Test
    void aContractsRenewalReminderIsAnnouncedOnceWhenItFallsDue() throws Exception {
        Society society = society();
        // Ends 31 March 2027 with 60 days' notice: the reminder is due on 30 January 2027.
        UUID contractId = UUID.fromString(json(perform(post("/api/v1/vendor-contracts"), society.treasurer(),
                        contract(vendor(society, "Lift Care")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.renewalReminderOn").value("2027-01-30"))).get("id").asString());
        UUID terminated = UUID.fromString(json(perform(post("/api/v1/vendor-contracts"), society.treasurer(),
                        contract(vendor(society, "Pest Control")))
                .andExpect(status().isCreated())).get("id").asString());
        perform(post("/api/v1/vendor-contracts/{id}/termination", terminated), society.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(society.tenant(), "vendor_contract", terminated), "terminatedOn", "2026-12-31"))
                .andExpect(status().isOk());
        Map<String, Object> noRenewal = new HashMap<>(contract(vendor(society, "Painters")));
        noRenewal.put("renewalType", "NONE");
        noRenewal.remove("renewalNoticeDays");
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), noRenewal)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.renewalReminderOn").doesNotExist());
        String due = "event_type = 'treasury.contract.renewal-due'";

        reminderJobOn.apply(LocalDate.parse("2027-01-29")).runDueWork();
        assertThat(fixtures.count(society.tenant(), "outbox", due)).as("the day before").isZero();

        reminderJobOn.apply(LocalDate.parse("2027-01-30")).runDueWork();
        reminderJobOn.apply(LocalDate.parse("2027-01-30")).runDueWork();
        reminderJobOn.apply(LocalDate.parse("2027-02-15")).runDueWork();
        assertThat(fixtures.count(society.tenant(), "outbox", due)).as("once, however often the job runs").isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "outbox",
                        due + " AND payload->>'contractId' = ? AND payload->>'reminderOn' = '2027-01-30'",
                        contractId.toString()))
                .isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "vendor_contract_renewal_reminder", "true")).isEqualTo(1);
    }

    /** SOC-23 review: the job turns one run instant into each society's own date. */
    @Test
    void renewalRemindersFallDueOnEachSocietysOwnDate() throws Exception {
        Society kolkata = society();
        Society london = societyIn("Europe/London");
        for (Society society : List.of(kolkata, london)) {
            // Ends 31 March 2027 with 60 days' notice: the reminder is due on 30 January 2027.
            perform(post("/api/v1/vendor-contracts"), society.treasurer(), contract(vendor(society, "Lift Care")))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.renewalReminderOn").value("2027-01-30"));
        }
        String due = "event_type = 'treasury.contract.renewal-due'";

        // 02:00 on 30 January in Kolkata is still 20:30 on 29 January in London.
        reminderJobAt.apply(java.time.Instant.parse("2027-01-29T20:30:00Z")).runDueWork();
        assertThat(fixtures.count(kolkata.tenant(), "outbox", due)).as("due in Kolkata").isEqualTo(1);
        assertThat(fixtures.count(london.tenant(), "outbox", due)).as("not yet due in London").isZero();

        // 00:30 on 30 January in London.
        reminderJobAt.apply(java.time.Instant.parse("2027-01-30T00:30:00Z")).runDueWork();
        reminderJobAt.apply(java.time.Instant.parse("2027-01-30T20:30:00Z")).runDueWork();
        assertThat(fixtures.count(london.tenant(), "outbox", due)).as("once, on London's date").isEqualTo(1);
        assertThat(fixtures.count(kolkata.tenant(), "outbox", due)).isEqualTo(1);
    }

    @Test
    void futureAndOverlappingSignatoryChangesAreAppliedByEffectiveDate() throws Exception {
        Society society = society();
        LocalDate start = LocalDate.now(ZoneOffset.UTC).plusYears(1).withDayOfMonth(1);
        Member replacement = fixtures.member(society.tenant(), "OWNER");
        UUID accountId = UUID.fromString(json(perform(post("/api/v1/bank-accounts"), society.treasurer(),
                                account(society, "Scheduled fund"))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString());

        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(
                                society.secretary().membershipId().toString(), replacement.membershipId().toString()),
                        "effectiveFrom", start.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSignatoryMembershipIds.length()").value(2))
                .andExpect(jsonPath("$.currentSignatoryMembershipIds", hasItem(society.treasurer().membershipId().toString())))
                .andExpect(jsonPath("$.scheduledSignatories.length()").value(1));
        long rowsAfterFirstChange = fixtures.count(
                society.tenant(), "bank_signatory", "bank_account_id = ?", accountId);
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(
                                society.secretary().membershipId().toString(),
                                society.treasurer().membershipId().toString()),
                        "effectiveFrom", start.toString()))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("A different signatory change already takes effect on " + start));
        assertThat(fixtures.count(society.tenant(), "bank_signatory", "bank_account_id = ?", accountId))
                .isEqualTo(rowsAfterFirstChange);
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(
                                society.treasurer().membershipId().toString(), replacement.membershipId().toString()),
                        "effectiveFrom", start.plusMonths(1).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSignatoryMembershipIds", hasItem(society.secretary().membershipId().toString())))
                .andExpect(jsonPath("$.scheduledSignatories.length()").value(2));

        var account = bankAccounts.get(society.tenant(), accountId);
        assertThat(account.signatoriesInEffectOn(start.minusDays(1)))
                .extracting(signatory -> signatory.membershipId())
                .containsExactlyInAnyOrder(society.secretary().membershipId(), society.treasurer().membershipId());
        assertThat(account.signatoriesInEffectOn(start))
                .extracting(signatory -> signatory.membershipId())
                .containsExactlyInAnyOrder(society.secretary().membershipId(), replacement.membershipId());
        assertThat(account.signatoriesInEffectOn(start.plusMonths(1)))
                .extracting(signatory -> signatory.membershipId())
                .containsExactlyInAnyOrder(society.treasurer().membershipId(), replacement.membershipId());

        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(society.secretary().membershipId().toString()),
                        "effectiveFrom", start.plusDays(14).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"));
    }

    @Test
    void vendorContractsRecordTermsRenewalAndLinkToPayouts() throws Exception {
        Society society = society();
        UUID security = vendor(society, "Guard Force");
        // Another vendor with the same display name: its payouts must not count towards the contract.
        UUID lookalike = vendor(society, "Guard Force");
        JsonNode created = json(perform(post("/api/v1/vendor-contracts"), society.treasurer(), contract(security))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.vendorId").value(security.toString()))
                .andExpect(jsonPath("$.vendorReference").value("Guard Force"))
                .andExpect(jsonPath("$.renewalType").value("RENEW_ON_NOTICE"))
                .andExpect(jsonPath("$.createdByMembershipId").value(society.treasurer().membershipId().toString())));
        UUID contractId = UUID.fromString(created.get("id").asString());
        perform(post("/api/v1/vendor-contracts"), society.secretary(), contract(vendor(society, "Green Gardens")))
                .andExpect(status().isCreated());
        payouts.request(society.tenant(), society.treasurer().userId(), security, LocalDate.parse("2026-10-01"),
                10_000, 0, 0, "security-october");
        payouts.request(society.tenant(), society.treasurer().userId(), lookalike, LocalDate.parse("2026-10-01"),
                20_000, 0, 0, "lookalike-october");
        // The same vendor's pending payout from before the contract's period belongs to no contract here.
        payouts.request(society.tenant(), society.treasurer().userId(), security, LocalDate.parse("2026-03-15"),
                5_000, 0, 0, "security-before-contract");

        perform(get("/api/v1/vendor-contracts/{id}", contractId), society.auditor())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendorName").value("Guard Force Private Limited"))
                .andExpect(jsonPath("$.contractValueMinor").value(2_400_000))
                .andExpect(jsonPath("$.pendingPayoutCount").value(1))
                .andExpect(jsonPath("$.executedPayoutCount").value(0));
        perform(get("/api/v1/vendor-contracts?page=0&size=1"), society.committeeMember())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true));
        perform(get("/api/v1/vendor-contracts?size=101"), society.committeeMember())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-TREASURY-RECORD"));

        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(society.tenant(), "vendor_contract", contractId), "terminatedOn", "2026-12-31"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TERMINATED"))
                .andExpect(jsonPath("$.terminatedOn").value("2026-12-31"));
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(society.tenant(), "vendor_contract", contractId), "terminatedOn", "2026-12-31"))
                .andExpect(status().isOk());
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(society.tenant(), "vendor_contract", contractId), "terminatedOn", "2027-01-31"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-TREASURY-RECORD"));
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'treasury.contract.terminated'")).isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'treasury.contract.recorded'")).isEqualTo(2);
    }

    @Test
    void vendorContractInputIsValidatedAndRoleChecked() throws Exception {
        Society society = society();
        UUID vendorX = vendor(society, "Vendor X");
        Map<String, Object> endsBeforeStart = new HashMap<>(contract(vendorX));
        endsBeforeStart.put("endsOn", "2025-01-01");
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), endsBeforeStart)
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("The contract cannot end before it starts"));
        Map<String, Object> noticeWithoutRenewal = new HashMap<>(contract(vendorX));
        noticeWithoutRenewal.put("renewalType", "NONE");
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), noticeWithoutRenewal)
                .andExpect(status().isBadRequest());
        Map<String, Object> negativeValue = new HashMap<>(contract(vendorX));
        negativeValue.put("contractValueMinor", -1);
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), negativeValue)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        perform(post("/api/v1/vendor-contracts"), society.owner(), contract(vendorX)).andExpect(status().isForbidden());
        perform(post("/api/v1/vendor-contracts"), society.committeeMember(), contract(vendorX))
                .andExpect(status().isForbidden());
        perform(get("/api/v1/vendor-contracts"), society.owner()).andExpect(status().isForbidden());
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), contract(UUID.randomUUID()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The vendor does not exist"));
        fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                "update vendor set status = 'INACTIVE' where id = ?", vendorX));
        perform(post("/api/v1/vendor-contracts"), society.treasurer(), contract(vendorX))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The vendor is inactive"));
        assertThat(fixtures.count(society.tenant(), "vendor_contract", "true")).isZero();
    }

    @Test
    void bankAccountsHoldOnlyLastFourDigitsAndKeepSignatoryHistory() throws Exception {
        Society society = society();
        Member newSignatory = fixtures.member(society.tenant(), "OWNER");
        Member guard = fixtures.memberOfType(society.tenant(), "SECURITY_GUARD", "GUARD");
        Map<String, Object> fullNumber = new HashMap<>(account(society, "Sinking fund"));
        fullNumber.put("accountNumberLast4", "123456789012");
        perform(post("/api/v1/bank-accounts"), society.treasurer(), fullNumber)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("accountNumberLast4"));
        Map<String, Object> badIfsc = new HashMap<>(account(society, "Sinking fund"));
        badIfsc.put("ifsc", "SBIN1234");
        perform(post("/api/v1/bank-accounts"), society.treasurer(), badIfsc).andExpect(status().isBadRequest());
        Map<String, Object> guardSigns = new HashMap<>(account(society, "Sinking fund"));
        guardSigns.put("signatoryMembershipIds", List.of(guard.membershipId().toString()));
        perform(post("/api/v1/bank-accounts"), society.treasurer(), guardSigns)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Every signatory must be an approved resident member of this society"));

        UUID accountId = UUID.fromString(json(perform(post("/api/v1/bank-accounts"), society.treasurer(),
                                account(society, "Sinking fund"))
                        .andExpect(status().isCreated())
                        .andExpect(header().exists("Location"))
                        .andExpect(jsonPath("$.accountNumberLast4").value("9876"))
                        .andExpect(jsonPath("$.currentSignatoryMembershipIds.length()").value(2)))
                .get("id")
                .asString());
        perform(post("/api/v1/bank-accounts"), society.treasurer(), account(society, "Sinking fund"))
                .andExpect(status().isConflict());

        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate changeDay = today.plusDays(10);
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(society.treasurer().membershipId().toString()),
                        "effectiveFrom", today.minusDays(1).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("A signatory change cannot take effect before today"));
        assertThat(fixtures.count(society.tenant(), "bank_signatory", "bank_account_id = ?", accountId)).isEqualTo(2);
        Map<String, Object> change = Map.of(
                "signatoryMembershipIds", List.of(
                        society.secretary().membershipId().toString(), newSignatory.membershipId().toString()),
                "effectiveFrom", changeDay.toString());
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), versioned(change, fixtures.rowVersion(society.tenant(), "bank_account", accountId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSignatoryMembershipIds.length()").value(2))
                .andExpect(jsonPath("$.signatories.length()").value(3));
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), versioned(change, fixtures.rowVersion(society.tenant(), "bank_account", accountId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.signatories.length()").value(3));
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(society.tenant(), "bank_account", accountId),
                        "signatoryMembershipIds", List.of(society.treasurer().membershipId().toString()),
                        "effectiveFrom", today.plusDays(5).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(
                        "A signatory change cannot take effect before the account's latest signatory change"));
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.owner(), versioned(change, fixtures.rowVersion(society.tenant(), "bank_account", accountId)))
                .andExpect(status().isForbidden());

        assertThat(fixtures.count(society.tenant(), "bank_signatory",
                        "membership_id = ? and effective_to = ? and ended_reference = ?",
                        society.treasurer().membershipId(), changeDay, "signatory-change:" + society.secretary().membershipId()))
                .isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "bank_signatory",
                        "membership_id = ? and effective_to is null", society.secretary().membershipId()))
                .isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'treasury.bank-signatories.changed'"))
                .isEqualTo(2);
        assertThat(fixtures.count(society.tenant(), "audit_log",
                        "action = 'BANK_SIGNATORIES_CHANGED' and operation_id in (select (payload ->> 'changeId')::uuid "
                                + "from outbox where event_type = 'treasury.bank-signatories.changed')"))
                .isEqualTo(2);
        perform(get("/api/v1/bank-accounts"), society.auditor())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].ifsc").value("HDFC0000123"));
        assertThatThrownBy(() -> fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                        "update bank_signatory set effective_from = '2020-01-01' where bank_account_id = ?", accountId)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
        assertThatThrownBy(() -> fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                        "update bank_signatory set effective_to = '2027-01-01' where bank_account_id = ? "
                                + "and effective_to is not null",
                        accountId)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");
    }

    /** Mandatory tenancy test for vendor_contract, bank_account and bank_signatory (read and write). */
    @Test
    void treasuryRecordTablesIsolateSocietiesAndFailClosed() throws Exception {
        Society societyA = society();
        Society societyB = society();
        UUID vendorB = vendor(societyB, "B Security");
        UUID contractB = UUID.fromString(json(perform(post("/api/v1/vendor-contracts"), societyB.treasurer(),
                                contract(vendorB))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString());
        UUID accountB = UUID.fromString(json(perform(post("/api/v1/bank-accounts"), societyB.treasurer(),
                                account(societyB, "Operating"))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString());
        perform(post("/api/v1/vendor-contracts"), societyA.treasurer(), contract(vendor(societyA, "A Security")))
                .andExpect(status().isCreated());
        // A contract can only name a vendor of its own society.
        perform(post("/api/v1/vendor-contracts"), societyA.treasurer(), contract(vendorB))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The vendor does not exist"));
        perform(post("/api/v1/bank-accounts"), societyA.treasurer(), account(societyA, "Operating"))
                .andExpect(status().isCreated());

        for (String table : new String[] {"vendor_contract", "bank_account", "bank_signatory"}) {
            assertThat(fixtures.count(societyA.tenant(), table, "true")).as(table).isPositive();
            assertThat(fixtures.count(societyA.tenant(), table, "tenant_id = ?", societyB.tenant())).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-uuid", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update vendor_contract set status = 'TERMINATED', terminated_on = '2026-12-31' where id = ?",
                        contractB)))
                .isZero();
        assertThat(fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update bank_signatory set effective_to = '2026-12-31', ended_reference = 'cross' "
                                + "where bank_account_id = ?",
                        accountB)))
                .isZero();
        assertThatThrownBy(() -> fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "insert into bank_signatory(id, tenant_id, bank_account_id, membership_id, effective_from, "
                                + "change_reference) values (?, ?, ?, ?, '2026-01-01', 'cross')",
                        UUID.randomUUID(), societyB.tenant(), accountB, societyA.secretary().membershipId())))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");

        perform(get("/api/v1/vendor-contracts/{id}", contractB), societyA.secretary()).andExpect(status().isNotFound());
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractB), societyA.secretary(),
                        Map.of("expectedVersion", fixtures.rowVersion(societyA.tenant(), "vendor_contract", contractB), "terminatedOn", "2026-12-31"))
                .andExpect(status().isNotFound());
        perform(get("/api/v1/bank-accounts/{id}", accountB), societyA.secretary()).andExpect(status().isNotFound());
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountB), societyA.secretary(), Map.of(
                        "expectedVersion", fixtures.rowVersion(societyA.tenant(), "bank_account", accountB),
                        "signatoryMembershipIds", List.of(societyA.secretary().membershipId().toString()),
                        "effectiveFrom", "2026-12-01"))
                .andExpect(status().isNotFound());
        perform(post("/api/v1/bank-accounts"), societyA.treasurer(), Map.of(
                        "accountLabel", "Cross society",
                        "bankName", "HDFC Bank",
                        "ifsc", "HDFC0000123",
                        "accountNumberLast4", "1111",
                        "signatoryMembershipIds", List.of(societyB.secretary().membershipId().toString()),
                        "signatoriesEffectiveFrom", "2026-04-01"))
                .andExpect(status().isBadRequest());
        assertThat(fixtures.count(societyB.tenant(), "vendor_contract", "id = ? and status = 'ACTIVE'", contractB))
                .isEqualTo(1);
        assertThat(fixtures.count(societyB.tenant(), "bank_signatory", "bank_account_id = ? and effective_to is null", accountB))
                .isEqualTo(2);
    }

    @Test
    void signatoryChangesAndTerminationsRequireTheCurrentVersion() throws Exception {
        Society society = society();
        Member replacement = fixtures.member(society.tenant(), "OWNER");
        UUID accountId = UUID.fromString(json(perform(post("/api/v1/bank-accounts"), society.treasurer(),
                                account(society, "Versioned fund"))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.version").value(0)))
                .get("id")
                .asString());
        String changeDay = LocalDate.now(ZoneOffset.UTC).plusDays(10).toString();
        List<String> next = List.of(
                society.secretary().membershipId().toString(), replacement.membershipId().toString());
        int signatoryRows = fixtures.count(society.tenant(), "bank_signatory", "bank_account_id = ?", accountId);
        int signatoryEvents = fixtures.count(
                society.tenant(), "outbox", "event_type = 'treasury.bank-signatories.changed'");

        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "signatoryMembershipIds", next, "effectiveFrom", changeDay))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("expectedVersion"));
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "signatoryMembershipIds", next, "effectiveFrom", changeDay, "expectedVersion", 7))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        assertThat(fixtures.count(society.tenant(), "bank_signatory", "bank_account_id = ?", accountId))
                .isEqualTo(signatoryRows);
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'treasury.bank-signatories.changed'"))
                .isEqualTo(signatoryEvents);

        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "signatoryMembershipIds", next, "effectiveFrom", changeDay, "expectedVersion", 0))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        // A second writer who read version 0 must not replace the list the first writer just set.
        perform(put("/api/v1/bank-accounts/{id}/signatories", accountId), society.secretary(), Map.of(
                        "signatoryMembershipIds", List.of(society.treasurer().membershipId().toString()),
                        "effectiveFrom", changeDay, "expectedVersion", 0))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        assertThat(fixtures.rowVersion(society.tenant(), "bank_account", accountId)).isEqualTo(1);

        UUID contractId = UUID.fromString(json(perform(post("/api/v1/vendor-contracts"), society.treasurer(),
                        contract(vendor(society, "Versioned Lifts")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(0))).get("id").asString());
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("terminatedOn", "2026-12-31"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("expectedVersion"));
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("terminatedOn", "2026-12-31", "expectedVersion", 3))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        assertThat(fixtures.count(society.tenant(), "vendor_contract", "id = ? and status = 'ACTIVE'", contractId))
                .isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'treasury.contract.terminated'"))
                .isZero();
        perform(post("/api/v1/vendor-contracts/{id}/termination", contractId), society.secretary(),
                        Map.of("terminatedOn", "2026-12-31", "expectedVersion", 0))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TERMINATED"))
                .andExpect(jsonPath("$.version").value(1));
    }

    private Society society() {
        return societyOf(fixtures.society());
    }

    private Society societyIn(String timezone) {
        return societyOf(fixtures.society(timezone));
    }

    private Society societyOf(UUID tenant) {
        return new Society(
                tenant,
                fixtures.member(tenant, "OWNER", "SECRETARY"),
                fixtures.member(tenant, "OWNER", "TREASURER"),
                fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER"),
                fixtures.member(tenant, "AUDITOR"),
                fixtures.member(tenant, "OWNER"));
    }

    private UUID vendor(Society society, String displayName) {
        return fixtures.inTenant(society.tenant(),
                () -> VendorTestData.vendorWithBankAccount(jdbcTemplate, society.tenant(), displayName));
    }

    private Map<String, Object> contract(UUID vendorId) {
        return Map.of(
                "vendorId", vendorId.toString(),
                "scope", "24x7 security for all gates",
                "contractValueMinor", 2_400_000,
                "startsOn", "2026-04-01",
                "endsOn", "2027-03-31",
                "renewalType", "RENEW_ON_NOTICE",
                "renewalNoticeDays", 60);
    }

    private Map<String, Object> account(Society society, String label) {
        return Map.of(
                "accountLabel", label,
                "bankName", "HDFC Bank",
                "ifsc", "HDFC0000123",
                "accountNumberLast4", "9876",
                "signatoryMembershipIds", List.of(
                        society.secretary().membershipId().toString(), society.treasurer().membershipId().toString()),
                "signatoriesEffectiveFrom", "2026-04-01");
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member, Object body) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private record Society(
            UUID tenant, Member secretary, Member treasurer, Member committeeMember, Member auditor, Member owner) {}

    private static Map<String, Object> versioned(Map<String, Object> body, long version) {
        Map<String, Object> copy = new java.util.HashMap<>(body);
        copy.put("expectedVersion", version);
        return copy;
    }
}
