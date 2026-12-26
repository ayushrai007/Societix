package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-200 part 3: earlier financial years through the import path, with the rules the product owner
 * decided on 2026-12-26 (periods in the society's mode; nothing created or posted on or before the end of a
 * CLOSED period; later files' opening balances compared and not posted, income and expense by movement since
 * the year start and the earlier years' surplus through the Profit & Loss ledger; zero-balance ledgers used
 * by vouchers mapped; year-end closing entries listed and not posted).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class HistoryImportEarlierYearsIT {

    private static final DateTimeFormatter TALLY = DateTimeFormatter.BASIC_ISO_DATE;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final SocietyOnboardingService onboarding;
    private final SocietyFixtures fixtures;

    @Autowired
    HistoryImportEarlierYearsIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.onboarding = onboarding;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    /** A society and the start of its earliest accounting period. */
    private record Society(UUID tenant, Member treasurer, Member secretary, LocalDate earliest) {

        /** 1 April of the financial year {@code back} years before the earliest period's. */
        LocalDate yearsBack(int back) {
            return earliest.minusYears(back);
        }
    }

    private Society society(String mode) {
        UUID tenant = onboarding.onboard(new CreateSocietyRequest(
                "Earlier Years Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", mode)).getId();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("INSERT INTO ledger_account(tenant_id, code, name, type, normal_side) VALUES "
                    + "(?, 'IMP-BANK', 'Bank', 'ASSET', 'D'), (?, 'IMP-DUES', 'Member dues', 'ASSET', 'D'), "
                    + "(?, 'IMP-INCOME', 'Maintenance income', 'INCOME', 'C'), "
                    + "(?, 'IMP-SURPLUS', 'Accumulated surplus', 'EQUITY', 'C')", tenant, tenant, tenant, tenant);
            return null;
        });
        if ("MANUAL".equals(mode)) {
            // A manual society has no period until it creates one; start it on 1 April of this year.
            LocalDate year = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                    "SELECT accounting_financial_year_start((now() AT TIME ZONE 'Asia/Kolkata')::date)", LocalDate.class));
            fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                    "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?)",
                    tenant, year, year.plusMonths(6).minusDays(1)));
        }
        LocalDate earliest = fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "SELECT min(starts_on) FROM accounting_period", LocalDate.class));
        assertThat(earliest.getMonthValue()).isEqualTo(4);
        assertThat(earliest.getDayOfMonth()).isEqualTo(1);
        return new Society(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"), earliest);
    }

    private Society society() {
        return society(null);
    }

    /** A Tally export: ledger masters with opening balances (Tally's sign: negative is a debit), and vouchers. */
    private static byte[] tally(Map<String, String> openings, String... vouchers) {
        StringBuilder xml = new StringBuilder("<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>\n");
        int guid = 0;
        for (Map.Entry<String, String> ledger : openings.entrySet()) {
            xml.append(" <TALLYMESSAGE><LEDGER NAME=\"").append(ledger.getKey()).append("\"><GUID>l-").append(++guid)
                    .append("</GUID><PARENT>Primary</PARENT>")
                    .append(ledger.getValue() == null ? "" : "<OPENINGBALANCE>" + ledger.getValue() + "</OPENINGBALANCE>")
                    .append("</LEDGER></TALLYMESSAGE>\n");
        }
        for (String voucher : vouchers) {
            xml.append(voucher);
        }
        return xml.append("</REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    /** One voucher moving {@code amount} rupees from the credit ledger to the debit ledger. */
    private static String voucher(String guid, String type, LocalDate date, String debit, String credit, String amount) {
        return """
                 <TALLYMESSAGE><VOUCHER VCHTYPE="%2$s"><DATE>%3$s</DATE><GUID>%1$s</GUID>
                  <NARRATION>PRIVATE-NARRATION-TEXT</NARRATION>
                  <VOUCHERTYPENAME>%2$s</VOUCHERTYPENAME><VOUCHERNUMBER>%1$s</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>%4$s</LEDGERNAME><AMOUNT>-%6$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>%5$s</LEDGERNAME><AMOUNT>%6$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                """.formatted(guid, type, TALLY.format(date), debit, credit, amount);
    }

    private static Map<String, String> openings(String... nameAndBalance) {
        Map<String, String> openings = new LinkedHashMap<>();
        for (int i = 0; i < nameAndBalance.length; i += 2) {
            openings.put(nameAndBalance[i], nameAndBalance[i + 1]);
        }
        return openings;
    }

    /**
     * The first year of history: Bank 1,000.00 Dr and Corpus Fund 1,000.00 Cr on 1 April; a 500.00 receipt
     * from A-101 on the 15th; a 300.00 maintenance charge on the 16th; and a year-end closing entry on 31
     * March that moves the year's income to "Income and Expenditure", which Societix does not post.
     */
    private static byte[] firstYear(LocalDate year) {
        return tally(openings("Bank", "-1000.00", "Corpus Fund", "1000.00", "A-101", null, "Maintenance Charges", null),
                voucher("a-1", "Receipt", year.plusDays(14), "Bank", "A-101", "500.00"),
                voucher("a-2", "Journal", year.plusDays(15), "A-101", "Maintenance Charges", "300.00"),
                voucher("a-close", "Closing Entry", year.plusYears(1).minusDays(1),
                        "Maintenance Charges", "Income and Expenditure", "300.00"));
    }

    /**
     * The next year's file, as Tally writes it: Bank 1,500.00 Dr, Corpus Fund 1,000.00 Cr and A-101 200.00 Cr
     * (unless {@code bank} and {@code corpus} say otherwise), Maintenance Charges restarted at zero, and the
     * first year's 300.00 surplus carried in the Profit & Loss ledger, here renamed "Income and Expenditure" as
     * societies do; one 100.00 receipt on the 10th.
     */
    private static byte[] nextYear(LocalDate year, String bank, String corpus) {
        return nextYear(year, bank, corpus, "Income and Expenditure");
    }

    private static byte[] nextYear(LocalDate year, String bank, String corpus, String surplusLedger) {
        return tally(openings("Bank", bank, "Corpus Fund", corpus, "A-101", "200.00", "Maintenance Charges", null,
                        surplusLedger, "300.00"),
                voucher("b-1", "Receipt", year.plusDays(9), "Bank", "A-101", "100.00"));
    }

    /** The same file with one more voucher, inserted before the end of the export. */
    private static byte[] withVoucher(byte[] file, String voucher) {
        return new String(file, StandardCharsets.UTF_8).replace("</REQUESTDATA>", voucher + "</REQUESTDATA>")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static final List<Map<String, Object>> MAPPINGS = List.of(
            Map.of("sourceLedger", "Bank", "targetKind", "ACCOUNT", "accountCode", "IMP-BANK"),
            Map.of("sourceLedger", "Corpus Fund", "targetKind", "ACCOUNT", "accountCode", "3000"),
            Map.of("sourceLedger", "A-101", "targetKind", "ACCOUNT", "accountCode", "IMP-DUES"),
            Map.of("sourceLedger", "Maintenance Charges", "targetKind", "ACCOUNT", "accountCode", "IMP-INCOME"));

    /** A later year's file also maps its Profit & Loss ledger to the surplus account. */
    private static final List<Map<String, Object>> NEXT_MAPPINGS = List.of(
            MAPPINGS.get(0), MAPPINGS.get(1), MAPPINGS.get(2), MAPPINGS.get(3),
            Map.of("sourceLedger", "Income and Expenditure", "targetKind", "ACCOUNT", "accountCode", "IMP-SURPLUS"));

    private static MockMultipartFile file(byte[] content) {
        return new MockMultipartFile("file", "export.xml", MediaType.APPLICATION_XML_VALUE, content);
    }

    private ResultActions upload(Member member, String kind, byte[] content, List<Map<String, Object>> periods)
            throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart("/api/v1/imports").file(file(content));
        if (periods != null) {
            request.file(new MockMultipartFile("periods", "", MediaType.APPLICATION_JSON_VALUE,
                    fixtures.json(periods).getBytes(StandardCharsets.UTF_8)));
        }
        return mockMvc.perform(request.param("kind", kind).with(fixtures.as(member)));
    }

    private UUID uploaded(Society society, String kind, byte[] content, List<Map<String, Object>> periods)
            throws Exception {
        JsonNode job = fixtures.read(upload(society.treasurer(), kind, content, periods)
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        return UUID.fromString(job.get("id").asString());
    }

    private void map(Society society, UUID job, long version, List<Map<String, Object>> mappings) throws Exception {
        mockMvc.perform(put("/api/v1/imports/{id}/mappings", job)
                        .with(fixtures.as(society.treasurer()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(Map.of("expectedVersion", version, "mappings", mappings))))
                .andExpect(status().isOk());
    }

    private ResultActions commit(Society society, UUID job, long version, byte[] content) throws Exception {
        return mockMvc.perform(multipart("/api/v1/imports/{id}/commit", job).file(file(content))
                .param("expectedVersion", String.valueOf(version))
                .with(fixtures.as(society.secretary())));
    }

    /** Uploads as the treasurer, maps, and has the secretary commit. */
    private JsonNode committed(Society society, byte[] content) throws Exception {
        return committed(society, content, MAPPINGS);
    }

    private JsonNode committed(Society society, byte[] content, List<Map<String, Object>> mappings) throws Exception {
        UUID job = uploaded(society, "TALLY_XML", content, null);
        map(society, job, 0, mappings);
        return fixtures.read(commit(society, job, 1, content)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode preview(Society society, UUID job) throws Exception {
        return fixtures.read(mockMvc.perform(get("/api/v1/imports/{id}", job).param("limit", "100")
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions verify(Society society, UUID job, byte[] content) throws Exception {
        return mockMvc.perform(multipart("/api/v1/imports/{id}/verifications", job).file(file(content))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .with(fixtures.as(society.treasurer())));
    }

    /** Closes every period that ends before {@code before}, in date order, as the close's two steps would. */
    private void closeBefore(Society society, LocalDate before) {
        List<Long> ids = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForList(
                "SELECT id FROM accounting_period WHERE ends_on < ? ORDER BY starts_on", Long.class, before));
        for (long id : ids) {
            fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                    "UPDATE accounting_period SET status = 'CLOSING', closing_started_by = ?, closing_started_at = now() "
                            + "WHERE id = ?", society.treasurer().userId(), id));
            fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                    "UPDATE accounting_period SET status = 'CLOSED', closed_by = ?, closed_at = now() WHERE id = ?",
                    society.secretary().userId(), id));
        }
    }

    private int periodsBefore(Society society, LocalDate date) {
        return fixtures.count(society.tenant(), "accounting_period", "starts_on < ?", date);
    }

    private int journals(Society society) {
        return fixtures.count(society.tenant(), "ledger_transaction", "source_type LIKE 'IMPORT_%'");
    }

    /** The periods before the earliest one cover every day from {@code from}, one after the other. */
    private void assertNoGapOrOverlap(Society society, LocalDate from) {
        Map<String, Object> cover = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForMap(
                """
                SELECT min(starts_on) AS first, max(ends_on) AS last, sum(ends_on - starts_on + 1) AS days,
                       bool_and(accounting_financial_year_start(starts_on) = accounting_financial_year_start(ends_on))
                           AS inside_years
                FROM accounting_period WHERE starts_on < ?
                """, society.earliest()));
        assertThat(cover.get("first")).isEqualTo(java.sql.Date.valueOf(from));
        assertThat(cover.get("last")).isEqualTo(java.sql.Date.valueOf(society.earliest().minusDays(1)));
        // With the exclusion constraint against overlaps, covering exactly this many days means no gap.
        assertThat(((Number) cover.get("days")).longValue())
                .isEqualTo(ChronoUnit.DAYS.between(from, society.earliest()));
        assertThat(cover.get("inside_years")).isEqualTo(true);
    }

    @Test
    void monthlyEarlierYearsAreCreatedWithTheirEventsAndTheirCloseWaitsForVerification() throws Exception {
        Society society = society();
        LocalDate from = society.yearsBack(2);
        byte[] content = firstYear(from);
        UUID job = uploaded(society, "TALLY_XML", content, null);

        JsonNode before = preview(society, job);
        JsonNode plan = before.get("plan");
        assertThat(plan.get("openingTreatment").asString()).isEqualTo("POSTED");
        assertThat(plan.get("openingDate").asString()).isEqualTo(from.plusDays(14).toString());
        assertThat(plan.get("earlierPeriods").get("items")).hasSize(24);
        assertThat(plan.get("earlierPeriods").get("items").get(0).get("startsOn").asString()).isEqualTo(from.toString());
        assertThat(plan.get("earlierPeriods").get("items").get(0).get("mode").asString()).isEqualTo("MONTHLY");
        assertThat(plan.path("createdPeriods").isNull() || plan.path("createdPeriods").isMissingNode()).isTrue();
        assertThat(plan.get("blockers").toString()).contains("unmapped");
        // The closing entry is listed, not counted as a voucher, and its narration is never shown.
        assertThat(before.get("counts").get("vouchers").asInt()).isEqualTo(2);
        assertThat(before.get("counts").get("yearEndClosingVouchers").asInt()).isEqualTo(1);
        JsonNode skipped = before.get("skippedVouchers").get("items").get(0);
        assertThat(skipped.get("reason").asString()).isEqualTo("YEAR_END_CLOSING");
        assertThat(skipped.get("sourceKey").asString()).isEqualTo("a-close");
        assertThat(skipped.get("voucherType").asString()).isEqualTo("Closing Entry");
        assertThat(before.toString()).doesNotContain("PRIVATE-NARRATION-TEXT");
        // "Income and Expenditure" is used only by the closing entry, so it need not be mapped.
        assertThat(before.get("counts").get("unmappedRequiredLedgers").asInt()).isEqualTo(4);

        // The planned periods page by their start date.
        JsonNode page = fixtures.read(mockMvc.perform(get("/api/v1/imports/{id}/earlier-periods", job)
                        .param("limit", "5").with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(5))
                .andReturn().getResponse().getContentAsString());
        mockMvc.perform(get("/api/v1/imports/{id}/earlier-periods", job).param("limit", "5")
                        .param("cursor", page.get("nextCursor").asString()).with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].startsOn").value(from.plusMonths(5).toString()));

        map(society, job, 0, MAPPINGS);
        assertThat(preview(society, job).get("plan").get("blockers")).isEmpty();
        JsonNode done = fixtures.read(commit(society, job, 1, content)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.createdPeriods").value(24))
                .andExpect(jsonPath("$.plan.openingTreatment").value("POSTED"))
                .andExpect(jsonPath("$.counts.postedJournals").value(3))
                .andReturn().getResponse().getContentAsString());
        assertThat(done.get("plan").get("earlierPeriods").get("items").get(0).get("periodId").isNumber()).isTrue();

        assertThat(periodsBefore(society, society.earliest())).isEqualTo(24);
        assertNoGapOrOverlap(society, from);
        assertThat(fixtures.count(society.tenant(), "accounting_period",
                "starts_on < ? AND origin = 'GENERATED' AND status = 'OPEN'", society.earliest())).isEqualTo(24);
        // The usual period events: one PERIOD_CREATED per period by the committer, one outbox event per year.
        assertThat(fixtures.count(society.tenant(), "accounting_period_event",
                "action = 'PERIOD_CREATED' AND actor_id = ? AND reason LIKE ?",
                society.secretary().userId(), "%" + job + "%")).isEqualTo(24);
        assertThat(fixtures.count(society.tenant(), "outbox",
                "event_type = 'treasury.period.created' AND payload->>'importJobId' = ?", job.toString())).isEqualTo(2);
        assertThat(fixtures.count(society.tenant(), "import_created_period", "job_id = ?", job)).isEqualTo(24);
        assertThat(fixtures.count(society.tenant(), "audit_log",
                "action = 'IMPORT_COMMITTED' AND resource_id = ?", job)).isEqualTo(1);
        // The closing entry is not in the ledger.
        assertThat(fixtures.count(society.tenant(), "ledger_transaction", "source_ref = 'a-close'")).isZero();

        // The earliest new period cannot start closing until the import is verified.
        long first = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT id FROM accounting_period WHERE starts_on = ?", Long.class, from));
        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", first)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("not verified")));
        mockMvc.perform(multipart("/api/v1/imports/{id}/verifications", job).file(file(content))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("VERIFIED"));
        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", first)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSING"));
        // Periods close in date order: the next one waits for the first.
        long second = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT id FROM accounting_period WHERE starts_on = ?", Long.class, from.plusMonths(1)));
        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", second)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isConflict());
    }

    @Test
    void annualEarlierYearsAreOnePeriodEach() throws Exception {
        Society society = society("ANNUAL");
        LocalDate from = society.yearsBack(2);
        JsonNode done = committed(society, firstYear(from));

        assertThat(done.get("plan").get("createdPeriods").asInt()).isEqualTo(2);
        assertThat(fixtures.count(society.tenant(), "accounting_period",
                "starts_on < ? AND ends_on = (starts_on + interval '1 year' - interval '1 day')::date "
                        + "AND origin = 'GENERATED'", society.earliest())).isEqualTo(2);
        assertNoGapOrOverlap(society, from);
    }

    @Test
    void manualEarlierYearsTakeTheRangesListedWithTheUploadAndMustLeaveNoGap() throws Exception {
        Society society = society("MANUAL");
        LocalDate from = society.yearsBack(2);
        byte[] content = firstYear(from);
        List<Map<String, Object>> ranges = List.of(
                Map.of("startsOn", from.toString(), "endsOn", from.plusMonths(6).minusDays(1).toString()),
                Map.of("startsOn", from.plusMonths(6).toString(), "endsOn", from.plusYears(1).minusDays(1).toString()),
                Map.of("startsOn", from.plusYears(1).toString(), "endsOn", society.earliest().minusDays(1).toString()));

        // A missing year is a gap: shown in the preview and refused at commit, with nothing created.
        UUID gap = uploaded(society, "TALLY_XML", content, ranges.subList(0, 2));
        map(society, gap, 0, MAPPINGS);
        assertThat(preview(society, gap).get("plan").get("blockers").toString()).contains("list manual periods");
        commit(society, gap, 1, content)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"))
                .andExpect(jsonPath("$.detail").value(containsString("list manual periods")));
        assertThat(periodsBefore(society, society.earliest())).isZero();
        assertThat(journals(society)).isZero();

        // Ranges that overlap, or leave a year, are refused at upload.
        upload(society.treasurer(), "TALLY_XML", content, List.of(ranges.get(1), ranges.get(0)))
                .andExpect(status().isBadRequest());
        upload(society.treasurer(), "TALLY_XML", content, List.of(Map.of(
                        "startsOn", from.toString(), "endsOn", from.plusYears(1).toString())))
                .andExpect(status().isBadRequest());

        UUID job = uploaded(society, "TALLY_XML", content, ranges);
        map(society, job, 0, MAPPINGS);
        commit(society, job, 1, content)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.createdPeriods").value(3))
                .andExpect(jsonPath("$.plan.earlierPeriods.items[1].mode").value("MANUAL"));
        assertThat(fixtures.count(society.tenant(), "accounting_period", "starts_on < ? AND origin = 'MANUAL'",
                society.earliest())).isEqualTo(3);
        assertNoGapOrOverlap(society, from);

        // A society in a generated mode takes no listed ranges.
        Society monthly = society();
        UUID listed = uploaded(monthly, "TALLY_XML", firstYear(monthly.yearsBack(2)), List.of(Map.of(
                "startsOn", monthly.yearsBack(2).toString(),
                "endsOn", monthly.yearsBack(2).plusMonths(1).minusDays(1).toString())));
        assertThat(preview(monthly, listed).get("plan").get("blockers").toString()).contains("cannot be listed");
    }

    @Test
    void aClosingPeriodBlocksEarlierPeriodsAndAClosedPeriodRefusesOnlyWhatWouldComeOnOrBeforeItsEnd()
            throws Exception {
        Society society = society();
        LocalDate month = society.earliest().minusMonths(1);
        long earlier = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?) RETURNING id",
                Long.class, society.tenant(), month, society.earliest().minusDays(1)));
        fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                "UPDATE accounting_period SET status = 'CLOSING', closing_started_by = ?, closing_started_at = now() "
                        + "WHERE id = ?", society.treasurer().userId(), earlier));

        // While a period is CLOSING, no earlier period is added: that close could then be confirmed out of order.
        byte[] older = firstYear(society.yearsBack(2));
        UUID waiting = uploaded(society, "TALLY_XML", older, null);
        map(society, waiting, 0, MAPPINGS);
        commit(society, waiting, 1, older)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("is CLOSING")));
        assertThat(periodsBefore(society, month)).isZero();

        fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                "UPDATE accounting_period SET status = 'CLOSED', closed_by = ?, closed_at = now() WHERE id = ?",
                society.secretary().userId(), earlier));
        String named = "The accounting period " + month + " to " + society.earliest().minusDays(1) + " (id " + earlier
                + ") is CLOSED";

        // Earlier periods would come before the closed period's end: shown in the preview, refused with 409.
        assertThat(preview(society, waiting).get("plan").get("blockers").toString())
                .contains(named + ", and the import would add earlier accounting periods");
        commit(society, waiting, 1, older)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"))
                .andExpect(jsonPath("$.detail").value(containsString(named)))
                .andExpect(jsonPath("$.detail").value(containsString("add earlier accounting periods")));
        assertThat(periodsBefore(society, month)).isZero();

        // A file whose entries fall inside the closed month is refused, naming the period.
        byte[] inside = firstYear(month);
        UUID reaching = uploaded(society, "TALLY_XML", inside, null);
        map(society, reaching, 0, MAPPINGS);
        JsonNode plan = preview(society, reaching).get("plan");
        assertThat(plan.get("blockers").toString()).contains(named + ", and the import would post an entry dated "
                + month.plusDays(14));
        assertThat(plan.get("notices").toString()).contains("already in the ledger unchanged");
        commit(society, reaching, 1, inside)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString(named + ", and the import would post an entry")));
        assertThat(journals(society)).isZero();

        // History after the closed month still imports.
        byte[] after = firstYear(society.earliest());
        UUID job = uploaded(society, "TALLY_XML", after, null);
        map(society, job, 0, MAPPINGS);
        JsonNode open = preview(society, job).get("plan");
        assertThat(open.get("blockers")).isEmpty();
        assertThat(open.get("notices")).isEmpty();
        commit(society, job, 1, after)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.postedJournals").value(3));
        assertThat(journals(society)).isEqualTo(3);
    }

    @Test
    void aLaterYearsFileImportsAfterTheEarlierYearIsClosedAndAFileReachingIntoThatYearIsRefused() throws Exception {
        Society society = society();
        LocalDate first = society.yearsBack(2);
        LocalDate next = society.yearsBack(1);
        byte[] firstFile = firstYear(first);
        committed(society, firstFile);
        closeBefore(society, next);
        assertThat(fixtures.count(society.tenant(), "accounting_period", "status = 'CLOSED'")).isEqualTo(12);

        // The next year's file posts after the closed year, compared on its opening date, and verifies.
        byte[] nextFile = nextYear(next, "-1500.00", "1000.00");
        UUID job = uploaded(society, "TALLY_XML", nextFile, null);
        map(society, job, 0, NEXT_MAPPINGS);
        JsonNode plan = preview(society, job).get("plan");
        assertThat(plan.get("blockers")).isEmpty();
        assertThat(plan.get("notices")).isEmpty();
        commit(society, job, 1, nextFile)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.openingTreatment").value("COMPARED"))
                .andExpect(jsonPath("$.plan.createdPeriods").value(0))
                .andExpect(jsonPath("$.counts.postedJournals").value(1));
        verify(society, job, nextFile)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("VERIFIED"));

        // The first year's export again, unchanged, still imports: every voucher is already in the ledger.
        JsonNode again = committed(society, firstFile);
        assertThat(again.get("counts").get("postedJournals").asInt()).isZero();
        assertThat(again.get("counts").get("alreadyPostedJournals").asInt()).isEqualTo(3);

        // With one more voucher inside the closed year, it is refused and names the period.
        long closed = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT id FROM accounting_period WHERE starts_on = ?", Long.class, first));
        byte[] reaching = withVoucher(firstFile, voucher("a-3", "Receipt", first.plusDays(20), "Bank", "A-101", "50.00"));
        UUID refused = uploaded(society, "TALLY_XML", reaching, null);
        map(society, refused, 0, MAPPINGS);
        assertThat(preview(society, refused).get("plan").get("notices").toString())
                .contains("CLOSED accounting period " + first + " to " + first.plusMonths(1).minusDays(1));
        commit(society, refused, 1, reaching)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"))
                .andExpect(jsonPath("$.detail").value(containsString("The accounting period " + first + " to "
                        + first.plusMonths(1).minusDays(1) + " (id " + closed + ") is CLOSED, and the import would "
                        + "post an entry dated " + first.plusDays(20))));
        assertThat(journals(society)).isEqualTo(4);
    }

    @Test
    void aLaterYearsFileComparesItsOpeningBalancesAndPostsOnlyItsVouchers() throws Exception {
        Society society = society();
        LocalDate first = society.yearsBack(2);
        LocalDate next = society.yearsBack(1);
        committed(society, firstYear(first));
        assertThat(journals(society)).isEqualTo(3);

        // Opening balances 100.00 off on Bank and Corpus Fund: shown in the preview, and they block the commit.
        byte[] wrong = nextYear(next, "-1600.00", "1100.00");
        UUID mismatched = uploaded(society, "TALLY_XML", wrong, null);
        map(society, mismatched, 0, NEXT_MAPPINGS);
        JsonNode plan = preview(society, mismatched).get("plan");
        assertThat(plan.get("openingTreatment").asString()).isEqualTo("COMPARED");
        assertThat(plan.get("openingDifferences").asInt()).isEqualTo(2);
        assertThat(plan.get("earlierYearsNetMinor").asLong()).isEqualTo(-30_000);
        assertThat(plan.get("blockers").toString()).contains("differ from the ledger");
        mockMvc.perform(get("/api/v1/imports/{id}/opening-comparison", mismatched)
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-BANK')].sourceBalanceMinor").value(hasItem(160_000)))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-BANK')].ledgerBalanceMinor").value(hasItem(150_000)))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-BANK')].differenceMinor").value(hasItem(-10_000)))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-BANK')].basis").value(hasItem("BALANCE")))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-DUES')].differenceMinor").value(hasItem(0)))
                // Income restarts at zero in Tally: compared by its movement since 1 April, which is none.
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-INCOME')]").isEmpty())
                // The first year's surplus is carried in the Profit & Loss ledger, mapped to the surplus account.
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-SURPLUS')].basis")
                        .value(hasItem("BALANCE_WITH_EARLIER_YEARS_NET")))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-SURPLUS')].sourceBalanceMinor").value(hasItem(-30_000)))
                .andExpect(jsonPath("$.items[?(@.accountCode == 'IMP-SURPLUS')].ledgerBalanceMinor").value(hasItem(-30_000)));
        commit(society, mismatched, 1, wrong)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("IMP-BANK: file 160000, ledger 150000")));
        assertThat(journals(society)).isEqualTo(3);

        // The Profit & Loss ledger must be mapped to an EQUITY surplus account: said in the preview, refused.
        byte[] right = nextYear(next, "-1500.00", "1000.00");
        UUID misplaced = uploaded(society, "TALLY_XML", right, null);
        assertThat(preview(society, misplaced).get("ledgers").get("items").toString())
                .contains("\"sourceLedger\":\"Income and Expenditure\"").contains("\"profitAndLoss\":true");
        map(society, misplaced, 0, List.of(MAPPINGS.get(0), MAPPINGS.get(1), MAPPINGS.get(2), MAPPINGS.get(3),
                Map.of("sourceLedger", "Income and Expenditure", "targetKind", "ACCOUNT", "accountCode", "IMP-INCOME")));
        assertThat(preview(society, misplaced).get("plan").get("blockers").toString())
                .contains("map it to the society's surplus account, an EQUITY account");
        commit(society, misplaced, 1, right)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("an EQUITY account")));

        // A file whose surplus ledger is not recognised as the Profit & Loss ledger cannot compare it.
        byte[] unrecognised = nextYear(next, "-1500.00", "1000.00", "Retained Earnings");
        UUID unknown = uploaded(society, "TALLY_XML", unrecognised, null);
        map(society, unknown, 0, List.of(MAPPINGS.get(0), MAPPINGS.get(1), MAPPINGS.get(2), MAPPINGS.get(3),
                Map.of("sourceLedger", "Retained Earnings", "targetKind", "ACCOUNT", "accountCode", "IMP-SURPLUS")));
        assertThat(preview(society, unknown).get("plan").get("blockers").toString())
                .contains("a net surplus of 30000 paise").contains("no ledger of the file is recognised as one");
        commit(society, unknown, 1, unrecognised)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("recognised as one")));
        assertThat(journals(society)).isEqualTo(3);

        // The right balances: the opening journal is not posted again (it would conflict with "opening").
        UUID job = uploaded(society, "TALLY_XML", right, null);
        map(society, job, 0, NEXT_MAPPINGS);
        commit(society, job, 1, right)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.openingTreatment").value("COMPARED"))
                .andExpect(jsonPath("$.plan.openingDifferences").value(0))
                .andExpect(jsonPath("$.plan.createdPeriods").value(0))
                .andExpect(jsonPath("$.counts.postedJournals").value(1))
                .andExpect(jsonPath("$.counts.alreadyPostedJournals").value(0));
        assertThat(journals(society)).isEqualTo(4);
        assertThat(fixtures.count(society.tenant(), "ledger_transaction",
                "idempotency_key = 'import:IMPORT_TALLY:opening' AND txn_date = ?", first.plusDays(14))).isEqualTo(1);
        assertThat(fixtures.count(society.tenant(), "import_job",
                "id = ? AND opening_treatment = 'COMPARED' AND opening_date = ?", job, next.plusDays(9))).isEqualTo(1);

        // Its verification compares the opening balances with the ledger, as the commit did.
        mockMvc.perform(multipart("/api/v1/imports/{id}/verifications", job).file(file(right))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.openingDate").value(next.plusDays(9).toString()));

        // A file that starts before the history already imported is refused: history goes oldest first.
        byte[] older = firstYear(society.yearsBack(3));
        UUID earlier = uploaded(society, "TALLY_XML", older, null);
        map(society, earlier, 0, MAPPINGS);
        commit(society, earlier, 1, older)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("oldest file first")));
        assertThat(periodsBefore(society, first)).isZero();
    }

    @Test
    void aRepeatedFilePostsNothingTwiceAndCreatesNoPeriodTwice() throws Exception {
        Society society = society();
        byte[] content = firstYear(society.yearsBack(1));
        committed(society, content);
        int periods = periodsBefore(society, society.earliest());

        JsonNode again = committed(society, content);
        assertThat(again.get("counts").get("postedJournals").asInt()).isZero();
        assertThat(again.get("counts").get("alreadyPostedJournals").asInt()).isEqualTo(3);
        assertThat(again.get("plan").get("createdPeriods").asInt()).isZero();
        assertThat(again.get("plan").get("openingTreatment").asString()).isEqualTo("POSTED");
        assertThat(periodsBefore(society, society.earliest())).isEqualTo(periods).isEqualTo(12);
        assertThat(journals(society)).isEqualTo(3);
    }

    @Test
    void aZeroBalanceLedgerUsedByAVoucherMustBeMappedAndASheetMarksItsClosingEntries() throws Exception {
        Society society = society();
        LocalDate day = society.yearsBack(1).plusDays(3);
        byte[] sheet = ("Date,Voucher Type,Voucher No,Ledger,Debit,Credit,Year End Closing\n"
                + day + ",Receipt,R-1,Bank,250.00,,\n"
                + ",,,A-101,,250.00,\n"
                + day.plusDays(1) + ",Journal,J-1,A-101,250.00,,Yes\n"
                + ",,,Income and Expenditure,,250.00,\n").getBytes(StandardCharsets.UTF_8);
        UUID job = uploaded(society, "LEDGER_SHEET", sheet, null);
        JsonNode before = preview(society, job);
        assertThat(before.get("counts").get("yearEndClosingVouchers").asInt()).isEqualTo(1);
        assertThat(before.get("skippedVouchers").get("items").get(0).get("sourceKey").asString())
                .isEqualTo("sheet:Journal|J-1|" + day.plusDays(1));
        assertThat(before.get("plan").get("openingTreatment").asString()).isEqualTo("NONE");

        // Both ledgers have no balance (a sheet states none), but the receipt uses them.
        map(society, job, 0, MAPPINGS.subList(0, 1));
        commit(society, job, 1, sheet)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("even when its balance is zero")));
        assertThat(journals(society)).isZero();

        map(society, job, 1, List.of(MAPPINGS.get(0), MAPPINGS.get(2)));
        commit(society, job, 2, sheet)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.postedJournals").value(1))
                .andExpect(jsonPath("$.plan.createdPeriods").value(12));
        assertThat(fixtures.count(society.tenant(), "ledger_transaction", "source_type = 'IMPORT_SHEET'")).isEqualTo(1);
    }

    @Test
    void anotherSocietySeesNoneOfItAndOnlyTheTreasuryRolesMayReadIt() throws Exception {
        Society owner = society();
        Society other = society();
        byte[] content = firstYear(owner.yearsBack(1));
        UUID job = uploaded(owner, "TALLY_XML", content, List.of());
        map(owner, job, 0, MAPPINGS);
        commit(owner, job, 1, content).andExpect(status().isOk());

        for (String path : List.of("earlier-periods", "opening-comparison", "skipped-vouchers")) {
            mockMvc.perform(get("/api/v1/imports/{id}/" + path, job).with(fixtures.as(other.treasurer())))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/api/v1/imports/{id}/" + path, job).with(fixtures.as(fixtures.member(owner.tenant()))))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/imports/{id}/" + path, job)
                            .with(fixtures.as(fixtures.member(owner.tenant(), "AUDITOR"))))
                    .andExpect(status().isOk());
        }
        upload(fixtures.member(owner.tenant(), "AUDITOR"), "TALLY_XML", content, null).andExpect(status().isForbidden());
        for (String table : List.of("import_created_period", "import_skipped_voucher", "import_manual_period")) {
            assertThat(fixtures.count(other.tenant(), table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
        }
        assertThat(fixtures.count(owner.tenant(), "import_created_period", "true")).isEqualTo(12);
        assertThat(fixtures.count(other.tenant(), "accounting_period", "starts_on < ?", other.earliest())).isZero();

        // The records are insert-only.
        assertThatThrownBy(() -> fixtures.inTenant(owner.tenant(), () -> jdbcTemplate.update(
                        "UPDATE import_skipped_voucher SET reason = 'CANCELLED'")))
                .hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> fixtures.inTenant(owner.tenant(), () -> jdbcTemplate.update(
                        "DELETE FROM import_created_period")))
                .hasStackTraceContaining("permission denied");
    }
}
