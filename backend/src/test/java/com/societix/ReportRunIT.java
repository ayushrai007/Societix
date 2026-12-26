package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.reports.ReportDefinition;
import com.societix.platform.reports.ReportTable;
import com.societix.platform.reports.internal.ReportRuns;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.internal.LedgerAdjustmentService;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-25 report runs: accepted at once, prepared in the background, downloaded by grant, purged on expiry. */
@SpringBootTest(properties = {"societix.outbox.poller.enabled=false", "societix.reports.snapshot-timeout-seconds=3"})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, ReportRunIT.TestReports.class})
class ReportRunIT {

    private static final LocalDate YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC())).minusYears(1);
    private static final String RUNS = "/api/v1/report-runs";
    private static final String RUN = "/api/v1/report-runs/{id}";
    private static final String DOWNLOAD = "/api/v1/report-runs/{id}/download";
    private static final String TREASURER = "TREASURER";
    private static final List<String> ALL_TYPES = List.of("BALANCE_SHEET", "BANK_BOOK", "CASH_BOOK", "DAY_BOOK",
            "GENERAL_LEDGER", "GST_SUMMARY", "INCOME_AND_EXPENDITURE", "TDS_PAYABLE", "TRIAL_BALANCE");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired LedgerAdjustmentService adjustments;
    @Autowired ReportRuns reportRuns;
    @Autowired List<DueWorkJob> jobs;
    @Autowired Flyway flyway;

    // Acceptance: POST /api/v1/report-runs returns 202 with a status link; repeating with the same
    // Idempotency-Key returns the same run. Mandatory idempotency.
    @Test
    void aRunIsAcceptedAtOnceAndTheSameKeyReturnsTheSameRun() throws Exception {
        Fixture f = ledger();
        Map<String, Object> request = request("GENERAL_LEDGER", "CSV", Map.of("accountCode", "1000", "from", YEAR, "to",
                YEAR.plusDays(60)));
        String key = UUID.randomUUID().toString();

        JsonNode accepted = json(run(f, f.treasurer, TREASURER, key, request)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.parameters.accountCode").value("1000"))
                .andExpect(jsonPath("$.asOf").isEmpty())
                .andExpect(jsonPath("$.downloadLink").isEmpty()));
        UUID id = UUID.fromString(accepted.get("id").asString());
        assertThat(accepted.get("statusLink").asString()).isEqualTo(RUNS + "/" + id);
        run(f, f.treasurer, TREASURER, key, request)
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", RUNS + "/" + id))
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id.toString()));
        run(f, f.treasurer, TREASURER, key, request("DAY_BOOK", "CSV", Map.of("date", YEAR)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(count(f, "report_run", "true")).isEqualTo(1);
        assertThat(count(f, "outbox", "event_type = 'platform.report-run.requested'")).isZero();
        inSociety(f.society, () -> jdbc.update("UPDATE report_run SET next_attempt_at = '2000-01-01' WHERE id = ?", id));
        assertThat(jdbc.queryForObject("SELECT run_id FROM report_run_next_pending()", UUID.class)).isEqualTo(id);
        // The request itself is logged as an export, once.
        assertThat(count(f, "access_log", "kind = 'EXPORT' and subject_type = 'report_run' and subject_id = ?"
                + " and purpose = 'Report run GENERAL_LEDGER'", id)).isEqualTo(1);
        // The status link resolves for the requester.
        mvc.perform(get(RUN, id).with(actor(f, f.treasurer, TREASURER))).andExpect(status().isOk());

        // Refused before anything is recorded: no key, an unknown report, and parameters that do not fit.
        mvc.perform(post(RUNS).with(actor(f, f.treasurer, TREASURER)).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(request))).andExpect(status().isBadRequest());
        refused(f, request("PAYROLL", "CSV", Map.of()));
        refused(f, request("GENERAL_LEDGER", "PDF", Map.of("accountCode", "1000", "from", YEAR, "to", YEAR)));
        refused(f, request("GENERAL_LEDGER", "CSV", Map.of("from", YEAR, "to", YEAR)));
        refused(f, request("DAY_BOOK", "CSV", Map.of("date", "yesterday")));
        refused(f, request("TRIAL_BALANCE", "CSV", Map.of("from", YEAR.plusDays(5), "to", YEAR)));
        refused(f, request("TRIAL_BALANCE", "CSV", Map.of("from", YEAR, "to", YEAR, "unitId", "x")));
        // A role no report allows, and a role this report does not allow.
        run(f, f.treasurer, "OWNER", UUID.randomUUID().toString(), request).andExpect(status().isForbidden());
        run(f, f.treasurer, "SECRETARY", UUID.randomUUID().toString(),
                request("TDS_PAYABLE", "CSV", Map.of("from", YEAR, "to", YEAR))).andExpect(status().isForbidden());
        mvc.perform(get(RUNS + "/types").with(actor(f, f.treasurer, "SECRETARY")))
                .andExpect(jsonPath("$.items.length()").value(7))
                .andExpect(jsonPath("$.items[?(@ == 'TDS_PAYABLE')]").isEmpty());
        assertThat(count(f, "report_run", "true")).isEqualTo(1);
    }

    // Acceptance: GET /api/v1/report-runs/{id}/download rechecks the caller's role and returns a
    // short-lived grant; every download is logged. Acceptance: every export carries a header row with
    // society name, as-of time and requester.
    @Test
    void theFileIsPreparedInTheBackgroundAndOnlyItsRequesterDownloadsItWithTheRoleCheckedAgain() throws Exception {
        Fixture f = ledger();
        UUID id = requested(f, request("GENERAL_LEDGER", "CSV", Map.of("accountCode", "5000", "from", YEAR, "to",
                YEAR.plusDays(60))));
        // Not ready yet: there is nothing to download.
        mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER))).andExpect(status().isConflict());

        work(f);
        JsonNode ready = json(mvc.perform(get(RUN, id).with(actor(f, f.treasurer, TREASURER)))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.attempt").value(1))
                .andExpect(jsonPath("$.fileSha256").isNotEmpty())
                .andExpect(jsonPath("$.downloadLink").value(RUNS + "/" + id + "/download")));
        assertThat(Instant.parse(ready.get("asOf").asString())).isCloseTo(Instant.now(), within(1, ChronoUnit.MINUTES));
        // The file is kept for seven days.
        assertThat(Instant.parse(ready.get("expiresAt").asString()))
                .isCloseTo(Instant.now().plus(Duration.ofDays(7)), within(1, ChronoUnit.MINUTES));

        JsonNode grant = json(mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER)))
                .andExpect(status().isOk()));
        assertThat(Instant.parse(grant.get("expiresAt").asString()))
                .isCloseTo(Instant.now().plus(Duration.ofMinutes(5)), within(1, ChronoUnit.MINUTES));
        String[] lines = csv(grant).split("\r\n");
        assertThat(lines[0]).startsWith("\uFEFFSociety,Report Run Test " + f.society + ",Report,General ledger,As of,"
                + ready.get("asOf").asString().substring(0, 19))
                .contains(",Requested by,Meera Treasurer,").contains("accountCode=5000");
        assertThat(lines[1]).startsWith("Account code,Account name,Date,");
        assertThat(lines[2]).contains("Opening balance");
        // Three expense entries in the range, between the opening and closing balance rows.
        assertThat(lines).hasSize(7);
        assertThat(lines[3]).contains(YEAR.plusDays(10).toString()).contains(",1500,0,");
        assertThat(lines[6]).contains("Closing balance").endsWith(",4000");

        // Every grant is logged, and the file belongs to the run.
        mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER))).andExpect(status().isOk());
        assertThat(count(f, "access_log", "kind = 'DOWNLOAD'")).isEqualTo(2);
        assertThat(count(f, "stored_file", "purpose = 'REPORT_EXPORT' and owner_record_type = 'report_run'"
                + " and owner_record_id = ? and status = 'AVAILABLE'", id)).isEqualTo(1);
        assertThat(count(f, "report_run", """
                id = ? and expires_at = (select delete_after from stored_file
                    where stored_file.tenant_id = report_run.tenant_id and stored_file.id = report_run.file_id)
                """, id)).isEqualTo(1);
    }

    // Acceptance: the download rechecks the caller's role. A run is visible only to its requester.
    @Test
    void aRunIsHiddenFromOtherMembersAndTheRoleIsCheckedAgainstTheReportAtDownload() throws Exception {
        Fixture f = ledger();
        UUID id = requested(f, request("GENERAL_LEDGER", "CSV", Map.of("accountCode", "5000", "from", YEAR, "to",
                YEAR.plusDays(60))));
        work(f);

        // Another member with the same role sees nothing; the requester without the role is refused.
        mvc.perform(get(RUN, id).with(actor(f, f.auditor, "AUDITOR"))).andExpect(status().isNotFound());
        mvc.perform(get(DOWNLOAD, id).with(actor(f, f.auditor, "AUDITOR"))).andExpect(status().isNotFound());
        mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, "OWNER"))).andExpect(status().isForbidden());
        // The role is checked against this report, not just any report: TDS is not for the Secretary.
        UUID tds = requested(f, request("TDS_PAYABLE", "CSV", Map.of("from", YEAR, "to", YEAR.plusDays(60))));
        work(f);
        mvc.perform(get(DOWNLOAD, tds).with(actor(f, f.treasurer, "SECRETARY"))).andExpect(status().isForbidden());
        mvc.perform(get(DOWNLOAD, tds).with(actor(f, f.treasurer, TREASURER))).andExpect(status().isOk());
        assertThat(count(f, "access_log", "kind = 'DOWNLOAD'")).isEqualTo(1);

        // A repeated dispatch prepares nothing again.
        reportRuns.execute(f.society, id);
        reportRuns.execute(f.society, tds);
        assertThat(count(f, "stored_file", "purpose = 'REPORT_EXPORT'")).isEqualTo(2);
    }

    // Acceptance: CSV cells starting with =, +, - or @ are prefixed so spreadsheets do not evaluate them.
    @Test
    void ledgerTextThatLooksLikeAFormulaIsPrefixedInBothFormats() throws Exception {
        Fixture f = fixture();
        adjustments.post(f.society, f.treasurer, YEAR.plusDays(3), "Formula test",
                List.of(new JournalLine("5000", 700, 0, "=HYPERLINK(\"http://evil.example\")"),
                        new JournalLine("5000", 300, 0, "@SUM(A1:A9)"), new JournalLine("1000", 0, 1_000, "-2+3")), "x1");
        UUID csvRun = requested(f, request("DAY_BOOK", "CSV", Map.of("date", YEAR.plusDays(3))));
        UUID xlsxRun = requested(f, request("DAY_BOOK", "XLSX", Map.of("date", YEAR.plusDays(3))));
        work(f);

        String csv = csv(json(mvc.perform(get(DOWNLOAD, csvRun).with(actor(f, f.treasurer, TREASURER)))));
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://evil.example\"\")\"").contains("'@SUM(A1:A9)").contains("'-2+3");
        for (String line : csv.split("\r\n")) {
            assertThat(line.split(",")).noneMatch(cell -> cell.matches("^\"?[=+@].*"));
        }
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(
                bytes(json(mvc.perform(get(DOWNLOAD, xlsxRun).with(actor(f, f.treasurer, TREASURER)))))))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(3).getStringCellValue()).isEqualTo("Day book");
            List<String> memos = new java.util.ArrayList<>();
            for (int row = 2; row <= 4; row++) {
                memos.add(sheet.getRow(row).getCell(8).getStringCellValue());
            }
            assertThat(memos).containsExactlyInAnyOrder("'=HYPERLINK(\"http://evil.example\")", "'@SUM(A1:A9)", "'-2+3");
            assertThat(sheet.getRow(5).getCell(6).getNumericCellValue()).isEqualTo(1_000d);
        }
    }

    // Every built ledger report runs, in both formats, with the stamp row.
    @Test
    void everyLedgerReportRunsInBothFormats() throws Exception {
        Fixture f = ledger();
        mvc.perform(get(RUNS + "/types").with(actor(f, f.treasurer, TREASURER)))
                .andExpect(jsonPath("$.items.length()").value(9));
        Map<String, Object> range = Map.of("from", YEAR, "to", YEAR.plusDays(60));
        for (String type : ALL_TYPES) {
            Map<String, Object> parameters = switch (type) {
                case "GENERAL_LEDGER" -> Map.of("accountCode", "1000", "from", YEAR, "to", YEAR.plusDays(60));
                case "DAY_BOOK" -> Map.of("date", YEAR.plusDays(10));
                default -> range;
            };
            UUID csvRun = requested(f, request(type, "CSV", parameters));
            UUID xlsxRun = requested(f, request(type, "XLSX", parameters));
            work(f);
            String csv = csv(json(mvc.perform(get(DOWNLOAD, csvRun).with(actor(f, f.treasurer, TREASURER)))
                    .andExpect(status().isOk())));
            assertThat(csv.split("\r\n")[0]).as(type).startsWith("\uFEFFSociety,Report Run Test")
                    .contains(",Requested by,Meera Treasurer,");
            // At least the stamp row and the column names; a book with no account has no more.
            assertThat(csv.split("\r\n")).as(type).hasSizeGreaterThanOrEqualTo(2);
            try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(
                    bytes(json(mvc.perform(get(DOWNLOAD, xlsxRun).with(actor(f, f.treasurer, TREASURER)))))))) {
                assertThat(workbook.getSheetAt(0).getRow(0).getCell(7).getStringCellValue()).as(type).isEqualTo("Meera Treasurer");
                assertThat(workbook.getSheetAt(0).getLastRowNum()).as(type).isEqualTo(csv.split("\r\n").length - 1);
            }
        }
        // The fiscal-year trial balance is the same report with a financialYear.
        UUID yearly = requested(f, request("TRIAL_BALANCE", "CSV",
                Map.of("financialYear", YEAR.getYear() + "-" + "%02d".formatted((YEAR.getYear() + 1) % 100))));
        work(f);
        assertThat(csv(json(mvc.perform(get(DOWNLOAD, yearly).with(actor(f, f.treasurer, TREASURER))))))
                .contains("Opening balance (paise)");
        assertThat(count(f, "report_run", "status = 'READY'")).isEqualTo(19);
    }

    // Acceptance: expired files are purged. A READY run becomes EXPIRED when its file is purged.
    @Test
    void anExpiredFileIsPurgedAndItsRunBecomesExpired() throws Exception {
        Fixture f = ledger();
        UUID id = requested(f, request("TRIAL_BALANCE", "CSV", Map.of("from", YEAR, "to", YEAR.plusDays(60))));
        work(f);
        JsonNode grant = json(mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER))));
        mvc.perform(get(URI.create(grant.get("url").asString()))).andExpect(status().isOk());

        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        owner.update("UPDATE stored_file SET delete_after = now() - interval '1 minute' WHERE tenant_id = ?", f.society);
        owner.update("UPDATE report_run SET expires_at = now() - interval '1 minute' WHERE tenant_id = ?", f.society);
        jobs.stream().filter(job -> job.jobKey().equals("platform.file-retention")).findFirst().orElseThrow().runDueWork();

        assertThat(count(f, "stored_file", "purpose = 'REPORT_EXPORT' and status = 'DELETED'")).isEqualTo(1);
        mvc.perform(get(URI.create(grant.get("url").asString()))).andExpect(status().isNotFound());
        mvc.perform(get(RUN, id).with(actor(f, f.treasurer, TREASURER)))
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.downloadLink").isEmpty());
        mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        // An expired run is final.
        assertSqlState("23514", () -> inSociety(f.society, () -> jdbc.update(
                "update report_run set status = 'READY' where id = ?", id)));
    }

    @Test
    void aRunWhoseParametersCannotBeRunFailsWithoutAFile() throws Exception {
        Fixture f = ledger();
        UUID noAccount = requested(f, request("GENERAL_LEDGER", "CSV", Map.of("accountCode", "9999", "from", YEAR, "to",
                YEAR.plusDays(5))));
        UUID tooLong = requested(f, request("CASH_BOOK", "XLSX", Map.of("from", YEAR.minusYears(2), "to", YEAR)));
        work(f);

        for (UUID id : List.of(noAccount, tooLong)) {
            mvc.perform(get(RUN, id).with(actor(f, f.treasurer, TREASURER)))
                    .andExpect(jsonPath("$.status").value("FAILED"))
                    .andExpect(jsonPath("$.errorCode").value("INVALID_PARAMETERS"))
                    .andExpect(jsonPath("$.finishedAt").isNotEmpty());
            mvc.perform(get(DOWNLOAD, id).with(actor(f, f.treasurer, TREASURER))).andExpect(status().isConflict());
        }
        assertThat(count(f, "stored_file", "true")).isZero();
        work(f);
        assertThat(count(f, "report_run", "status = 'FAILED' and attempt = 1")).isEqualTo(2);
    }

    @Test
    void aTimedOutSnapshotCanBeRetried() throws Exception {
        Fixture f = fixture();
        UUID id = UUID.fromString(json(run(f, f.auditor, "AUDITOR", UUID.randomUUID().toString(),
                request("TEST_TIMEOUT", "CSV", Map.of())).andExpect(status().isAccepted())).get("id").asString());

        assertSqlState("57014", () -> reportRuns.execute(f.society, id));
        mvc.perform(get(RUN, id).with(actor(f, f.auditor, "AUDITOR")))
                .andExpect(jsonPath("$.status").value("RUNNING")).andExpect(jsonPath("$.attempt").value(1));
        assertThat(count(f, "stored_file", "true")).isZero();

        inSociety(f.society, () -> jdbc.update("UPDATE report_run SET next_attempt_at = now() WHERE id = ?", id));
        work(f);
        mvc.perform(get(RUN, id).with(actor(f, f.auditor, "AUDITOR")))
                .andExpect(jsonPath("$.status").value("READY")).andExpect(jsonPath("$.attempt").value(2));
    }

    @Test
    void anOversizedWorkbookFailsOnceWithoutStoringAFile() throws Exception {
        Fixture f = fixture();
        UUID id = UUID.fromString(json(run(f, f.auditor, "AUDITOR", UUID.randomUUID().toString(),
                request("TEST_LARGE_WORKBOOK", "XLSX", Map.of())).andExpect(status().isAccepted())).get("id").asString());
        work(f);
        work(f);
        mvc.perform(get(RUN, id).with(actor(f, f.auditor, "AUDITOR")))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorCode").value("TOO_LARGE"))
                .andExpect(jsonPath("$.attempt").value(1));
        assertThat(count(f, "stored_file", "true")).isZero();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestReports {
        @Bean
        ReportDefinition snapshotTimeoutReport(JdbcTemplate jdbc) {
            AtomicBoolean first = new AtomicBoolean(true);
            return new TestReport("TEST_TIMEOUT", () -> {
                if (first.getAndSet(false)) {
                    jdbc.execute("SELECT pg_sleep(15)");
                }
                return new ReportTable(List.of("Value"), List.of(List.of("Ready")));
            });
        }

        @Bean
        ReportDefinition largeWorkbookReport() {
            return new TestReport("TEST_LARGE_WORKBOOK",
                    () -> new ReportTable(List.of("Value"), Collections.nCopies(3500, List.of("a".repeat(32_000)))));
        }
    }

    private record TestReport(String type, Supplier<ReportTable> data) implements ReportDefinition {
        @Override public String title() { return "Test report"; }
        @Override public Set<Role> roles() { return Set.of(Role.AUDITOR); }
        @Override public Map<String, String> parameters(Map<String, String> given) { return given; }
        @Override public ReportTable produce(UUID tenant, Map<String, String> parameters) { return data.get(); }
    }

    // Mandatory tenancy isolation for report_run, read and write, failing closed.
    @Test
    void anotherSocietyCannotReadOrWriteAReportRun() throws Exception {
        Fixture a = ledger();
        Fixture b = fixture();
        UUID id = requested(a, request("TRIAL_BALANCE", "CSV", Map.of("from", YEAR, "to", YEAR.plusDays(60))));
        work(a);

        mvc.perform(get(RUN, id).with(actor(b, b.treasurer, TREASURER))).andExpect(status().isNotFound());
        mvc.perform(get(DOWNLOAD, id).with(actor(b, b.treasurer, TREASURER))).andExpect(status().isNotFound());
        assertThat(count(a, "report_run", "true")).isEqualTo(1);
        assertThat(count(b, "report_run", "true")).isZero();
        assertThat(count(b, "report_run", "tenant_id = ?", a.society)).isZero();
        for (String tenant : new String[] {"", "not-a-society"}) {
            Integer visible = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant);
                return jdbc.queryForObject("select count(*) from report_run", Integer.class);
            });
            assertThat(visible).isZero();
        }
        Integer updated = inSociety(b.society, () -> jdbc.update("update report_run set status = 'EXPIRED' where id = ?", id));
        assertThat(updated).isZero();
        // Looked up first: a lookup inside the other society's transaction would rebind it to society A.
        UUID requester = membership(a, a.treasurer);
        assertSqlState("42501", () -> inSociety(b.society, () -> jdbc.update(
                "insert into report_run (tenant_id, id, report_type, format, parameters, requested_by)"
                        + " values (?, ?, 'TRIAL_BALANCE', 'CSV', '{}', ?)", a.society, UUID.randomUUID(), requester)));
        // What was asked for cannot be rewritten, even inside the society.
        assertSqlState("42501", () -> inSociety(a.society, () -> jdbc.update(
                "update report_run set parameters = '{}' where id = ?", id)));
        assertSqlState("42501", () -> inSociety(a.society, () -> jdbc.update("delete from report_run where id = ?", id)));
    }

    private record Fixture(UUID society, UUID treasurer, UUID auditor) {}

    private Fixture fixture() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                "Report Run Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY")).getId();
        // The onboarding name is random; the stamp row is checked against the society id below.
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'MONTHLY')", society, YEAR));
        new JdbcTemplate(flyway.getConfiguration().getDataSource())
                .update("UPDATE society SET name = ? WHERE id = ?", "Report Run Test " + society, society);
        return new Fixture(society, member(society, "Meera Treasurer"), member(society, "Arun Auditor"));
    }

    /** Last year: expenses of 1,500 and 1,000 on day 10 and 1,500 on day 40, all paid from the bank. */
    private Fixture ledger() {
        Fixture f = fixture();
        journal(f, YEAR.plusDays(10), 1_500, "y1");
        journal(f, YEAR.plusDays(10), 1_000, "y2");
        journal(f, YEAR.plusDays(40), 1_500, "y3");
        return f;
    }

    private void journal(Fixture f, LocalDate date, long amount, String key) {
        adjustments.post(f.society, f.treasurer, date, "Report run test " + key,
                List.of(new JournalLine("5000", amount, 0, null), new JournalLine("1000", 0, amount, null)), key);
    }

    private UUID member(UUID society, String name) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "report-run-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version, display_name)"
                        + " values (?, ?, ?, 'RESIDENT', 'APPROVED', 1, ?)", UUID.randomUUID(), society, user, name));
        return user;
    }

    private UUID membership(Fixture f, UUID user) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select id from society_membership where identity_id = ?", UUID.class, user));
    }

    private static Map<String, Object> request(String type, String format, Map<String, Object> parameters) {
        Map<String, String> text = new java.util.TreeMap<>();
        parameters.forEach((name, value) -> text.put(name, value.toString()));
        return Map.of("reportType", type, "format", format, "parameters", text);
    }

    private ResultActions run(Fixture f, UUID user, String role, String key, Map<String, Object> request)
            throws Exception {
        return mvc.perform(post(RUNS).with(actor(f.society, user, role)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(request)));
    }

    private UUID requested(Fixture f, Map<String, Object> request) throws Exception {
        return UUID.fromString(json(run(f, f.treasurer, TREASURER, UUID.randomUUID().toString(), request)
                .andExpect(status().isAccepted())).get("id").asString());
    }

    private void refused(Fixture f, Map<String, Object> request) throws Exception {
        run(f, f.treasurer, TREASURER, UUID.randomUUID().toString(), request).andExpect(status().isBadRequest());
    }

    /** Invokes the same tenant-scoped execution path as the scheduled report worker. */
    private void work(Fixture f) {
        for (UUID id : inSociety(f.society, () -> jdbc.queryForList(
                "SELECT id FROM report_run WHERE status IN ('QUEUED', 'RUNNING') ORDER BY created_at", UUID.class))) {
            reportRuns.execute(f.society, id);
        }
    }

    private String csv(JsonNode grant) throws Exception {
        return new String(bytes(grant), StandardCharsets.UTF_8);
    }

    private byte[] bytes(JsonNode grant) throws Exception {
        return mvc.perform(get(URI.create(grant.get("url").asString()))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
    }

    private int count(Fixture f, String table, String predicate, Object... arguments) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class, arguments));
    }

    private RequestPostProcessor actor(Fixture f, UUID user, String role) {
        return actor(f.society, user, role);
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("report-run-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private <T> T inSociety(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
