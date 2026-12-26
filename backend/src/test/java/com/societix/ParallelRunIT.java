package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-203: the parallel run. History is imported up to the cut-over date, four days ago; after it the old
 * system's entries are compared with Societix's, never posted, and the society switches over only after a
 * clean comparison of the whole run.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ParallelRunIT {

    private static final DateTimeFormatter TALLY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Kolkata"));
    /** The last imported date. */
    private static final LocalDate CUTOVER = TODAY.minusDays(4);

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final SocietyFixtures fixtures;

    @Autowired
    ParallelRunIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    private record Society(UUID tenant, Member treasurer, Member secretary) {}

    /** A society with the import's accounts and accounting periods covering every date the tests use. */
    private Society society() {
        UUID tenant = fixtures.society();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("INSERT INTO ledger_account(tenant_id, code, name, type, normal_side) VALUES "
                    + "(?, 'IMP-BANK', 'Bank', 'ASSET', 'D'), (?, 'IMP-DUES', 'Member dues', 'ASSET', 'D'), "
                    + "(?, 'IMP-INCOME', 'Maintenance income', 'INCOME', 'C'), "
                    + "(?, 'IMP-EXTRA', 'Bank charges', 'EXPENSE', 'D')", tenant, tenant, tenant, tenant);
            LocalDate first = jdbcTemplate.queryForObject("SELECT min(starts_on) FROM accounting_period", LocalDate.class);
            LocalDate needed = CUTOVER.minusDays(1);
            if (first.isAfter(needed)) {
                jdbcTemplate.update("INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?)",
                        tenant, needed, first.minusDays(1));
            }
            return null;
        });
        return new Society(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"));
    }

    /** One two-line Tally voucher: {@code debit} is debited and {@code credit} credited with {@code rupees}. */
    private record Voucher(String guid, String type, LocalDate date, String debit, String credit, String rupees) {

        String xml() {
            return """
                     <TALLYMESSAGE><VOUCHER VCHTYPE="%1$s"><DATE>%2$s</DATE><GUID>%3$s</GUID>
                      <VOUCHERTYPENAME>%1$s</VOUCHERTYPENAME><VOUCHERNUMBER>%3$s</VOUCHERNUMBER>
                      <ALLLEDGERENTRIES.LIST><LEDGERNAME>%4$s</LEDGERNAME><AMOUNT>-%6$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                      <ALLLEDGERENTRIES.LIST><LEDGERNAME>%5$s</LEDGERNAME><AMOUNT>%6$s</AMOUNT></ALLLEDGERENTRIES.LIST>
                     </VOUCHER></TALLYMESSAGE>
                    """.formatted(type, TALLY.format(date), guid, debit, credit, rupees);
        }
    }

    /** Imported: a 500.00 receipt from A-101 the day before the cut-over and a 300.00 charge on it. */
    private static final List<Voucher> HISTORY = List.of(
            new Voucher("v-1", "Receipt", CUTOVER.minusDays(1), "Bank", "A-101", "500.00"),
            new Voucher("v-2", "Journal", CUTOVER, "A-101", "Maintenance Charges", "300.00"));
    /** Recorded in the old system during the parallel run: a 200.00 receipt two days ago. */
    private static final Voucher PARALLEL = new Voucher("v-3", "Receipt", TODAY.minusDays(2), "Bank", "A-101", "200.00");
    /** Recorded in the old system yesterday, after the compared range of most tests. */
    private static final Voucher LATER = new Voucher("v-4", "Journal", TODAY.minusDays(1), "A-101", "Maintenance Charges",
            "100.00");

    /** A Tally export: opening balances Bank 1,000.00 Dr and Corpus Fund 1,000.00 Cr, then the vouchers. */
    private static byte[] tally(List<Voucher> vouchers) {
        StringBuilder body = new StringBuilder("""
                <ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>
                 <TALLYMESSAGE><LEDGER NAME="Bank"><GUID>l-bank</GUID><PARENT>Bank Accounts</PARENT>
                  <OPENINGBALANCE>-1000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Corpus Fund"><GUID>l-corpus</GUID><PARENT>Capital Account</PARENT>
                  <OPENINGBALANCE>1000.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="A-101"><GUID>l-a101</GUID><PARENT>Members Dues</PARENT></LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Maintenance Charges"><GUID>l-maint</GUID><PARENT>Income</PARENT></LEDGER></TALLYMESSAGE>
                """);
        vouchers.forEach(voucher -> body.append(voucher.xml()));
        body.append("</REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>\n");
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final List<Map<String, Object>> MAPPINGS = List.of(
            Map.of("sourceLedger", "Bank", "targetKind", "ACCOUNT", "accountCode", "IMP-BANK"),
            Map.of("sourceLedger", "Corpus Fund", "targetKind", "ACCOUNT", "accountCode", "3000"),
            Map.of("sourceLedger", "A-101", "targetKind", "ACCOUNT", "accountCode", "IMP-DUES"),
            Map.of("sourceLedger", "Maintenance Charges", "targetKind", "ACCOUNT", "accountCode", "IMP-INCOME"));

    private static MockMultipartFile file(byte[] content) {
        return new MockMultipartFile("file", "export.xml", MediaType.APPLICATION_XML_VALUE, content);
    }

    /** Uploads and maps as the treasurer, then commits as the secretary. */
    private ResultActions importHistory(Society society, byte[] content) throws Exception {
        JsonNode job = fixtures.read(mockMvc.perform(multipart("/api/v1/imports").file(file(content))
                        .param("kind", "TALLY_XML").with(fixtures.as(society.treasurer())))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        UUID id = id(job);
        mockMvc.perform(put("/api/v1/imports/{id}/mappings", id)
                        .with(fixtures.as(society.treasurer()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(Map.of("expectedVersion", 0, "mappings", MAPPINGS))))
                .andExpect(status().isOk());
        return mockMvc.perform(multipart("/api/v1/imports/{id}/commit", id).file(file(content))
                .param("expectedVersion", "1").with(fixtures.as(society.secretary())));
    }

    private ResultActions start(Member member, Object body, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/parallel-runs")
                .header("Idempotency-Key", key)
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    /** A society with the history imported up to the cut-over date and a running parallel run. */
    private JsonNode running(Society society, Map<String, Object> body) throws Exception {
        importHistory(society, tally(HISTORY)).andExpect(status().isOk());
        return fixtures.read(start(society.treasurer(), body, UUID.randomUUID().toString())
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions compare(Member member, UUID run, String kind, byte[] content, LocalDate through, String key)
            throws Exception {
        var request = multipart("/api/v1/parallel-runs/{id}/comparisons", run)
                .file(new MockMultipartFile("file", "upload", MediaType.APPLICATION_OCTET_STREAM_VALUE, content))
                .param("kind", kind)
                .header("Idempotency-Key", key)
                .with(fixtures.as(member));
        if (through != null) {
            request.param("through", through.toString());
        }
        return mockMvc.perform(request);
    }

    private JsonNode compared(Member member, UUID run, String kind, byte[] content, LocalDate through) throws Exception {
        return fixtures.read(compare(member, run, kind, content, through, UUID.randomUUID().toString())
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions switchOver(Member member, UUID run, long version, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/parallel-runs/{id}/switch-over", run)
                .header("Idempotency-Key", key)
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version))));
    }

    private ResultActions endDate(Member member, UUID run, long version, LocalDate endsOn) throws Exception {
        return mockMvc.perform(put("/api/v1/parallel-runs/{id}/end-date", run)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version, "endsOn", endsOn.toString()))));
    }

    private JsonNode lines(Member member, UUID run, UUID comparison, String status) throws Exception {
        var request = get("/api/v1/parallel-runs/{id}/comparisons/{comparison}/lines", run, comparison)
                .param("limit", "100").with(fixtures.as(member));
        if (status != null) {
            request.param("status", status);
        }
        return fixtures.read(mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private static JsonNode line(JsonNode page, String account) {
        for (JsonNode line : page.get("items")) {
            if (account.equals(line.get("accountCode").asString(null))) {
                return line;
            }
        }
        throw new AssertionError("no line for " + account + " in " + page);
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }

    /** A balanced journal recorded in Societix itself during the parallel run. */
    private void societixJournal(UUID tenant, LocalDate date, String key, String debitAccount, String creditAccount,
            long amount) {
        fixtures.inTenant(tenant, () -> {
            UUID txn = jdbcTemplate.queryForObject(
                    """
                    INSERT INTO ledger_transaction(tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, period_id, posted_by)
                    SELECT ?, ?, 'Test', 'TEST', ?, ?, id, 'test' FROM accounting_period
                    WHERE ? BETWEEN starts_on AND ends_on RETURNING id
                    """,
                    UUID.class, tenant, date, key, "test:" + key, date);
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor)
                    SELECT tenant_id, ?, id, CASE WHEN code = ? THEN ? ELSE 0 END, CASE WHEN code = ? THEN ? ELSE 0 END
                    FROM ledger_account WHERE code IN (?, ?)
                    """,
                    txn, debitAccount, amount, creditAccount, amount, debitAccount, creditAccount);
            return null;
        });
    }

    private int ledgerRows(UUID tenant) {
        return fixtures.count(tenant, "ledger_transaction", "true") + fixtures.count(tenant, "ledger_entry", "true");
    }

    @Test
    void aRunStartsTheDayAfterTheCutOverAndLasts30DaysUnlessTheSocietyPicksAnotherEndDate() throws Exception {
        Society society = society();
        // Nothing imported yet: there is no cut-over date to start from.
        start(society.treasurer(), Map.of(), UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-PARALLEL-RUN"));
        importHistory(society, tally(HISTORY)).andExpect(status().isOk());

        String key = UUID.randomUUID().toString();
        JsonNode run = fixtures.read(start(society.treasurer(), Map.of(), key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", containsString("/api/v1/parallel-runs/")))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.cutoverDate").value(CUTOVER.toString()))
                .andExpect(jsonPath("$.startsOn").value(CUTOVER.plusDays(1).toString()))
                // 30 days counting the first: the first day plus 29.
                .andExpect(jsonPath("$.endsOn").value(CUTOVER.plusDays(30).toString()))
                .andExpect(jsonPath("$.latestComparison").isEmpty())
                .andExpect(jsonPath("$.readyToSwitchOver").value(false))
                .andExpect(jsonPath("$.switchOver").isEmpty())
                .andReturn().getResponse().getContentAsString());
        start(society.treasurer(), Map.of(), key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id(run).toString()));
        start(society.treasurer(), Map.of(), UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("already running")));
        assertThat(fixtures.count(society.tenant(), "audit_log", "action = 'PARALLEL_RUN_STARTED' AND resource_id = ?",
                id(run))).isEqualTo(1);

        // The society picks another end date, at the version it read.
        LocalDate other = CUTOVER.plusDays(10);
        endDate(society.treasurer(), id(run), 3, other)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        endDate(society.treasurer(), id(run), 0, CUTOVER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-PARALLEL-RUN"));
        endDate(society.treasurer(), id(run), 0, other)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.endsOn").value(other.toString()))
                .andExpect(jsonPath("$.version").value(1));
        assertThat(fixtures.count(society.tenant(), "audit_log",
                "action = 'PARALLEL_RUN_END_DATE_CHANGED' AND resource_id = ?", id(run))).isEqualTo(1);
        mockMvc.perform(get("/api/v1/parallel-runs").with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].endsOn").value(other.toString()))
                .andExpect(jsonPath("$.nextCursor").isEmpty());

        // Another society picks its end date when it starts.
        Society custom = society();
        JsonNode chosen = running(custom, Map.of("endsOn", TODAY.toString()));
        assertThat(chosen.get("endsOn").asString()).isEqualTo(TODAY.toString());
        Society early = society();
        importHistory(early, tally(HISTORY)).andExpect(status().isOk());
        start(early.treasurer(), Map.of("endsOn", CUTOVER.toString()), UUID.randomUUID().toString())
                .andExpect(status().isBadRequest());
    }

    @Test
    void oldSystemEntriesAfterTheCutOverAreComparedAndNeverPosted() throws Exception {
        Society society = society();
        UUID run = id(running(society, Map.of()));
        // Societix recorded the same 200.00 receipt itself.
        societixJournal(society.tenant(), PARALLEL.date(), "receipt", "IMP-BANK", "IMP-DUES", 20_000);
        int before = ledgerRows(society.tenant());

        // The old system's full export: the imported vouchers, the parallel-run receipt and a later journal.
        byte[] export = tally(List.of(HISTORY.get(0), HISTORY.get(1), PARALLEL, LATER));
        String key = UUID.randomUUID().toString();
        JsonNode comparison = fixtures.read(compare(society.treasurer(), run, "TALLY_XML", export, PARALLEL.date(), key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", containsString("/comparisons/")))
                .andExpect(jsonPath("$.status").value("CLEAN"))
                .andExpect(jsonPath("$.comparisonNumber").value(1))
                .andExpect(jsonPath("$.latest").value(true))
                .andExpect(jsonPath("$.sourceKind").value("TALLY_XML"))
                .andExpect(jsonPath("$.fromDate").value(CUTOVER.plusDays(1).toString()))
                .andExpect(jsonPath("$.throughDate").value(PARALLEL.date().toString()))
                .andExpect(jsonPath("$.entries.inRange").value(1))
                .andExpect(jsonPath("$.entries.afterRange").value(1))
                .andExpect(jsonPath("$.counts.lines").value(4))
                .andExpect(jsonPath("$.counts.matched").value(4))
                .andReturn().getResponse().getContentAsString());

        // Compared, not posted: the ledger holds exactly what it held before the upload.
        assertThat(ledgerRows(society.tenant())).isEqualTo(before);
        assertThat(fixtures.count(society.tenant(), "ledger_transaction", "source_ref = 'v-3' OR source_ref = 'v-4'"))
                .isZero();

        JsonNode all = lines(society.treasurer(), run, id(comparison), null);
        JsonNode bank = line(all, "IMP-BANK");
        assertThat(bank.get("scope").asString()).isEqualTo("ACCOUNT");
        assertThat(bank.get("status").asString()).isEqualTo("MATCHED");
        // Opening 1,000.00 + 500.00 imported; 200.00 received in the run; the later journal is not counted.
        for (String side : List.of("source", "societix")) {
            assertThat(bank.get(side).get("openingMinor").asLong()).isEqualTo(150_000);
            assertThat(bank.get(side).get("debitMinor").asLong()).isEqualTo(20_000);
            assertThat(bank.get(side).get("creditMinor").asLong()).isZero();
            assertThat(bank.get(side).get("closingMinor").asLong()).isEqualTo(170_000);
        }
        assertThat(bank.get("difference").get("closingMinor").asLong()).isZero();
        assertThat(line(all, "IMP-DUES").get("societix").get("closingMinor").asLong()).isEqualTo(-40_000);
        assertThat(fixtures.count(society.tenant(), "audit_log",
                "action = 'PARALLEL_COMPARISON_RECORDED' AND resource_id = ?", id(comparison))).isEqualTo(1);

        // The same key and file replay the first answer and record no second comparison.
        compare(society.treasurer(), run, "TALLY_XML", export, PARALLEL.date(), key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id(comparison).toString()));
        assertThat(fixtures.count(society.tenant(), "parallel_comparison", "run_id = ?", run)).isEqualTo(1);

        // Importing the export as history is refused: its later vouchers are compared, never imported.
        importHistory(society, export)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("cut-over date, " + CUTOVER)));
        assertThat(ledgerRows(society.tenant())).isEqualTo(before);

        // A file that does not read cleanly is refused whole.
        compare(society.treasurer(), run, "TALLY_XML", "<ENVELOPE>".getBytes(StandardCharsets.UTF_8), null,
                        UUID.randomUUID().toString())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("read error")));
        compare(society.treasurer(), run, "TALLY_XML", export, TODAY.plusDays(1), UUID.randomUUID().toString())
                .andExpect(status().isBadRequest());
        compare(society.treasurer(), run, "TALLY_XML", export, CUTOVER, UUID.randomUUID().toString())
                .andExpect(status().isBadRequest());
    }

    @Test
    void differencesAreFlaggedLineByLineAndKeepTheRunFromSwitchingOver() throws Exception {
        Society society = society();
        JsonNode started = running(society, Map.of("endsOn", PARALLEL.date().toString()));
        UUID run = id(started);
        // Societix recorded 250.00 where the old system recorded 200.00.
        societixJournal(society.tenant(), PARALLEL.date(), "receipt", "IMP-BANK", "IMP-DUES", 25_000);

        JsonNode comparison = compared(society.treasurer(), run, "TALLY_XML",
                tally(List.of(HISTORY.get(0), HISTORY.get(1), PARALLEL)), null);
        assertThat(comparison.get("status").asString()).isEqualTo("DIFFERENCES");
        assertThat(comparison.get("throughDate").asString()).isEqualTo(PARALLEL.date().toString());
        assertThat(comparison.get("counts").get("mismatched").asInt()).isEqualTo(2);
        assertThat(comparison.get("counts").get("matched").asInt()).isEqualTo(2);

        JsonNode mismatched = lines(society.treasurer(), run, id(comparison), "MISMATCHED");
        assertThat(mismatched.get("items")).hasSize(2);
        JsonNode bank = line(mismatched, "IMP-BANK");
        assertThat(bank.get("reason").asString()).isEqualTo("AMOUNTS_DIFFER");
        assertThat(bank.get("source").get("debitMinor").asLong()).isEqualTo(20_000);
        assertThat(bank.get("societix").get("debitMinor").asLong()).isEqualTo(25_000);
        assertThat(bank.get("difference").get("openingMinor").asLong()).isZero();
        assertThat(bank.get("difference").get("debitMinor").asLong()).isEqualTo(5_000);
        assertThat(bank.get("difference").get("closingMinor").asLong()).isEqualTo(5_000);
        assertThat(line(mismatched, "IMP-DUES").get("difference").get("creditMinor").asLong()).isEqualTo(5_000);

        // A Societix entry on an account the old system has no ledger for is a line of its own.
        societixJournal(society.tenant(), PARALLEL.date(), "charge", "IMP-EXTRA", "IMP-BANK", 1_000);
        JsonNode second = compared(society.treasurer(), run, "TALLY_XML",
                tally(List.of(HISTORY.get(0), HISTORY.get(1), PARALLEL)), null);
        assertThat(second.get("comparisonNumber").asInt()).isEqualTo(2);
        JsonNode extra = line(lines(society.treasurer(), run, id(second), "MISMATCHED"), "IMP-EXTRA");
        assertThat(extra.get("reason").asString()).isEqualTo("NOT_IN_SOURCE");
        assertThat(extra.get("source").get("closingMinor").asLong()).isZero();

        mockMvc.perform(get("/api/v1/parallel-runs/{id}", run).with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latestComparison.comparisonNumber").value(2))
                .andExpect(jsonPath("$.latestComparison.status").value("DIFFERENCES"))
                .andExpect(jsonPath("$.readyToSwitchOver").value(false));
        switchOver(society.treasurer(), run, 0, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-PARALLEL-RUN"))
                .andExpect(jsonPath("$.detail").value(containsString("has differences")));
        mockMvc.perform(get("/api/v1/parallel-runs/{id}/comparisons", run).param("limit", "1")
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].comparisonNumber").value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty());
        mockMvc.perform(get("/api/v1/parallel-runs/{id}/comparisons/{c}", run, id(comparison))
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latest").value(false));
    }

    @Test
    void theOldSystemsTrialBalanceIsComparedPerAccount() throws Exception {
        Society society = society();
        UUID run = id(running(society, Map.of()));
        societixJournal(society.tenant(), PARALLEL.date(), "receipt", "IMP-BANK", "IMP-DUES", 20_000);
        int before = ledgerRows(society.tenant());

        byte[] trialBalance = """
                Particulars,Opening Balance,Debit,Credit,Closing Balance
                Bank,1500.00 Dr,200.00,,1700.00 Dr
                Corpus Fund,1000.00 Cr,,,1000.00 Cr
                A-101,200.00 Cr,,200.00,400.00 Cr
                Maintenance Charges,300.00 Cr,,,300.00 Cr
                Grand Total,,200.00,200.00,
                """.getBytes(StandardCharsets.UTF_8);
        JsonNode comparison = compared(society.treasurer(), run, "TRIAL_BALANCE", trialBalance, PARALLEL.date());
        assertThat(comparison.get("status").asString()).isEqualTo("CLEAN");
        assertThat(comparison.get("sourceKind").asString()).isEqualTo("TRIAL_BALANCE");
        assertThat(comparison.get("entries").isNull()).isTrue();
        assertThat(comparison.get("counts").get("lines").asInt()).isEqualTo(4);
        JsonNode dues = line(lines(society.treasurer(), run, id(comparison), null), "IMP-DUES");
        assertThat(dues.get("source").get("openingMinor").asLong()).isEqualTo(-20_000);
        assertThat(dues.get("source").get("creditMinor").asLong()).isEqualTo(20_000);
        assertThat(dues.get("societix").get("closingMinor").asLong()).isEqualTo(-40_000);
        assertThat(ledgerRows(society.tenant())).isEqualTo(before);

        // A trial balance whose own totals do not agree is refused, not compared.
        compare(society.treasurer(), run, "TRIAL_BALANCE", """
                        Ledger,Opening Balance,Debit,Credit,Closing Balance
                        Bank,1500.00 Dr,200.00,,1700.00 Dr
                        """.getBytes(StandardCharsets.UTF_8), PARALLEL.date(), UUID.randomUUID().toString())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("do not balance")));
        assertThat(fixtures.count(society.tenant(), "parallel_comparison", "run_id = ?", run)).isEqualTo(1);
    }

    @Test
    void switchingOverWaitsForACleanComparisonOfTheWholeRunThenRecordsOnlyTheDate() throws Exception {
        Society society = society();
        LocalDate endsOn = PARALLEL.date();
        UUID run = id(running(society, Map.of("endsOn", endsOn.toString())));
        byte[] export = tally(List.of(HISTORY.get(0), HISTORY.get(1), PARALLEL));

        switchOver(society.treasurer(), run, 0, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("No comparison yet")));
        // Clean, but only through the first day: the run is not fully compared.
        JsonNode partial = compared(society.treasurer(), run, "TALLY_XML", export, CUTOVER.plusDays(1));
        assertThat(partial.get("status").asString()).isEqualTo("CLEAN");
        switchOver(society.treasurer(), run, 0, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("compare through the end date")));

        societixJournal(society.tenant(), PARALLEL.date(), "receipt", "IMP-BANK", "IMP-DUES", 20_000);
        int before = ledgerRows(society.tenant());
        JsonNode whole = compared(society.treasurer(), run, "TALLY_XML", export, null);
        assertThat(whole.get("status").asString()).isEqualTo("CLEAN");
        assertThat(whole.get("throughDate").asString()).isEqualTo(endsOn.toString());

        switchOver(society.treasurer(), run, 5, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        String key = UUID.randomUUID().toString();
        switchOver(society.treasurer(), run, 0, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SWITCHED_OVER"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.switchOver.switchedOverOn").value(TODAY.toString()))
                .andExpect(jsonPath("$.switchOver.switchedOverBy").value(society.treasurer().userId().toString()))
                .andExpect(jsonPath("$.readyToSwitchOver").value(false));
        switchOver(society.treasurer(), run, 0, key)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        assertThat(fixtures.count(society.tenant(), "audit_log",
                "action = 'PARALLEL_RUN_SWITCHED_OVER' AND resource_id = ?", run)).isEqualTo(1);
        // Only the date was recorded: the ledger is as it was.
        assertThat(ledgerRows(society.tenant())).isEqualTo(before);

        // After the switch-over the run takes no comparison or change, and no new run starts.
        compare(society.treasurer(), run, "TALLY_XML", export, null, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PARALLEL-RUN"));
        endDate(society.treasurer(), run, 1, TODAY).andExpect(status().isConflict());
        switchOver(society.treasurer(), run, 1, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PARALLEL-RUN"));
        start(society.treasurer(), Map.of(), UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("already switched over")));
    }

    @Test
    void onlyTheTreasurerRunsUploadsAndSwitchesOverAndTheLedgerReportReadersMayRead() throws Exception {
        Society society = society();
        importHistory(society, tally(HISTORY)).andExpect(status().isOk());
        Member accountant = fixtures.member(society.tenant(), "ACCOUNTANT");
        Member auditor = fixtures.member(society.tenant(), "AUDITOR");
        for (Member member : List.of(society.secretary(), accountant, auditor)) {
            start(member, Map.of(), UUID.randomUUID().toString()).andExpect(status().isForbidden());
        }
        JsonNode run = fixtures.read(start(society.treasurer(), Map.of(), UUID.randomUUID().toString())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        byte[] export = tally(HISTORY);
        for (Member member : List.of(society.secretary(), accountant, auditor)) {
            compare(member, id(run), "TALLY_XML", export, null, UUID.randomUUID().toString())
                    .andExpect(status().isForbidden());
            switchOver(member, id(run), 0, UUID.randomUUID().toString()).andExpect(status().isForbidden());
            endDate(member, id(run), 0, TODAY).andExpect(status().isForbidden());
        }
        JsonNode comparison = compared(society.treasurer(), id(run), "TALLY_XML", export, CUTOVER.plusDays(1));

        for (Member reader : List.of(society.secretary(), accountant, auditor)) {
            mockMvc.perform(get("/api/v1/parallel-runs").with(fixtures.as(reader))).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/parallel-runs/{id}", id(run)).with(fixtures.as(reader)))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/parallel-runs/{id}/comparisons/{c}/lines", id(run), id(comparison))
                            .with(fixtures.as(reader)))
                    .andExpect(status().isOk());
        }
        Member resident = fixtures.member(society.tenant());
        mockMvc.perform(get("/api/v1/parallel-runs/{id}", id(run)).with(fixtures.as(resident)))
                .andExpect(status().isForbidden());
    }

    @Test
    void anotherSocietyCannotSeeOrChangeTheRun() throws Exception {
        Society owner = society();
        Society other = society();
        UUID run = id(running(owner, Map.of()));
        JsonNode comparison = compared(owner.treasurer(), run, "TALLY_XML", tally(HISTORY), CUTOVER.plusDays(1));

        mockMvc.perform(get("/api/v1/parallel-runs/{id}", run).with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PARALLEL-RUN"));
        mockMvc.perform(get("/api/v1/parallel-runs").with(fixtures.as(other.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mockMvc.perform(get("/api/v1/parallel-runs/{id}/comparisons/{c}/lines", run, id(comparison))
                        .with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound());
        compare(other.treasurer(), run, "TALLY_XML", tally(HISTORY), null, UUID.randomUUID().toString())
                .andExpect(status().isNotFound());
        switchOver(other.treasurer(), run, 0, UUID.randomUUID().toString()).andExpect(status().isNotFound());
        endDate(other.treasurer(), run, 0, TODAY).andExpect(status().isNotFound());
        for (String table : List.of("parallel_run", "parallel_comparison", "parallel_comparison_line")) {
            assertThat(fixtures.count(other.tenant(), table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count(owner.tenant(), table, "true")).as(table).isPositive();
        }
    }

    @Test
    void runsComparisonsAndLinesAreGuardedInTheDatabase() throws Exception {
        Society society = society();
        UUID run = id(running(society, Map.of("endsOn", PARALLEL.date().toString())));
        // Societix has the parallel receipt but the export does not, so the comparison has differences.
        societixJournal(society.tenant(), PARALLEL.date(), "receipt", "IMP-BANK", "IMP-DUES", 20_000);
        JsonNode comparison = compared(society.treasurer(), run, "TALLY_XML", tally(HISTORY), null);
        assertThat(comparison.get("status").asString()).isEqualTo("DIFFERENCES");
        UUID comparisonId = id(comparison);
        UUID tenant = society.tenant();
        UUID treasurer = society.treasurer().userId();

        Map<String, String> refused = Map.of(
                "UPDATE parallel_comparison_line SET status = 'MATCHED', reason = NULL WHERE comparison_id = '"
                        + comparisonId + "'", "permission denied",
                "UPDATE parallel_comparison SET status = 'CLEAN' WHERE id = '" + comparisonId + "'", "permission denied",
                "DELETE FROM parallel_comparison_line WHERE comparison_id = '" + comparisonId + "'", "permission denied",
                "DELETE FROM parallel_comparison WHERE id = '" + comparisonId + "'", "permission denied",
                "DELETE FROM parallel_run WHERE id = '" + run + "'", "permission denied",
                "UPDATE parallel_run SET cutover_date = cutover_date - 1, starts_on = starts_on - 1 WHERE id = '"
                        + run + "'", "permission denied",
                // Switching over around the service, while the latest comparison has differences.
                "UPDATE parallel_run SET status = 'SWITCHED_OVER', switched_over_on = now()::date, switched_over_by = '"
                        + treasurer + "', switched_over_at = now() WHERE id = '" + run + "'",
                "only after a clean comparison",
                // A line added later, outside its comparison's transaction.
                "INSERT INTO parallel_comparison_line(tenant_id, comparison_id, position, scope, account_code, status, "
                        + "source_opening_minor, source_debit_minor, source_credit_minor, source_closing_minor, "
                        + "societix_opening_minor, societix_debit_minor, societix_credit_minor, societix_closing_minor, "
                        + "opening_difference_minor, debit_difference_minor, credit_difference_minor, "
                        + "closing_difference_minor) VALUES ('" + tenant + "', '" + comparisonId + "', 999, 'ACCOUNT', "
                        + "'IMP-BANK', 'MATCHED', 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)",
                "written only with their comparison");
        refused.forEach((sql, message) -> assertThatThrownBy(
                        () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(sql)))
                .as(sql)
                .rootCause()
                .hasMessageContaining(message));
        // A comparison whose counts do not equal its lines fails when its transaction commits.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                        "INSERT INTO parallel_comparison(id, tenant_id, run_id, comparison_number, source_kind, status, "
                                + "file_sha256, file_size_bytes, from_date, through_date, range_entry_count, "
                                + "later_entry_count, compared_on, line_count, matched_count, mismatched_count, "
                                + "unverifiable_count, created_by) VALUES (?, ?, ?, 99, 'TALLY_XML', 'CLEAN', ?, 1, ?, ?, "
                                + "0, 0, now()::date, 1, 1, 0, 0, ?)",
                        UUID.randomUUID(), tenant, run, comparison.get("fileSha256").asString(), CUTOVER.plusDays(1),
                        PARALLEL.date(), treasurer)))
                .rootCause()
                .hasMessageContaining("counts must equal its lines");
        for (String table : List.of("parallel_run", "parallel_comparison", "parallel_comparison_line")) {
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT has_table_privilege(current_user, ?, 'DELETE')", Boolean.class, table)).as(table).isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, table)).as(table).isTrue();
        }
        for (String table : List.of("parallel_comparison", "parallel_comparison_line")) {
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT has_table_privilege(current_user, ?, 'UPDATE')", Boolean.class, table)).as(table).isFalse();
        }
        Map<String, Object> unchanged = new HashMap<>(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap(
                "SELECT status, cutover_date FROM parallel_run WHERE id = ?", run)));
        assertThat(unchanged).containsEntry("status", "RUNNING");

        // Once switched over, the run cannot change, even its end date.
        compared(society.treasurer(), run, "TALLY_XML", tally(List.of(HISTORY.get(0), HISTORY.get(1), PARALLEL)), null);
        switchOver(society.treasurer(), run, 0, UUID.randomUUID().toString()).andExpect(status().isOk());
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                        "UPDATE parallel_run SET ends_on = ends_on + 1 WHERE id = ?", run)))
                .rootCause()
                .hasMessageContaining("switched over cannot change");
    }
}
