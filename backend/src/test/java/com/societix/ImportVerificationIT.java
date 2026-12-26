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
import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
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
    private final ApprovalEngine approvals;

    @Autowired
    ImportVerificationIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            ImportVerificationService verifications,
            AccountingPeriodCloseService closes,
            ApprovalEngine approvals) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.verifications = verifications;
        this.closes = closes;
        this.transactions = new TransactionTemplate(transactionManager);
        this.approvals = approvals;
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

    // ---- configurable sign-off on accepting a mismatched run (decided 2026-12-26) ----------------------

    private static final String SIGN_OFF = "IMPORT_VERIFICATION_ACCEPTANCE";
    private static final String WHY = "Voucher R-7 was deleted in Tally after the export; confirmed with the auditor";

    private ResultActions definePolicy(Member secretary, String levels) throws Exception {
        return mockMvc.perform(put("/api/v1/approvals/policies/{type}", SIGN_OFF)
                .with(fixtures.as(secretary))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"levels\": " + levels + "}"));
    }

    private ResultActions decide(Member member, UUID round, String decision, long version, String reason)
            throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("decision", decision, "expectedVersion", version));
        if (reason != null) {
            body.put("reason", reason);
        }
        return mockMvc.perform(post("/api/v1/approvals/{round}/decisions", round)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    private JsonNode inbox(Member member) throws Exception {
        return fixtures.read(mockMvc.perform(get("/api/v1/approvals/inbox").with(fixtures.as(member)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("items");
    }

    private JsonNode run(Member member, UUID job, UUID run) throws Exception {
        return fixtures.read(mockMvc.perform(get("/api/v1/imports/{id}/verifications/{run}", job, run)
                        .with(fixtures.as(member)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode requested(Member treasurer, UUID job, UUID run) throws Exception {
        return fixtures.read(accept(treasurer, job, run, 0, WHY, UUID.randomUUID().toString())
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("MISMATCHED"))
                .andExpect(jsonPath("$.acceptance").isEmpty())
                .andExpect(jsonPath("$.signOff.status").value("PENDING"))
                .andExpect(jsonPath("$.signOff.requestedBy").value(treasurer.userId().toString()))
                .andExpect(jsonPath("$.signOff.reason").value(WHY))
                .andReturn().getResponse().getContentAsString()).get("signOff");
    }

    /** A committed import that runs across the end of an earlier open period, and its MISMATCHED run. */
    private record Mismatch(Society society, long period, UUID job, UUID run, byte[] content) {}

    private Mismatch mismatchAcrossAPeriod() throws Exception {
        Society society = society();
        LocalDate firstPeriod = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "SELECT min(starts_on) FROM accounting_period", LocalDate.class));
        LocalDate periodEnd = firstPeriod.minusDays(1);
        long period = fixtures.inTenant(society.tenant(), () -> jdbcTemplate.queryForObject(
                "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES (?, ?, ?) RETURNING id",
                Long.class, society.tenant(), firstPeriod.minusMonths(1), periodEnd));
        byte[] content = tally(periodEnd, firstPeriod, Map.of("A-101", "100.00"));
        UUID job = committed(society, content);
        JsonNode run = verified(society.treasurer(), job, content);
        assertThat(run.get("status").asString()).isEqualTo("MISMATCHED");
        return new Mismatch(society, period, job, id(run), content);
    }

    private ResultActions startClose(Mismatch mismatch) throws Exception {
        return mockMvc.perform(post("/api/v1/accounting-periods/{id}/start-close", mismatch.period())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .with(fixtures.as(mismatch.society().treasurer())));
    }

    private void closeIsRefused(Mismatch mismatch) throws Exception {
        startClose(mismatch)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("not verified")));
    }

    @Test
    void theDefaultSignOffPolicyIsTheTreasurerAloneAsBefore() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        mockMvc.perform(get("/api/v1/approvals/policies/{type}", SIGN_OFF).with(fixtures.as(society.secretary())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.levels").isEmpty());
        closeIsRefused(mismatch);

        accept(society.treasurer(), mismatch.job(), mismatch.run(), 0, WHY, UUID.randomUUID().toString())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.acceptance.acceptedBy").value(society.treasurer().userId().toString()))
                .andExpect(jsonPath("$.acceptance.reason").value(WHY))
                .andExpect(jsonPath("$.signOff").isEmpty());
        assertThat(fixtures.count(society.tenant(), "approval_round", "subject_type = ?", SIGN_OFF)).isZero();
        assertThat(inbox(society.secretary())).isEmpty();
        startClose(mismatch).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSING"));

        // Only this subject type may go back to no levels; payouts still need one, and this one has no amount.
        definePolicy(society.secretary(), "[]").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mockMvc.perform(put("/api/v1/approvals/policies/PAYOUT").with(fixtures.as(society.secretary()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"levels\": []}"))
                .andExpect(status().isBadRequest());
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1}, {\"thresholdMinor\": 100, \"requiredApprovals\": 1}]")
                .andExpect(status().isBadRequest());
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"AUDITOR\"}]")
                .andExpect(status().isBadRequest());
        definePolicy(society.treasurer(), "[{\"requiredApprovals\": 1}]").andExpect(status().isForbidden());
    }

    @Test
    void aTwoLevelPolicyNeedsBothLevelsBeforeTheRunIsAcceptedAndTheCloseGoesAhead() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        Member committee = fixtures.member(society.tenant(), "COMMITTEE_MEMBER");
        definePolicy(society.secretary(), """
                [{"requiredApprovals": 1, "approverRole": "SECRETARY"},
                 {"requiredApprovals": 1, "approverRole": "COMMITTEE_MEMBER"}]
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.levels[0].approverRole").value("SECRETARY"))
                .andExpect(jsonPath("$.levels[1].thresholdMinor").isEmpty());

        JsonNode signOff = requested(society.treasurer(), mismatch.job(), mismatch.run());
        UUID round = UUID.fromString(signOff.get("roundId").asString());
        assertThat(signOff.get("finalLevel").asInt()).isEqualTo(2);
        assertThat(signOff.get("approverRole").asString()).isEqualTo("SECRETARY");
        closeIsRefused(mismatch);

        // Level 1 is the secretary's: the committee member neither sees it nor decides it; the maker never does.
        assertThat(inbox(committee)).isEmpty();
        assertThat(inbox(society.treasurer())).isEmpty();
        assertThat(inbox(society.secretary())).hasSize(1);
        decide(committee, round, "APPROVE", 1, null).andExpect(status().isForbidden());
        decide(society.treasurer(), round, "APPROVE", 1, null).andExpect(status().isConflict());
        // The database refuses an acceptance while the round is pending, whatever path tries.
        assertThatThrownBy(() -> fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                        "UPDATE import_verification_run SET status = 'ACCEPTED', accepted_by = ?, accepted_at = now(), "
                                + "acceptance_reason = 'x' WHERE id = ?", society.treasurer().userId(), mismatch.run())))
                .rootCause()
                .hasMessageContaining("pending sign-off round");

        decide(society.secretary(), round, "APPROVE", 1, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.currentLevel").value(2))
                .andExpect(jsonPath("$.approverRole").value("COMMITTEE_MEMBER"));
        assertThat(run(society.secretary(), mismatch.job(), mismatch.run()).get("status").asString())
                .isEqualTo("MISMATCHED");
        closeIsRefused(mismatch);
        assertThat(inbox(society.secretary())).isEmpty();
        assertThat(inbox(committee)).hasSize(1);

        decide(committee, round, "APPROVE", 2, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        JsonNode accepted = run(society.secretary(), mismatch.job(), mismatch.run());
        assertThat(accepted.get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(accepted.get("acceptance").get("acceptedBy").asString())
                .isEqualTo(society.treasurer().userId().toString());
        assertThat(accepted.get("acceptance").get("reason").asString()).isEqualTo(WHY);
        assertThat(accepted.get("signOff").get("status").asString()).isEqualTo("APPROVED");
        assertThat(audits(society.tenant(), "IMPORT_MISMATCH_ACCEPTED", mismatch.run())).isEqualTo(1);
        startClose(mismatch).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSING"));
    }

    @Test
    void aRejectedSignOffLeavesTheRunUnacceptedAndANamedPersonDecidesAlone() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        Member otherSecretary = fixtures.member(society.tenant(), "SECRETARY");
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \""
                + society.secretary().userId() + "\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());

        assertThat(inbox(otherSecretary)).isEmpty();
        decide(otherSecretary, round, "REJECT", 1, "Not me").andExpect(status().isForbidden());
        decide(society.secretary(), round, "REJECT", 1, null).andExpect(status().isBadRequest());
        decide(society.secretary(), round, "REJECT", 1, "Ask the auditor to confirm R-7 first")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        JsonNode rejected = run(society.treasurer(), mismatch.job(), mismatch.run());
        assertThat(rejected.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(rejected.get("acceptance").isNull()).isTrue();
        assertThat(rejected.get("signOff").get("status").asString()).isEqualTo("REJECTED");
        assertThat(audits(society.tenant(), "IMPORT_MISMATCH_ACCEPTED", mismatch.run())).isZero();
        closeIsRefused(mismatch);

        // The treasurer may ask again, which opens a new round.
        UUID again = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());
        assertThat(again).isNotEqualTo(round);
    }

    @Test
    void aPolicyNamingOnePersonAtTwoLevelsIsRefusedSinceEachPersonDecidesOncePerRound() throws Exception {
        Society society = society();
        Member committee = fixtures.member(society.tenant(), "COMMITTEE_MEMBER");
        String secretary = society.secretary().userId().toString();
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"},"
                + " {\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"}]")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("same approverUserId")));
        // The same for a payout policy, even when the later level applies only above a threshold.
        mockMvc.perform(put("/api/v1/approvals/policies/PAYOUT").with(fixtures.as(society.secretary()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"levels\": [{\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"},"
                                + " {\"thresholdMinor\": 100000, \"requiredApprovals\": 1, \"approverUserId\": \""
                                + secretary + "\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("same approverUserId")));
        mockMvc.perform(get("/api/v1/approvals/policies/{type}", SIGN_OFF).with(fixtures.as(society.secretary())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));

        // Two different people, one at each level, is a policy that can be completed.
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"},"
                + " {\"requiredApprovals\": 1, \"approverUserId\": \"" + committee.userId() + "\"}]")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));
    }

    /**
     * A sign-off that no one could complete is refused with 409 and never opened, so nothing is left
     * pending: the run stays an ordinary unaccepted MISMATCHED run, and once the policy is fixed it is
     * signed off and the period closes.
     */
    @Test
    void aSignOffNoOneCouldCompleteIsNeverOpenedSoItCannotHoldThePeriodCloseForGood() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        Member treasurer = society.treasurer();
        String secretary = society.secretary().userId().toString();

        // The named approver is the treasurer who asks: the maker never decides.
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \""
                + treasurer.userId() + "\"}]").andExpect(status().isOk());
        accept(treasurer, mismatch.job(), mismatch.run(), 0, WHY, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("names the person making this request")));
        nothingIsPending(mismatch);

        // Only treasurers sign off, and the society's one treasurer is the maker.
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"TREASURER\"}]")
                .andExpect(status().isOk());
        accept(treasurer, mismatch.job(), mismatch.run(), 0, WHY, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("Level 1")))
                .andExpect(jsonPath("$.detail").value(containsString("cannot be completed")));
        nothingIsPending(mismatch);

        // A secretary, then the secretary by name: the society's one secretary can fill only one of them.
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"SECRETARY\"},"
                + " {\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"}]")
                .andExpect(status().isOk());
        accept(treasurer, mismatch.job(), mismatch.run(), 0, WHY, UUID.randomUUID().toString())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("cannot be completed")));
        nothingIsPending(mismatch);

        // With a policy someone can complete, the same request opens a round, is signed off, and the period closes.
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \"" + secretary + "\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(treasurer, mismatch.job(), mismatch.run()).get("roundId").asString());
        decide(society.secretary(), round, "APPROVE", 1, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(run(treasurer, mismatch.job(), mismatch.run()).get("status").asString()).isEqualTo("ACCEPTED");
        startClose(mismatch).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSING"));
    }

    /**
     * A round that opened with a way to completion keeps one. Alex, named at level 2, is also allowed at the
     * unrestricted level 1, but once Alex decided there, the one-decision rule would leave level 2 with no
     * one, so Alex's level-1 approval is refused and the round is not in Alex's inbox until level 2.
     */
    @Test
    void anApprovalThatWouldLeaveANamedLaterLevelWithNoOneIsRefusedAndNotOffered() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        Member alex = fixtures.member(society.tenant(), "COMMITTEE_MEMBER");
        Member bea = fixtures.member(society.tenant(), "COMMITTEE_MEMBER");
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1},"
                + " {\"requiredApprovals\": 1, \"approverUserId\": \"" + alex.userId() + "\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());

        assertThat(inbox(alex)).isEmpty();
        assertThat(inbox(bea)).hasSize(1);
        assertThat(inbox(society.secretary())).hasSize(1);
        decide(alex, round, "APPROVE", 1, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("would leave level 2")));
        assertThat(fixtures.count(society.tenant(), "approval_decision", "round_id = ?", round)).isZero();

        // Bea approves level 1 at the version Alex saw, since nothing was recorded; then Alex completes level 2.
        decide(bea, round, "APPROVE", 1, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.currentLevel").value(2))
                .andExpect(jsonPath("$.approverUserId").value(alex.userId().toString()));
        assertThat(inbox(bea)).isEmpty();
        assertThat(inbox(alex)).hasSize(1);
        decide(alex, round, "APPROVE", 2, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(run(society.treasurer(), mismatch.job(), mismatch.run()).get("status").asString())
                .isEqualTo("ACCEPTED");
        startClose(mismatch).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSING"));
    }

    /**
     * The same with roles: level 2 needs two secretaries and the society has two, one of whom is also a
     * committee member allowed at level 1. Their level-1 approval would leave one secretary for two
     * approvals, so it is refused and not offered; their rejection is still allowed. With the plain
     * committee member at level 1, both secretaries complete level 2.
     */
    @Test
    void anApprovalThatWouldExhaustALaterLevelsRoleIsRefusedButARejectionIsNot() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        Member both = fixtures.member(society.tenant(), "SECRETARY", "COMMITTEE_MEMBER");
        Member committee = fixtures.member(society.tenant(), "COMMITTEE_MEMBER");
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"COMMITTEE_MEMBER\"},"
                + " {\"requiredApprovals\": 2, \"approverRole\": \"SECRETARY\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());

        assertThat(inbox(both)).isEmpty();
        assertThat(inbox(committee)).hasSize(1);
        decide(both, round, "APPROVE", 1, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("would leave level 2")));
        decide(both, round, "REJECT", 1, "R-7 needs the auditor's note first")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(run(society.treasurer(), mismatch.job(), mismatch.run()).get("status").asString())
                .isEqualTo("MISMATCHED");

        UUID again = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());
        assertThat(inbox(both)).isEmpty();
        decide(committee, again, "APPROVE", 1, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentLevel").value(2))
                .andExpect(jsonPath("$.approverRole").value("SECRETARY"));
        assertThat(inbox(both)).hasSize(1);
        assertThat(inbox(society.secretary())).hasSize(1);
        decide(society.secretary(), again, "APPROVE", 2, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.approvalsAtLevel").value(1));
        decide(both, again, "APPROVE", 3, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(run(society.treasurer(), mismatch.job(), mismatch.run()).get("status").asString())
                .isEqualTo("ACCEPTED");
    }

    /** No round, no acceptance request and nothing in anyone's inbox: only the import itself holds the close. */
    private void nothingIsPending(Mismatch mismatch) throws Exception {
        Society society = mismatch.society();
        assertThat(fixtures.count(society.tenant(), "approval_round", "subject_type = ?", SIGN_OFF)).isZero();
        assertThat(fixtures.count(society.tenant(), "import_verification_acceptance_request", "true")).isZero();
        JsonNode unchanged = run(society.treasurer(), mismatch.job(), mismatch.run());
        assertThat(unchanged.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(unchanged.get("acceptance").isNull()).isTrue();
        assertThat(unchanged.get("signOff").isNull()).isTrue();
        assertThat(inbox(society.secretary())).isEmpty();
        closeIsRefused(mismatch);
    }

    @Test
    void aNewerRunClosesThePendingSignOffRound() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society society = mismatch.society();
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"SECRETARY\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(society.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());

        JsonNode second = verified(society.treasurer(), mismatch.job(), mismatch.content());
        assertThat(second.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(second.get("signOff").isNull()).isTrue();
        assertThat(inbox(society.secretary())).isEmpty();
        decide(society.secretary(), round, "APPROVE", 1, null).andExpect(status().isConflict());

        JsonNode first = run(society.secretary(), mismatch.job(), mismatch.run());
        assertThat(first.get("latest").asBoolean()).isFalse();
        assertThat(first.get("status").asString()).isEqualTo("MISMATCHED");
        assertThat(first.get("signOff").get("status").asString()).isEqualTo("CLOSED");
        closeIsRefused(mismatch);
    }

    /**
     * The last sign-off holds the society's period lock, not yet committed, when the period's close is
     * confirmed. The confirm waits, then reads the run as ACCEPTED and closes the period.
     */
    @Test
    void aLastSignOffPublishedFirstMakesAConcurrentConfirmCloseWaitAndThenClose() throws Exception {
        ClosingRace race = closingAgainstAVerifiedRun();
        Society society = race.society();
        UUID tenant = society.tenant();
        JsonNode second = verified(society.treasurer(), race.job(), race.content());
        assertThat(second.get("status").asString()).isEqualTo("MISMATCHED");
        Member committee = fixtures.member(tenant, "COMMITTEE_MEMBER");
        definePolicy(society.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"COMMITTEE_MEMBER\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(society.treasurer(), race.job(), id(second)).get("roundId").asString());
        // Until the round is approved, the close guard refuses the confirm.
        assertThatThrownBy(() -> closes.confirmClose(
                        tenant, society.secretary().userId(), race.period(), UUID.randomUUID().toString()))
                .isInstanceOf(AccountingPeriodConflictException.class)
                .hasMessageContaining("not verified yet");

        CountDownLatch decided = new CountDownLatch(1);
        CountDownLatch commitDecision = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> decision = pool.submit(() -> transactions.executeWithoutResult(status -> {
                approvals.decide(tenant, round, committee.userId(), ApprovalDecisionType.APPROVE, null, 1);
                decided.countDown();
                try {
                    commitDecision.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(decided.await(30, TimeUnit.SECONDS)).isTrue();

            Future<AccountingPeriod> confirm = pool.submit(() -> closes.confirmClose(
                    tenant, society.secretary().userId(), race.period(), UUID.randomUUID().toString()));
            awaitAdvisoryLockWait();
            assertThat(confirm.isDone()).as("the confirm waits for the sign-off being published").isFalse();

            commitDecision.countDown();
            decision.get(30, TimeUnit.SECONDS);
            assertThat(confirm.get(30, TimeUnit.SECONDS).status()).isEqualTo(PeriodStatus.CLOSED);
        } finally {
            commitDecision.countDown();
            pool.shutdownNow();
        }
        assertThat(periodStatus(race)).isEqualTo(PeriodStatus.CLOSED.name());
        assertThat(runStatuses(race)).containsExactly("1:VERIFIED", "2:ACCEPTED");
    }

    @Test
    void anotherSocietyCannotSeeDecideOrNameSomeoneForTheSignOff() throws Exception {
        Mismatch mismatch = mismatchAcrossAPeriod();
        Society owner = mismatch.society();
        Society other = society();
        definePolicy(owner.secretary(), "[{\"requiredApprovals\": 1, \"approverRole\": \"SECRETARY\"}]")
                .andExpect(status().isOk());
        UUID round = UUID.fromString(requested(owner.treasurer(), mismatch.job(), mismatch.run())
                .get("roundId").asString());

        assertThat(inbox(other.secretary())).isEmpty();
        mockMvc.perform(get("/api/v1/approvals/{round}", round).with(fixtures.as(other.secretary())))
                .andExpect(status().isNotFound());
        decide(other.secretary(), round, "APPROVE", 1, null).andExpect(status().isNotFound());
        // The other society's policy is its own, and cannot name the owner's secretary.
        mockMvc.perform(get("/api/v1/approvals/policies/{type}", SIGN_OFF).with(fixtures.as(other.secretary())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.levels").isEmpty());
        definePolicy(other.secretary(), "[{\"requiredApprovals\": 1, \"approverUserId\": \""
                + owner.secretary().userId() + "\"}]")
                .andExpect(status().isBadRequest());

        String table = "import_verification_acceptance_request";
        assertThat(fixtures.count(other.tenant(), table, "true")).isZero();
        assertThat(fixtures.count(null, table, "true")).isZero();
        assertThat(fixtures.count(owner.tenant(), table, "true")).isEqualTo(1);
        assertThatThrownBy(() -> fixtures.inTenant(other.tenant(), () -> jdbcTemplate.update(
                        "INSERT INTO import_verification_acceptance_request(tenant_id, round_id, run_id, requested_by, "
                                + "reason) VALUES (?, ?, ?, ?, 'x')",
                        owner.tenant(), round, mismatch.run(), owner.treasurer().userId())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                Boolean.class, table)).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT has_table_privilege(current_user, ?, 'DELETE') OR has_table_privilege(current_user, ?, 'UPDATE')",
                Boolean.class, table, table)).isFalse();

        decide(owner.secretary(), round, "APPROVE", 1, null).andExpect(status().isOk());
        assertThat(run(owner.secretary(), mismatch.job(), mismatch.run()).get("status").asString())
                .isEqualTo("ACCEPTED");
    }
}
