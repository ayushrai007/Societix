package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-200 part 2: import jobs with a preview, ledger mapping and a second reviewer's commit. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class HistoryImportIT {

    private static final DateTimeFormatter TALLY = DateTimeFormatter.BASIC_ISO_DATE;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final SocietyFixtures fixtures;

    @Autowired
    HistoryImportIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    /** A society with its generated current-year periods and the accounts the sample maps to. */
    private record Society(UUID tenant, Member treasurer, Member secretary) {}

    private Society society() {
        UUID tenant = fixtures.society();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("INSERT INTO ledger_account(tenant_id, code, name, type, normal_side) VALUES "
                    + "(?, 'IMP-BANK', 'Bank', 'ASSET', 'D'), (?, 'IMP-DUES', 'Member dues', 'ASSET', 'D'), "
                    + "(?, 'IMP-INCOME', 'Maintenance income', 'INCOME', 'C')", tenant, tenant, tenant);
            return null;
        });
        return new Society(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"));
    }

    /** Dates in the current month, which the society's generated periods keep open. */
    private static LocalDate day(int dayOfMonth) {
        return LocalDate.now(ZoneId.of("Asia/Kolkata")).withDayOfMonth(dayOfMonth);
    }

    /**
     * Opening balances: Bank 1,000.00 debit and Corpus Fund 1,000.00 credit (Tally's sign: negative is a
     * debit). Vouchers: a receipt of 500.00 into the bank from A-101, a 300.00 maintenance charge to
     * A-101, and a cancelled voucher that is never posted. "Old Ledger" has no balance and no vouchers.
     */
    private static byte[] tally(LocalDate firstDate) {
        return tally(firstDate, "500.00");
    }

    private static byte[] tally(LocalDate firstDate, String receipt) {
        String first = TALLY.format(firstDate);
        String second = TALLY.format(firstDate.plusDays(1));
        return ("""
                <ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>
                 <TALLYMESSAGE><LEDGER NAME="Bank"><GUID>l-bank</GUID><PARENT>Bank Accounts</PARENT>
                  <OPENINGBALANCE>-1000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Corpus Fund"><GUID>l-corpus</GUID><PARENT>Capital Account</PARENT>
                  <OPENINGBALANCE>1000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="A-101"><GUID>l-a101</GUID><PARENT>Members Dues</PARENT></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Maintenance Charges"><GUID>l-maint</GUID><PARENT>Income</PARENT></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Old Ledger"><GUID>l-old</GUID><PARENT>Income</PARENT></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Receipt"><DATE>%1$s</DATE><GUID>v-1</GUID>
                  <NARRATION>Received from a resident</NARRATION><VOUCHERTYPENAME>Receipt</VOUCHERTYPENAME>
                  <VOUCHERNUMBER>1</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Bank</LEDGERNAME><AMOUNT>-%3$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>A-101</LEDGERNAME><AMOUNT>%3$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Journal"><DATE>%2$s</DATE><GUID>v-2</GUID>
                  <VOUCHERTYPENAME>Journal</VOUCHERTYPENAME><VOUCHERNUMBER>J-1</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>A-101</LEDGERNAME><AMOUNT>-300.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Maintenance Charges</LEDGERNAME><AMOUNT>300.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Payment"><DATE>%2$s</DATE><GUID>v-3</GUID>
                  <VOUCHERTYPENAME>Payment</VOUCHERTYPENAME><VOUCHERNUMBER>2</VOUCHERNUMBER><ISCANCELLED>Yes</ISCANCELLED>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Bank</LEDGERNAME><AMOUNT>100.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Maintenance Charges</LEDGERNAME><AMOUNT>-100.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                </REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>
                """).formatted(first, second, receipt).getBytes(StandardCharsets.UTF_8);
    }

    private static final List<Map<String, Object>> MAPPINGS = List.of(
            Map.of("sourceLedger", "Bank", "targetKind", "ACCOUNT", "accountCode", "IMP-BANK"),
            Map.of("sourceLedger", "Corpus Fund", "targetKind", "ACCOUNT", "accountCode", "3000"),
            Map.of("sourceLedger", "A-101", "targetKind", "ACCOUNT", "accountCode", "IMP-DUES"),
            Map.of("sourceLedger", "Maintenance Charges", "targetKind", "BILL_HEAD", "accountCode", "IMP-INCOME",
                    "billHead", "Maintenance"));

    private ResultActions upload(Member member, String kind, byte[] file) throws Exception {
        return mockMvc.perform(multipart("/api/v1/imports")
                .file(new MockMultipartFile("file", "export.xml", MediaType.APPLICATION_XML_VALUE, file))
                .param("kind", kind)
                .with(fixtures.as(member)));
    }

    private JsonNode created(Member member, byte[] file) throws Exception {
        return fixtures.read(upload(member, "TALLY_XML", file)
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions map(Member member, UUID job, long version, List<Map<String, Object>> mappings)
            throws Exception {
        return mockMvc.perform(put("/api/v1/imports/{id}/mappings", job)
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version, "mappings", mappings))));
    }

    private ResultActions commit(Member member, UUID job, long version, byte[] file) throws Exception {
        return mockMvc.perform(multipart("/api/v1/imports/{id}/commit", job)
                .file(new MockMultipartFile("file", "export.xml", MediaType.APPLICATION_XML_VALUE, file))
                .param("expectedVersion", String.valueOf(version))
                .with(fixtures.as(member)));
    }

    private static UUID id(JsonNode job) {
        return UUID.fromString(job.get("id").asString());
    }

    private int importedJournals(UUID tenant) {
        return fixtures.count(tenant, "ledger_transaction", "source_type = 'IMPORT_TALLY'");
    }

    @Test
    void uploadPreviewsCountsLedgersAndMappingState() throws Exception {
        Society society = society();
        byte[] file = tally(day(1));

        JsonNode job = created(society.treasurer(), file);
        assertThat(job.get("status").asString()).isEqualTo("PREVIEWED");
        assertThat(job.get("version").asLong()).isZero();
        assertThat(job.get("fileSizeBytes").asLong()).isEqualTo(file.length);
        assertThat(job.get("fileSha256").asString()).hasSize(64);
        assertThat(job.get("counts").get("ledgers").asInt()).isEqualTo(5);
        assertThat(job.get("counts").get("unmappedRequiredLedgers").asInt()).isEqualTo(4);
        assertThat(job.get("counts").get("vouchers").asInt()).isEqualTo(2);
        assertThat(job.get("counts").get("cancelledVouchers").asInt()).isEqualTo(1);
        assertThat(job.get("counts").get("errors").asInt()).isZero();
        assertThat(job.get("openingBalanceDifferenceMinor").asLong()).isZero();
        assertThat(job.get("firstDate").asString()).isEqualTo(day(1).toString());

        mockMvc.perform(get("/api/v1/imports/{id}", id(job)).with(fixtures.as(society.secretary())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ledgers.items[0].sourceLedger").value("A-101"))
                .andExpect(jsonPath("$.ledgers.items[0].required").value(true))
                .andExpect(jsonPath("$.ledgers.items[0].mapped").value(false))
                .andExpect(jsonPath("$.ledgers.items[1].sourceLedger").value("Bank"))
                .andExpect(jsonPath("$.ledgers.items[1].openingBalanceMinor").value(100_000))
                .andExpect(jsonPath("$.ledgers.items[4].sourceLedger").value("Old Ledger"))
                .andExpect(jsonPath("$.ledgers.items[4].required").value(false))
                .andExpect(jsonPath("$.ledgers.nextCursor").isEmpty())
                .andExpect(jsonPath("$.errors.items").isEmpty());

        // Cursor paging over the ledgers.
        JsonNode page = fixtures.read(mockMvc.perform(get("/api/v1/imports/{id}/ledgers", id(job))
                        .param("limit", "2").with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andReturn().getResponse().getContentAsString());
        mockMvc.perform(get("/api/v1/imports/{id}/ledgers", id(job))
                        .param("limit", "2").param("cursor", page.get("nextCursor").asString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].sourceLedger").value("Corpus Fund"));

        // A resident without a treasury role may not upload.
        upload(fixtures.member(society.tenant()), "TALLY_XML", file).andExpect(status().isForbidden());
    }

    @Test
    void uploadListsRowErrorsWithoutFieldValuesAndThoseErrorsBlockTheCommit() throws Exception {
        Society society = society();
        byte[] file = new ClassPathResource("migration/tally-unbalanced.xml").getContentAsByteArray();

        JsonNode job = created(society.treasurer(), file);
        assertThat(job.get("counts").get("errors").asInt()).isPositive();
        assertThat(job.get("errors").get("items").get(0).get("location").asString()).isNotBlank();

        mockMvc.perform(get("/api/v1/imports/{id}/errors", id(job)).param("limit", "1")
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(content().string(not(containsString("PRIVATE-NARRATION-TEXT"))));

        commit(society.secretary(), id(job), 0, file)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"));
    }

    @Test
    void mappingWithAStaleVersionIsRefused() throws Exception {
        Society society = society();
        JsonNode job = created(society.treasurer(), tally(day(1)));

        map(society.treasurer(), id(job), 0, MAPPINGS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.counts.unmappedRequiredLedgers").value(0));
        map(society.treasurer(), id(job), 0, MAPPINGS.subList(0, 1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        // An account that the society does not have is a validation error.
        map(society.treasurer(), id(job), 1, List.of(
                        Map.of("sourceLedger", "Bank", "targetKind", "ACCOUNT", "accountCode", "9999")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void commitIsRefusedWhileARequiredLedgerIsUnmapped() throws Exception {
        Society society = society();
        byte[] file = tally(day(1));
        JsonNode job = created(society.treasurer(), file);
        // A-101 has vouchers but no balance; leaving it out still blocks the commit.
        map(society.treasurer(), id(job), 0, List.of(MAPPINGS.get(0), MAPPINGS.get(1), MAPPINGS.get(3)))
                .andExpect(status().isOk());

        commit(society.secretary(), id(job), 1, file)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"));
        assertThat(importedJournals(society.tenant())).isZero();
    }

    @Test
    void commitByTheJobsCreatorIsRefused() throws Exception {
        Society society = society();
        byte[] file = tally(day(1));
        JsonNode job = created(society.treasurer(), file);
        map(society.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isOk());

        commit(society.treasurer(), id(job), 1, file)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-MAKER-CHECKER"));
        assertThat(importedJournals(society.tenant())).isZero();
    }

    @Test
    void commitWithAnotherFileIsRefused() throws Exception {
        Society society = society();
        byte[] file = tally(day(1));
        JsonNode job = created(society.treasurer(), file);
        map(society.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isOk());

        commit(society.secretary(), id(job), 1, tally(day(1), "600.00"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-IMPORT"))
                .andExpect(jsonPath("$.detail").value(containsString("SHA-256")));
        assertThat(importedJournals(society.tenant())).isZero();
    }

    @Test
    void secondReviewersCommitPostsBalancedJournalsThatMatchTheSourceAndARetryPostsNothingTwice()
            throws Exception {
        Society society = society();
        byte[] file = tally(day(1));
        JsonNode job = created(society.treasurer(), file);
        map(society.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isOk());

        commit(society.secretary(), id(job), 1, file)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andExpect(jsonPath("$.committedBy").value(society.secretary().userId().toString()))
                .andExpect(jsonPath("$.counts.postedJournals").value(3))
                .andExpect(jsonPath("$.counts.alreadyPostedJournals").value(0));

        // One opening journal and two vouchers; the cancelled voucher is not posted. Each is balanced.
        assertThat(importedJournals(society.tenant())).isEqualTo(3);
        assertThat(fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT count(*) FROM (SELECT txn_id FROM ledger_entry entry JOIN ledger_transaction txn "
                        + "ON txn.tenant_id = entry.tenant_id AND txn.id = entry.txn_id "
                        + "WHERE txn.source_type = 'IMPORT_TALLY' AND txn.entry_kind = 'ORDINARY' "
                        + "GROUP BY txn_id HAVING sum(debit_minor) = sum(credit_minor)) balanced",
                Integer.class))).isEqualTo(3);
        assertThat(fixtures.count(society.tenant(), "ledger_transaction",
                "idempotency_key = 'import:IMPORT_TALLY:opening' AND txn_date = ?", day(1))).isEqualTo(1);

        // The trial balance matches the source: opening balances plus the posted vouchers.
        Map<String, long[]> expected = Map.of(
                "IMP-BANK", new long[] {150_000, 0},
                "IMP-DUES", new long[] {30_000, 50_000},
                "3000", new long[] {0, 100_000},
                "IMP-INCOME", new long[] {0, 30_000});
        JsonNode trial = fixtures.read(mockMvc.perform(get("/api/v1/ledger/trial-balance")
                        .param("from", day(1).toString())
                        .param("to", day(1).plusDays(1).toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.totalDebitMinor").value(180_000))
                .andExpect(jsonPath("$.totalCreditMinor").value(180_000))
                .andReturn().getResponse().getContentAsString());
        Map<String, long[]> actual = new HashMap<>();
        trial.get("accounts").forEach(account -> {
            long debit = account.get("debitMinor").asLong();
            long credit = account.get("creditMinor").asLong();
            if (debit != 0 || credit != 0) {
                actual.put(account.get("code").asString(), new long[] {debit, credit});
            }
        });
        assertThat(actual).containsOnlyKeys(expected.keySet());
        expected.forEach((code, amounts) -> assertThat(actual.get(code)).as(code).containsExactly(amounts));

        // Retrying the same job is refused; nothing is posted twice.
        commit(society.secretary(), id(job), 2, file)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-IMPORT"));
        // A new job from the same file finds every source key already posted.
        JsonNode again = created(society.treasurer(), file);
        map(society.treasurer(), id(again), 0, MAPPINGS).andExpect(status().isOk());
        commit(society.secretary(), id(again), 1, file)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.postedJournals").value(0))
                .andExpect(jsonPath("$.counts.alreadyPostedJournals").value(3));
        assertThat(importedJournals(society.tenant())).isEqualTo(3);

        // A known key with different content is a conflict, never an overwrite.
        byte[] changed = tally(day(1), "600.00");
        JsonNode conflicting = created(society.treasurer(), changed);
        map(society.treasurer(), id(conflicting), 0, MAPPINGS).andExpect(status().isOk());
        commit(society.secretary(), id(conflicting), 1, changed)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("different content")));
        assertThat(importedJournals(society.tenant())).isEqualTo(3);
    }

    @Test
    void commitIsRefusedForADateWithNoOpenPeriod() throws Exception {
        Society society = society();
        // Earlier years get periods (part 3); a date after the society's latest period never does.
        LocalDate after = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT max(ends_on) + 40 FROM accounting_period", LocalDate.class));
        byte[] file = tally(after);
        JsonNode job = created(society.treasurer(), file);
        map(society.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isOk());

        commit(society.secretary(), id(job), 1, file)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("No open accounting period accepts " + after)));
        assertThat(importedJournals(society.tenant())).isZero();
    }

    @Test
    void anOverlappingImportSkipsUnchangedVouchersInAClosedPeriodAndPostsOnlyTheNewOnes() throws Exception {
        Society society = society();
        // An earlier month that joins up with the society's first generated period, as an imported year would.
        LocalDate firstPeriod = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT min(starts_on) FROM accounting_period", LocalDate.class));
        LocalDate old = firstPeriod.minusMonths(1).plusDays(1);
        long earlier = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?) RETURNING id",
                Long.class, society.tenant(), firstPeriod.minusMonths(1), firstPeriod.minusDays(1)));
        byte[] first = tally(old);
        JsonNode job = created(society.treasurer(), first);
        map(society.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isOk());
        commit(society.secretary(), id(job), 1, first)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.postedJournals").value(3));

        // Close that month the way the period close does: a second person finishes what the first started.
        // An import may still repeat its unchanged vouchers; it may not post anything new on or before its end
        // (decided 2026-12-26).
        fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                "UPDATE accounting_period SET status = 'CLOSING', closing_started_by = ?, closing_started_at = now() "
                        + "WHERE id = ?", society.treasurer().userId(), earlier));
        fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                "UPDATE accounting_period SET status = 'CLOSED', closed_by = ?, closed_at = now() WHERE id = ?",
                society.secretary().userId(), earlier));

        // The next export still holds the old vouchers, unchanged, and adds one in an open period.
        String newVoucher = """
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Receipt"><DATE>%s</DATE><GUID>v-4</GUID>
                  <VOUCHERTYPENAME>Receipt</VOUCHERTYPENAME><VOUCHERNUMBER>3</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Bank</LEDGERNAME><AMOUNT>-200.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>A-101</LEDGERNAME><AMOUNT>200.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                </REQUESTDATA>""".formatted(TALLY.format(day(1)));
        byte[] overlapping = new String(first, StandardCharsets.UTF_8)
                .replace("</REQUESTDATA>", newVoucher).getBytes(StandardCharsets.UTF_8);
        JsonNode next = created(society.treasurer(), overlapping);
        map(society.treasurer(), id(next), 0, MAPPINGS).andExpect(status().isOk());
        commit(society.secretary(), id(next), 1, overlapping)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andExpect(jsonPath("$.counts.postedJournals").value(1))
                .andExpect(jsonPath("$.counts.alreadyPostedJournals").value(3));
        assertThat(importedJournals(society.tenant())).isEqualTo(4);
        assertThat(fixtures.count(society.tenant(), "ledger_transaction",
                "idempotency_key = 'import:IMPORT_TALLY:v-4' AND txn_date = ?", day(1))).isEqualTo(1);

        // A changed voucher in the closed period is still a content conflict, and nothing is posted.
        byte[] changed = tally(old, "600.00");
        JsonNode conflicting = created(society.treasurer(), changed);
        map(society.treasurer(), id(conflicting), 0, MAPPINGS).andExpect(status().isOk());
        commit(society.secretary(), id(conflicting), 1, changed)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("different content")));
        assertThat(importedJournals(society.tenant())).isEqualTo(4);
    }

    @Test
    void anotherSocietyCannotSeeOrChangeTheJob() throws Exception {
        Society owner = society();
        Society other = society();
        byte[] file = tally(day(1));
        JsonNode job = created(owner.treasurer(), file);

        mockMvc.perform(get("/api/v1/imports/{id}", id(job)).with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/imports/{id}/errors", id(job)).with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound());
        map(other.treasurer(), id(job), 0, MAPPINGS).andExpect(status().isNotFound());
        commit(other.secretary(), id(job), 0, file).andExpect(status().isNotFound());
        for (String table : List.of("import_job", "import_ledger_mapping", "import_row_error")) {
            assertThat(fixtures.count(other.tenant(), table, "true")).as(table).isZero();
        }
        assertThat(fixtures.count(owner.tenant(), "import_job", "true")).isEqualTo(1);
        assertThat(fixtures.count(null, "import_job", "true")).isZero();
    }

    @Test
    void aSheetImportPreviewsItsLedgersFromTheRows() throws Exception {
        Society society = society();
        byte[] sheet = ("Date,Voucher Type,Voucher No,Ledger,Debit,Credit\n"
                + day(3) + ",Receipt,R-1,Bank,250.00,\n"
                + ",,,A-101,,250.00\n").getBytes(StandardCharsets.UTF_8);

        JsonNode job = fixtures.read(upload(society.treasurer(), "LEDGER_SHEET", sheet)
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        assertThat(job.get("kind").asString()).isEqualTo("LEDGER_SHEET");
        assertThat(job.get("counts").get("ledgers").asInt()).isEqualTo(2);
        assertThat(job.get("counts").get("vouchers").asInt()).isEqualTo(1);
        assertThat(job.get("counts").get("errors").asInt()).isZero();
    }
}
