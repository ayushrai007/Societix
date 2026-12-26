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
import com.societix.migration.imports.ImportVerificationService;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.PeriodStatus;
import com.societix.treasury.internal.AccountingPeriodCloseService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-202: balance verification of a committed history import. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ImportVerificationIT {

    private static final DateTimeFormatter TALLY = DateTimeFormatter.BASIC_ISO_DATE;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;
    private final SocietyFixtures fixtures;
    private final ImportVerificationService verifications;
    private final AccountingPeriodCloseService closes;
    private final TransactionTemplate transactions;

    @Autowired
    ImportVerificationIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            ImportVerificationService verifications,
            AccountingPeriodCloseService closes) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.verifications = verifications;
        this.closes = closes;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    private record Society(UUID tenant, Member treasurer, Member secretary) {}

    private Society society() {
        UUID tenant = fixtures.society();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("INSERT INTO ledger_account(tenant_id, code, name, type, normal_side) VALUES "
                    + "(?, 'IMP-BANK', 'Bank', 'ASSET', 'D'), (?, 'IMP-DUES', 'Member dues', 'ASSET', 'D'), "
                    + "(?, 'IMP-INCOME', 'Maintenance income', 'INCOME', 'C'), "
                    + "(?, 'IMP-EXTRA', 'Suspense', 'ASSET', 'D')", tenant, tenant, tenant, tenant);
            return null;
        });
        return new Society(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"));
    }

    private static LocalDate day(int dayOfMonth) {
        return LocalDate.now(ZoneId.of("Asia/Kolkata")).withDayOfMonth(dayOfMonth);
    }

    /**
     * Opening balances Bank 1,000.00 Dr and Corpus Fund 1,000.00 Cr; a 500.00 receipt from A-101 into the
     * bank on the first date and a 300.00 maintenance charge to A-101 on the second. {@code closings}, when
     * given, adds a CLOSINGBALANCE (Tally's sign) to the named ledgers.
     */
    private static byte[] tally(LocalDate first, LocalDate second, Map<String, String> closings) {
        String ledgers = """
                 <TALLYMESSAGE><LEDGER NAME="Bank"><GUID>l-bank</GUID><PARENT>Bank Accounts</PARENT>
                  <OPENINGBALANCE>-1000.00</OPENINGBALANCE>%s</LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Corpus Fund"><GUID>l-corpus</GUID><PARENT>Capital Account</PARENT>
                  <OPENINGBALANCE>1000.00</OPENINGBALANCE>%s</LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="A-101"><GUID>l-a101</GUID><PARENT>Members Dues</PARENT>%s</LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Maintenance Charges"><GUID>l-maint</GUID><PARENT>Income</PARENT>%s</LEDGER></TALLYMESSAGE>
                 <TALLYMESSAGE><LEDGER NAME="Old Ledger"><GUID>l-old</GUID><PARENT>Income</PARENT>%s</LEDGER></TALLYMESSAGE>
                """.formatted(closing(closings, "Bank"), closing(closings, "Corpus Fund"), closing(closings, "A-101"),
                closing(closings, "Maintenance Charges"), closing(closings, "Old Ledger"));
        return ("""
                <ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>
                %s
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Receipt"><DATE>%s</DATE><GUID>v-1</GUID>
                  <VOUCHERTYPENAME>Receipt</VOUCHERTYPENAME><VOUCHERNUMBER>1</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Bank</LEDGERNAME><AMOUNT>-500.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>A-101</LEDGERNAME><AMOUNT>500.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                 <TALLYMESSAGE><VOUCHER VCHTYPE="Journal"><DATE>%s</DATE><GUID>v-2</GUID>
                  <VOUCHERTYPENAME>Journal</VOUCHERTYPENAME><VOUCHERNUMBER>J-1</VOUCHERNUMBER>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>A-101</LEDGERNAME><AMOUNT>-300.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                  <ALLLEDGERENTRIES.LIST><LEDGERNAME>Maintenance Charges</LEDGERNAME><AMOUNT>300.00</AMOUNT></ALLLEDGERENTRIES.LIST>
                 </VOUCHER></TALLYMESSAGE>
                </REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>
                """).formatted(ledgers, TALLY.format(first), TALLY.format(second)).getBytes(StandardCharsets.UTF_8);
    }

    private static String closing(Map<String, String> closings, String ledger) {
        return closings.containsKey(ledger) ? "<CLOSINGBALANCE>" + closings.get(ledger) + "</CLOSINGBALANCE>" : "";
    }

    private static final List<Map<String, Object>> MAPPINGS = List.of(
            Map.of("sourceLedger", "Bank", "targetKind", "ACCOUNT", "accountCode", "IMP-BANK"),
            Map.of("sourceLedger", "Corpus Fund", "targetKind", "ACCOUNT", "accountCode", "3000"),
            Map.of("sourceLedger", "A-101", "targetKind", "ACCOUNT", "accountCode", "IMP-DUES"),
            Map.of("sourceLedger", "Maintenance Charges", "targetKind", "ACCOUNT", "accountCode", "IMP-INCOME"));

    private static MockMultipartFile file(byte[] content) {
        return new MockMultipartFile("file", "export.xml", MediaType.APPLICATION_XML_VALUE, content);
    }

    /** Uploads as the treasurer, maps, and commits as the secretary. */
    private UUID committed(Society society, byte[] content) throws Exception {
        JsonNode job = fixtures.read(mockMvc.perform(multipart("/api/v1/imports").file(file(content))
                        .param("kind", "TALLY_XML").with(fixtures.as(society.treasurer())))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        UUID id = UUID.fromString(job.get("id").asString());
        mockMvc.perform(put("/api/v1/imports/{id}/mappings", id)
                        .with(fixtures.as(society.treasurer()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(Map.of("expectedVersion", 0, "mappings", MAPPINGS))))
                .andExpect(status().isOk());
        mockMvc.perform(multipart("/api/v1/imports/{id}/commit", id).file(file(content))
                        .param("expectedVersion", "1").with(fixtures.as(society.secretary())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"));
        return id;
    }

    private ResultActions verify(Member member, UUID job, byte[] content, String key) throws Exception {
        return mockMvc.perform(multipart("/api/v1/imports/{id}/verifications", job).file(file(content))
                .header("Idempotency-Key", key)
                .with(fixtures.as(member)));
    }

    private JsonNode verified(Member member, UUID job, byte[] content) throws Exception {
        return fixtures.read(verify(member, job, content, UUID.randomUUID().toString())
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions accept(Member member, UUID job, UUID run, long version, String reason, String key)
            throws Exception {
        return mockMvc.perform(post("/api/v1/imports/{id}/verifications/{run}/accept", job, run)
                .header("Idempotency-Key", key)
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", version, "reason", reason))));
    }

    private JsonNode lines(Member member, UUID job, UUID run, String status) throws Exception {
        var request = get("/api/v1/imports/{id}/verifications/{run}/lines", job, run)
                .param("limit", "100").with(fixtures.as(member));
        if (status != null) {
            request.param("status", status);
        }
        return fixtures.read(mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    /** The line for an account at a checkpoint. */
    private static JsonNode line(JsonNode page, String checkpoint, String account) {
        for (JsonNode line : page.get("items")) {
            if (line.get("checkpoint").asString().equals(checkpoint)
                    && account.equals(line.get("accountCode").asString(null))) {
                return line;
            }
        }
        throw new AssertionError("no " + checkpoint + " line for " + account + " in " + page);
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }

    /** A balanced journal straight into the ledger, in the open period that covers the date. */
    private void journal(UUID tenant, LocalDate date, String sourceType, String sourceRef, String key,
            String debitAccount, String creditAccount, long amount) {
        fixtures.inTenant(tenant, () -> {
            UUID txn = jdbcTemplate.queryForObject(
                    """
                    INSERT INTO ledger_transaction(tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, period_id, posted_by)
                    SELECT ?, ?, 'Test', ?, ?, ?, id, 'test' FROM accounting_period
                    WHERE ? BETWEEN starts_on AND ends_on RETURNING id
                    """,
                    UUID.class, tenant, date, sourceType, sourceRef, key, date);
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

    private int audits(UUID tenant, String action, UUID run) {
        return fixtures.count(tenant, "audit_log", "action = ? AND resource_type = 'import_verification_run' "
                + "AND resource_id = ?", action, run);
    }

    @Test
    void aCleanImportIsVerifiedWithEveryLineMatchedAndAReplayRecordsNothingTwice() throws Exception {
        Society society = society();
        byte[] content = tally(day(1), day(2), Map.of());
        UUID job = committed(society, content);

        String key = UUID.randomUUID().toString();
        JsonNode run = fixtures.read(verify(society.treasurer(), job, content, key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", containsString("/verifications/")))
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.runNumber").value(1))
                .andExpect(jsonPath("$.latest").value(true))
                .andExpect(jsonPath("$.openingDate").value(day(1).toString()))
                .andExpect(jsonPath("$.lastDate").value(day(2).toString()))
                // Four accounts at two checkpoints: the opening date and the last imported date.
                .andExpect(jsonPath("$.counts.lines").value(8))
                .andExpect(jsonPath("$.counts.matched").value(8))
                .andExpect(jsonPath("$.counts.mismatched").value(0))
                .andExpect(jsonPath("$.acceptance").isEmpty())
                .andReturn().getResponse().getContentAsString());

        JsonNode all = lines(society.treasurer(), job, id(run), null);
        JsonNode opening = line(all, "OPENING", "IMP-BANK");
        assertThat(opening.get("asOfDate").asString()).isEqualTo(day(1).toString());
        assertThat(opening.get("source").get("balanceMinor").asLong()).isEqualTo(100_000);
        assertThat(opening.get("ledger").get("balanceMinor").asLong()).isEqualTo(100_000);
        JsonNode bank = line(all, "LAST_DATE", "IMP-BANK");
        assertThat(bank.get("fromDate").asString()).isEqualTo(day(1).toString());
        assertThat(bank.get("source").get("debitMinor").asLong()).isEqualTo(50_000);
        assertThat(bank.get("ledger").get("debitMinor").asLong()).isEqualTo(50_000);
        assertThat(bank.get("ledger").get("balanceMinor").asLong()).isEqualTo(150_000);
        assertThat(bank.get("differenceMinor").asLong()).isZero();
        assertThat(bank.get("status").asString()).isEqualTo("MATCHED");
        assertThat(line(all, "LAST_DATE", "IMP-DUES").get("ledger").get("balanceMinor").asLong()).isEqualTo(-20_000);
        assertThat(audits(society.tenant(), "IMPORT_VERIFICATION_RECORDED", id(run))).isEqualTo(1);

        // The same key and file replay the first answer and record no second run.
        verify(society.treasurer(), job, content, key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id(run).toString()));
        assertThat(fixtures.count(society.tenant(), "import_verification_run", "job_id = ?", job)).isEqualTo(1);
        // The same key with another file is a conflict.
        verify(society.treasurer(), job, tally(day(1), day(3), Map.of()), key)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));

        // A verified run has nothing to accept.
        accept(society.treasurer(), job, id(run), 0, "Nothing to accept", UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-IMPORT"));
        mockMvc.perform(get("/api/v1/imports/{id}/verifications", job).with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
    }

    @Test
    void aStatedClosingBalanceThatDiffersIsFlaggedOnItsOwnLineAndAcceptedOnlyWithAnAuditedReason()
            throws Exception {
        Society society = society();
        // Tally's own closing balances (negative is a debit). A-101 really closes at 200.00 Cr, but the export
        // says 100.00 Cr, as it would if a voucher were missing from the file.
        Map<String, String> closings = Map.of("Bank", "-1500.00", "Corpus Fund", "1000.00", "A-101", "100.00",
                "Maintenance Charges", "300.00");
        byte[] content = tally(day(1), day(2), closings);
        UUID job = committed(society, content);

        JsonNode run = verified(society.treasurer(), job, content);
        assertThat(run.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(run.get("counts").get("lines").asInt()).isEqualTo(12);
        assertThat(run.get("counts").get("mismatched").asInt()).isEqualTo(1);
        assertThat(run.get("counts").get("matched").asInt()).isEqualTo(11);

        JsonNode mismatched = lines(society.treasurer(), job, id(run), "MISMATCHED");
        assertThat(mismatched.get("items")).hasSize(1);
        JsonNode dues = mismatched.get("items").get(0);
        assertThat(dues.get("checkpoint").asString()).isEqualTo("STATED_CLOSING");
        assertThat(dues.get("accountCode").asString()).isEqualTo("IMP-DUES");
        assertThat(dues.get("asOfDate").asString()).isEqualTo(day(2).toString());
        assertThat(dues.get("source").get("balanceMinor").asLong()).isEqualTo(-10_000);
        assertThat(dues.get("ledger").get("balanceMinor").asLong()).isEqualTo(-20_000);
        assertThat(dues.get("differenceMinor").asLong()).isEqualTo(-10_000);
        assertThat(dues.get("reason").asString()).isEqualTo("AMOUNTS_DIFFER");

        String reason = "Voucher R-7 was deleted in Tally after the export; confirmed with the auditor";
        // Only the treasurer accepts, at the version they read, and with a reason.
        accept(society.secretary(), job, id(run), 0, reason, UUID.randomUUID().toString())
                .andExpect(status().isForbidden());
        accept(society.treasurer(), job, id(run), 3, reason, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        accept(society.treasurer(), job, id(run), 0, " ", UUID.randomUUID().toString())
                .andExpect(status().isBadRequest());

        String key = UUID.randomUUID().toString();
        accept(society.treasurer(), job, id(run), 0, reason, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.acceptance.acceptedBy").value(society.treasurer().userId().toString()))
                .andExpect(jsonPath("$.acceptance.reason").value(reason));
        accept(society.treasurer(), job, id(run), 0, reason, key)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        assertThat(audits(society.tenant(), "IMPORT_MISMATCH_ACCEPTED", id(run))).isEqualTo(1);
        // Acceptance explains the difference; the line is still there and still MISMATCHED.
        assertThat(lines(fixtures.member(society.tenant(), "AUDITOR"), job, id(run), "MISMATCHED").get("items")).hasSize(1);
        accept(society.treasurer(), job, id(run), 1, reason, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-IMPORT"));

        // A later run is MISMATCHED again; the earlier run can no longer be accepted, the new one can.
        JsonNode second = verified(society.treasurer(), job, content);
        assertThat(second.get("runNumber").asInt()).isEqualTo(2);
        assertThat(second.get("status").asString()).isEqualTo("MISMATCHED");
        mockMvc.perform(get("/api/v1/imports/{id}/verifications/{run}", job, id(run))
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latest").value(false))
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        mockMvc.perform(get("/api/v1/imports/{id}/verifications", job).param("limit", "1")
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].runNumber").value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty());
    }

    @Test
    void entriesTheImportDidNotPostOnAMappedAccountAreFlaggedAsOtherLedgerEntries() throws Exception {
        Society society = society();
        // Before the import, the society already recorded a 70.00 bank receipt on the import's first date.
        journal(society.tenant(), day(1), "TEST", "native", "test:native", "IMP-BANK", "IMP-INCOME", 7_000);
        byte[] content = tally(day(1), day(2), Map.of());
        UUID job = committed(society, content);

        JsonNode run = verified(society.treasurer(), job, content);
        assertThat(run.get("status").asString()).isEqualTo("MISMATCHED");
        JsonNode all = lines(society.treasurer(), job, id(run), null);
        // The opening balances still match; the window that holds the native entry does not.
        assertThat(line(all, "OPENING", "IMP-BANK").get("status").asString()).isEqualTo("MATCHED");
        JsonNode bank = line(all, "LAST_DATE", "IMP-BANK");
        assertThat(bank.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(bank.get("reason").asString()).isEqualTo("OTHER_LEDGER_ENTRIES");
        assertThat(bank.get("source").get("debitMinor").asLong()).isEqualTo(50_000);
        assertThat(bank.get("ledger").get("debitMinor").asLong()).isEqualTo(57_000);
        assertThat(bank.get("otherBalanceMinor").asLong()).isEqualTo(7_000);
        assertThat(bank.get("differenceMinor").asLong()).isEqualTo(7_000);
        JsonNode income = line(all, "LAST_DATE", "IMP-INCOME");
        assertThat(income.get("differenceMinor").asLong()).isEqualTo(-7_000);
        assertThat(income.get("reason").asString()).isEqualTo("OTHER_LEDGER_ENTRIES");
        assertThat(run.get("counts").get("mismatched").asInt()).isEqualTo(2);
    }

    @Test
    void anUnmappedSourceBalanceAndAStrayImportedAccountAreNeverDropped() throws Exception {
        Society society = society();
        // "Old Ledger" has no opening balance and no vouchers, so the commit let it stay unmapped, yet Tally
        // says it closes at 50.00 Dr.
        Map<String, String> closings = Map.of("Bank", "-1500.00", "Corpus Fund", "1000.00", "A-101", "200.00",
                "Maintenance Charges", "300.00", "Old Ledger", "-50.00");
        byte[] content = tally(day(1), day(2), closings);
        UUID job = committed(society, content);
        // A journal tagged with this import's source key that posts to an account no mapped ledger names.
        journal(society.tenant(), day(2), "IMPORT_TALLY", "v-2", "test:stray", "IMP-EXTRA", "IMP-BANK", 1_000);

        JsonNode run = verified(society.treasurer(), job, content);
        assertThat(run.get("status").asString()).isEqualTo("MISMATCHED");
        JsonNode all = lines(society.treasurer(), job, id(run), null);
        int oldLedgerLines = 0;
        for (JsonNode line : all.get("items")) {
            if ("Old Ledger".equals(line.get("sourceLedger").asString(null))) {
                oldLedgerLines++;
                assertThat(line.get("status").asString()).isEqualTo("UNVERIFIABLE");
                assertThat(line.get("reason").asString()).isEqualTo("UNMAPPED_SOURCE_LEDGER");
                assertThat(line.get("accountCode").isNull()).isTrue();
                assertThat(line.get("ledger").get("balanceMinor").isNull()).isTrue();
            }
        }
        // One line at each checkpoint: opening, last date and the stated closing.
        assertThat(oldLedgerLines).isEqualTo(3);
        JsonNode stray = line(all, "LAST_DATE", "IMP-EXTRA");
        assertThat(stray.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(stray.get("reason").asString()).isEqualTo("NOT_IN_SOURCE");
        assertThat(stray.get("source").get("balanceMinor").asLong()).isZero();
        assertThat(stray.get("ledger").get("balanceMinor").asLong()).isEqualTo(1_000);
        JsonNode bank = line(all, "LAST_DATE", "IMP-BANK");
        assertThat(bank.get("reason").asString()).isEqualTo("AMOUNTS_DIFFER");
        assertThat(bank.get("differenceMinor").asLong()).isEqualTo(-1_000);
        assertThat(run.get("counts").get("unverifiable").asInt()).isEqualTo(3);
    }

    @Test
    void aPeriodHoldingAnUnverifiedImportCannotStartClosingUntilTheImportIsVerified() throws Exception {
        Society society = society();
        LocalDate firstPeriod = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT min(starts_on) FROM accounting_period", LocalDate.class));
        LocalDate periodEnd = firstPeriod.minusDays(1);
        long earlier = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?) RETURNING id",
                Long.class, society.tenant(), firstPeriod.minusMonths(1), periodEnd));
        // The export runs across that period's end into the next period.
        byte[] content = tally(periodEnd, firstPeriod, Map.of());
        UUID job = committed(society, content);

        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", earlier)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("not verified")));

        JsonNode run = verified(society.treasurer(), job, content);
        assertThat(run.get("status").asString()).isEqualTo("VERIFIED");
        JsonNode all = lines(society.treasurer(), job, id(run), null);
        JsonNode atPeriodEnd = line(all, "PERIOD_END", "IMP-BANK");
        assertThat(atPeriodEnd.get("asOfDate").asString()).isEqualTo(periodEnd.toString());
        assertThat(atPeriodEnd.get("ledger").get("balanceMinor").asLong()).isEqualTo(150_000);
        JsonNode last = line(all, "LAST_DATE", "IMP-BANK");
        assertThat(last.get("fromDate").asString()).isEqualTo(firstPeriod.toString());
        assertThat(last.get("ledger").get("debitMinor").asLong()).isZero();

        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", earlier)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSING"));
    }

    /** A period that is CLOSING against run 1 (VERIFIED), with a later entry that makes a new run MISMATCHED. */
    private record ClosingRace(Society society, long period, UUID job, byte[] content) {}

    private ClosingRace closingAgainstAVerifiedRun() throws Exception {
        Society society = society();
        LocalDate firstPeriod = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT min(starts_on) FROM accounting_period", LocalDate.class));
        LocalDate periodEnd = firstPeriod.minusDays(1);
        long period = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?) RETURNING id",
                Long.class, society.tenant(), firstPeriod.minusMonths(1), periodEnd));
        byte[] content = tally(periodEnd, firstPeriod, Map.of());
        UUID job = committed(society, content);
        assertThat(verified(society.treasurer(), job, content).get("status").asString()).isEqualTo("VERIFIED");
        // Recorded after run 1, so a new run differs; the period's debits and credits still agree.
        journal(society.tenant(), periodEnd, "TEST", "late", "test:late", "IMP-BANK", "IMP-INCOME", 7_000);
        mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", period)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .with(fixtures.as(society.treasurer())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSING"));
        return new ClosingRace(society, period, job, content);
    }

    private String periodStatus(ClosingRace race) {
        return fixtures.inTenant(race.society().tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT status FROM accounting_period WHERE id = ?", String.class, race.period()));
    }

    /** Run number and status of each run of the job, oldest first. */
    private List<String> runStatuses(ClosingRace race) {
        return fixtures.inTenant(race.society().tenant(), () -> jdbcTemplate.queryForList(
                "SELECT run_number || ':' || status FROM import_verification_run WHERE job_id = ? ORDER BY run_number",
                String.class, race.job()));
    }

    /** Waits until some session waits for an advisory lock, the society's period lock here. */
    private void awaitAdvisoryLockWait() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                            + "AND wait_event_type = 'Lock' AND wait_event = 'advisory'",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no session waited for the society's period lock");
    }

    /**
     * Run 2 is published (MISMATCHED) and not yet committed when the period's close is confirmed. The confirm
     * waits for the society's period lock, then reads run 2 as the latest run and is refused.
     */
    @Test
    void aMismatchedRunPublishedFirstMakesAConcurrentConfirmCloseWaitAndRefuse() throws Exception {
        ClosingRace race = closingAgainstAVerifiedRun();
        UUID tenant = race.society().tenant();
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch commitRun = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> verification = pool.submit(() -> transactions.executeWithoutResult(status -> {
                verifications.verify(tenant, race.society().treasurer().userId(), race.job(), race.content());
                published.countDown();
                try {
                    commitRun.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(published.await(30, TimeUnit.SECONDS)).isTrue();

            Future<AccountingPeriod> confirm = pool.submit(() -> closes.confirmClose(
                    tenant, race.society().secretary().userId(), race.period(), UUID.randomUUID().toString()));
            awaitAdvisoryLockWait();
            assertThat(confirm.isDone()).as("the confirm waits for the run being published").isFalse();

            commitRun.countDown();
            verification.get(30, TimeUnit.SECONDS);
            assertThatThrownBy(() -> confirm.get(30, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(AccountingPeriodConflictException.class)
                    .hasMessageContaining("not verified yet")
                    .hasMessageContaining("MISMATCHED");
        } finally {
            commitRun.countDown();
            pool.shutdownNow();
        }
        assertThat(periodStatus(race)).isEqualTo(PeriodStatus.CLOSING.name());
        assertThat(runStatuses(race)).containsExactly("1:VERIFIED", "2:MISMATCHED");
    }

    /**
     * The confirm holds the society's period lock first, having read run 1 (VERIFIED). Run 2 waits for it
     * after its comparison and before it writes, so the period closes against run 1, and run 2 is then
     * recorded as the latest run, MISMATCHED, for any later close of the period.
     */
    @Test
    void aConfirmCloseHoldingTheLockFirstMakesTheNewRunWaitAndBeRecordedAfterTheClose() throws Exception {
        ClosingRace race = closingAgainstAVerifiedRun();
        UUID tenant = race.society().tenant();
        CountDownLatch confirmed = new CountDownLatch(1);
        CountDownLatch commitClose = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AccountingPeriod> confirm = pool.submit(() -> transactions.execute(status -> {
                AccountingPeriod closed = closes.confirmClose(
                        tenant, race.society().secretary().userId(), race.period(), UUID.randomUUID().toString());
                confirmed.countDown();
                try {
                    commitClose.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return closed;
            }));
            assertThat(confirmed.await(30, TimeUnit.SECONDS)).isTrue();

            Future<?> verification = pool.submit(() -> {
                verifications.verify(tenant, race.society().treasurer().userId(), race.job(), race.content());
            });
            awaitAdvisoryLockWait();
            assertThat(verification.isDone()).as("the run waits for the close holding the lock").isFalse();
            assertThat(runStatuses(race)).containsExactly("1:VERIFIED");

            commitClose.countDown();
            assertThat(confirm.get(30, TimeUnit.SECONDS).status()).isEqualTo(PeriodStatus.CLOSED);
            verification.get(30, TimeUnit.SECONDS);
        } finally {
            commitClose.countDown();
            pool.shutdownNow();
        }
        assertThat(periodStatus(race)).isEqualTo(PeriodStatus.CLOSED.name());
        assertThat(runStatuses(race)).containsExactly("1:VERIFIED", "2:MISMATCHED");
        JsonNode latest = fixtures.read(mockMvc.perform(get("/api/v1/imports/{id}/verifications", race.job())
                        .with(fixtures.as(race.society().treasurer())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("items").get(0);
        assertThat(latest.get("runNumber").asInt()).isEqualTo(2);
        assertThat(latest.get("latest").asBoolean()).isTrue();
    }

    @Test
    void verificationNeedsACommittedImportAndItsOwnFile() throws Exception {
        Society society = society();
        byte[] content = tally(day(1), day(2), Map.of());
        JsonNode previewed = fixtures.read(mockMvc.perform(multipart("/api/v1/imports").file(file(content))
                        .param("kind", "TALLY_XML").with(fixtures.as(society.treasurer())))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        verify(society.treasurer(), id(previewed), content, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-IMPORT"));

        UUID job = committed(society, content);
        verify(society.treasurer(), job, tally(day(1), day(3), Map.of()), UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("SHA-256")));
        assertThat(fixtures.count(society.tenant(), "import_verification_run", "true")).isZero();
    }

    @Test
    void onlyTheTreasurerRunsAVerificationAndTheLedgerReportReadersMayReadIt() throws Exception {
        Society society = society();
        byte[] content = tally(day(1), day(2), Map.of());
        UUID job = committed(society, content);

        verify(society.secretary(), job, content, UUID.randomUUID().toString()).andExpect(status().isForbidden());
        Member accountant = fixtures.member(society.tenant(), "ACCOUNTANT");
        verify(accountant, job, content, UUID.randomUUID().toString()).andExpect(status().isForbidden());
        JsonNode run = verified(society.treasurer(), job, content);

        for (Member reader : List.of(society.secretary(), accountant, fixtures.member(society.tenant(), "AUDITOR"))) {
            mockMvc.perform(get("/api/v1/imports/{id}/verifications/{run}", job, id(run)).with(fixtures.as(reader)))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/imports/{id}/verifications/{run}/lines", job, id(run))
                            .with(fixtures.as(reader)))
                    .andExpect(status().isOk());
        }
        Member resident = fixtures.member(society.tenant());
        mockMvc.perform(get("/api/v1/imports/{id}/verifications", job).with(fixtures.as(resident)))
                .andExpect(status().isForbidden());
    }

    @Test
    void anotherSocietyCannotSeeOrRunTheVerification() throws Exception {
        Society owner = society();
        Society other = society();
        byte[] content = tally(day(1), day(2), Map.of());
        UUID job = committed(owner, content);
        JsonNode run = verified(owner.treasurer(), job, content);

        verify(other.treasurer(), job, content, UUID.randomUUID().toString()).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/imports/{id}/verifications", job).with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/imports/{id}/verifications/{run}/lines", job, id(run))
                        .with(fixtures.as(other.treasurer())))
                .andExpect(status().isNotFound());
        accept(other.treasurer(), job, id(run), 0, "Not mine", UUID.randomUUID().toString())
                .andExpect(status().isNotFound());
        for (String table : List.of("import_verification_run", "import_verification_line")) {
            assertThat(fixtures.count(other.tenant(), table, "true")).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count(owner.tenant(), table, "true")).as(table).isPositive();
        }
    }

    @Test
    void runsAndLinesCannotBeChangedOrDeletedAndCountsMustEqualTheLines() throws Exception {
        Society society = society();
        Map<String, String> closings = Map.of("A-101", "100.00");
        byte[] content = tally(day(1), day(2), closings);
        UUID job = committed(society, content);
        JsonNode run = verified(society.treasurer(), job, content);
        UUID runId = id(run);
        UUID tenant = society.tenant();

        Map<String, String> refused = Map.of(
                "UPDATE import_verification_line SET status = 'MATCHED', reason = NULL, difference_minor = 0 "
                        + "WHERE run_id = '" + runId + "'", "permission denied",
                "UPDATE import_verification_run SET status = 'VERIFIED' WHERE id = '" + runId + "'",
                "only a mismatched verification run can be accepted",
                "UPDATE import_verification_run SET mismatched_count = 0 WHERE id = '" + runId + "'",
                "permission denied",
                "DELETE FROM import_verification_line WHERE run_id = '" + runId + "'", "permission denied",
                "DELETE FROM import_verification_run WHERE id = '" + runId + "'", "permission denied",
                // A line added later, outside its run's transaction.
                "INSERT INTO import_verification_line(tenant_id, run_id, position, checkpoint, as_of_date, "
                        + "account_code, status) VALUES ('" + tenant + "', '" + runId + "', 999, 'OPENING', "
                        + "now()::date, 'IMP-BANK', 'MATCHED')", "written only with their run");
        refused.forEach((sql, message) -> assertThatThrownBy(
                        () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(sql)))
                .as(sql)
                .rootCause()
                .hasMessageContaining(message));
        // A run whose counts do not equal its lines fails when its transaction commits.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                        "INSERT INTO import_verification_run(id, tenant_id, job_id, run_number, status, file_sha256, "
                                + "run_on, line_count, matched_count, mismatched_count, unverifiable_count, created_by) "
                                + "VALUES (?, ?, ?, 99, 'VERIFIED', ?, now()::date, 1, 1, 0, 0, ?)",
                        UUID.randomUUID(), tenant, job, run.get("fileSha256").asString(),
                        society.treasurer().userId())))
                .rootCause()
                .hasMessageContaining("counts must equal its lines");
        for (String table : List.of("import_verification_run", "import_verification_line")) {
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT has_table_privilege(current_user, ?, 'DELETE')", Boolean.class, table)).as(table).isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, table)).as(table).isTrue();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT has_table_privilege(current_user, 'import_verification_line', 'UPDATE')", Boolean.class))
                .isFalse();
        Map<String, Object> unchanged = new HashMap<>(fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap(
                "SELECT status, line_count, mismatched_count FROM import_verification_run WHERE id = ?", runId)));
        assertThat(unchanged).containsEntry("status", "MISMATCHED");
    }
}
