package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.VendorPayout;
import com.societix.treasury.internal.PayoutService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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

/** SOC-113 acceptance tests: vendor bills, payouts against bills, outstanding and ageing. */
@SpringBootTest(properties = {
    "societix.outbox.poller.enabled=false",
    "societix.payouts.test-provider.webhook-secret=" + VendorBillIT.SECRET
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class VendorBillIT {

    static final String SECRET = "vendor-bill-secret-0123456789";
    private static final LocalDate YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC())).minusYears(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired PayoutService payouts;

    /** AC 1 and 2: record, refuse a duplicate invoice, approve by another user, and book a balanced accrual. */
    @Test
    void anApprovedBillBooksABalancedAccrual() throws Exception {
        Fixture f = fixture();
        JsonNode bill = json(record(f, "INV-001", 100_000, 18_000, "194C", 2_000, YEAR.plusDays(30), "bill-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.payableMinor").value(116_000)));
        record(f, "INV-001", 5_000, 0, null, 0, YEAR.plusDays(30), "bill-dup")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        record(f, "INV-002", 5_000, 0, null, 500, YEAR.plusDays(30), "no-section")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-VENDOR-BILL"));
        UUID id = UUID.fromString(bill.get("id").asText());

        approve(f, id, f.treasurer, "own").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-MAKER-CHECKER"));
        approve(f, id, f.checker, "approve").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.checkerId").value(f.checker.toString()));

        Map<String, Long> lines = journal(f, "source_type = 'VENDOR_BILL' and source_ref = '" + id + "'");
        assertThat(lines).containsEntry("5000", 100_000L).containsEntry("1300", 18_000L)
                .containsEntry("2100", -2_000L).containsEntry("2000", -116_000L);
        assertThat(lines.values().stream().mapToLong(Long::longValue).sum()).isZero();
        assertThat(count(f, "outbox", "event_type = 'treasury.vendor-bill.approved'")).isEqualTo(1);
        // The same checker approving again changes nothing; another checker cannot approve twice.
        approve(f, id, f.checker, "again").andExpect(status().isOk());
        approve(f, id, f.reader, "second-checker").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR-BILL"));
        assertThat(count(f, "ledger_transaction", "source_type = 'VENDOR_BILL'")).isEqualTo(1);
    }

    /** AC 2 and 3: a payout against bills debits vendor payable, credits bank and settles the bills. */
    @Test
    void aPayoutAgainstBillsDebitsPayableAndSettlesTheBills() throws Exception {
        Fixture f = fixture();
        UUID first = approved(f, "A-1", 50_000, YEAR.plusDays(20));
        UUID second = approved(f, "A-2", 80_000, YEAR.plusDays(40));

        payoutRequest(f, "short", 10_000, Map.of(first, 50_000L)).andExpect(status().isBadRequest());
        payoutRequest(f, "too-much", 90_000, Map.of(second, 90_000L)).andExpect(status().isConflict());
        Fixture other = fixture();
        UUID foreign = approved(other, "B-1", 10_000, YEAR.plusDays(20));
        payoutRequest(f, "foreign", 10_000, Map.of(foreign, 10_000L)).andExpect(status().isConflict());

        JsonNode created = json(payoutRequest(f, "pay", 80_000, Map.of(first, 50_000L, second, 30_000L))
                .andExpect(status().isCreated()));
        UUID payoutId = UUID.fromString(created.get("id").asText());
        // A second payout cannot take more than the bills still owe while the first is on its way.
        payoutRequest(f, "overlap", 60_000, Map.of(second, 60_000L)).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/vendors/" + f.vendor + "/outstanding").with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outstandingMinor").value(130_000))
                .andExpect(jsonPath("$.inPaymentMinor").value(80_000));

        VendorPayout executed = execute(f, payoutId, "pay");
        Map<String, Long> lines = journal(f, "source_type = 'VENDOR_PAYOUT' and source_ref = '" + payoutId + "'");
        assertThat(lines).containsOnly(Map.entry("2000", 80_000L), Map.entry("1000", -80_000L));
        assertThat(billStatus(f, first)).isEqualTo("PAID");
        assertThat(billStatus(f, second)).isEqualTo("PART_PAID");
        mvc.perform(get("/api/v1/payouts/" + payoutId).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.bills.length()").value(2));
        mvc.perform(get("/api/v1/vendor-bills/" + second).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.payments[0].payoutId").value(payoutId.toString()))
                .andExpect(jsonPath("$.payments[0].amountMinor").value(30_000));
        mvc.perform(get("/api/v1/vendors/" + f.vendor + "/outstanding").with(actor(f.society, f.reader, "TREASURER")))
                .andExpect(jsonPath("$.outstandingMinor").value(50_000))
                .andExpect(jsonPath("$.inPaymentMinor").value(0))
                .andExpect(jsonPath("$.bills.length()").value(1))
                .andExpect(jsonPath("$.bills[0].bill.id").value(second.toString()));

        // The money comes back: the reversal re-opens what the payout paid.
        String body = "{\"eventId\":\"pay-back\",\"type\":\"PAYOUT_RETURNED\",\"merchantRef\":\"" + payoutId
                + "\",\"providerReference\":\"UTR-pay\",\"amountMinor\":" + executed.netAmountMinor() + "}";
        webhook(body).andExpect(jsonPath("$.outcome").value("APPLIED"));
        assertThat(billStatus(f, first)).isEqualTo("APPROVED");
        assertThat(billStatus(f, second)).isEqualTo("APPROVED");
    }

    /** AC 3: the vendor ageing report buckets what is owed by days past due. */
    @Test
    void theAgeingReportBucketsWhatIsOwedByDaysPastDue() throws Exception {
        Fixture f = fixture();
        UUID overdue = approved(f, "G-1", 40_000, YEAR.plusDays(20));
        approved(f, "G-2", 25_000, YEAR.plusDays(120));
        UUID paid = approved(f, "G-3", 10_000, YEAR.plusDays(20));
        JsonNode payout = json(payoutRequest(f, "g-pay", 10_000, Map.of(paid, 10_000L)).andExpect(status().isCreated()));
        execute(f, UUID.fromString(payout.get("id").asText()), "g-pay");
        mvc.perform(get("/api/v1/ledger/reports/vendor-ageing?asOf=" + YEAR.plusDays(100))
                        .with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendors.length()").value(1))
                .andExpect(jsonPath("$.vendors[0].buckets.notDueMinor").value(25_000))
                .andExpect(jsonPath("$.vendors[0].buckets.days61To90Minor").value(40_000))
                .andExpect(jsonPath("$.totalMinor").value(65_000));
        // Before the bills were dated, nothing was owed.
        mvc.perform(get("/api/v1/ledger/reports/vendor-ageing?asOf=" + YEAR.plusDays(1))
                        .with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.totalMinor").value(0));
        mvc.perform(get("/api/v1/ledger/reports/vendor-ageing").with(actor(f.society, f.reader, "OWNER")))
                .andExpect(status().isForbidden());
        assertThat(overdue).isNotNull();
    }

    /** A draft is withdrawn, an approved bill is reversed, and a bill with a payout against it stays. */
    @Test
    void cancellingReversesAnApprovedBillButNotOneBeingPaid() throws Exception {
        Fixture f = fixture();
        JsonNode draft = json(record(f, "C-1", 9_000, 0, null, 0, YEAR.plusDays(30), "c-1"));
        cancel(f, UUID.fromString(draft.get("id").asText()), "c-1-cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.reversalTransactionId").doesNotExist());

        UUID booked = approved(f, "C-2", 12_000, YEAR.plusDays(30));
        cancel(f, booked, "c-2-cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        Map<String, Long> net = journal(f, "source_ref = '" + booked + "'");
        assertThat(net.values()).allMatch(amount -> amount == 0L);

        UUID beingPaid = approved(f, "C-3", 7_000, YEAR.plusDays(30));
        payoutRequest(f, "c-3-pay", 7_000, Map.of(beingPaid, 7_000L)).andExpect(status().isCreated());
        cancel(f, beingPaid, "c-3-cancel").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR-BILL"));
        // Even in SQL, a bill is never deleted and a posted bill keeps its amounts.
        assertThatThrownBy(() -> inSociety(f.society, () -> jdbc.update("delete from vendor_bill where id = ?", booked)))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> inSociety(f.society, () -> jdbc.update(
                "update vendor_bill set gross_minor = 1 where id = ?", beingPaid)))
                .isInstanceOf(Exception.class);
    }

    /** Bills belong to one society: another cannot read them, and RLS hides the rows. */
    @Test
    void billsStayInTheirSociety() throws Exception {
        Fixture f = fixture();
        UUID bill = approved(f, "T-1", 5_000, YEAR.plusDays(30));
        Fixture other = fixture();
        mvc.perform(get("/api/v1/vendor-bills/" + bill).with(actor(other.society, other.reader, "AUDITOR")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-VENDOR-BILL"));
        mvc.perform(get("/api/v1/vendor-bills").with(actor(other.society, other.reader, "AUDITOR")))
                .andExpect(jsonPath("$.items.length()").value(0));
        assertThat(inSociety(other.society, () -> jdbc.queryForObject(
                "select count(*) from vendor_bill where id = ?", Integer.class, bill))).isZero();
        mvc.perform(get("/api/v1/vendors/" + f.vendor + "/outstanding").with(actor(other.society, other.reader, "AUDITOR")))
                .andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------------------------------------------

    /**
     * Review of #76: a payout listing its bills in any order takes their locks in bill-id order.
     * Another transaction holds the lower bill; a payout listing the higher bill first must wait on the
     * lower one while holding nothing, so the other transaction can still take the higher bill. Taking
     * locks in the client's order would hold the higher bill and deadlock with it instead.
     */
    @Test
    void aMultiBillPayoutLocksItsBillsInBillIdOrder() throws Exception {
        Fixture f = fixture();
        UUID one = approved(f, "lock-1", 100_000, YEAR.plusDays(30));
        UUID two = approved(f, "lock-2", 100_000, YEAR.plusDays(30));
        UUID lower = one.compareTo(two) < 0 ? one : two;
        UUID higher = lower.equals(one) ? two : one;
        Map<UUID, Long> higherFirst = new java.util.LinkedHashMap<>();
        higherFirst.put(higher, 1_000L);
        higherFirst.put(lower, 1_000L);

        java.util.concurrent.CountDownLatch lowerHeld = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch tryHigher = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var other = pool.submit(() -> inSociety(f.society, () -> {
                jdbc.queryForList("select id from vendor_bill where id = ? for update", UUID.class, lower);
                lowerHeld.countDown();
                try {
                    tryHigher.await();
                } catch (InterruptedException exception) {
                    throw new IllegalStateException(exception);
                }
                jdbc.execute("set local lock_timeout = '3s'");
                jdbc.queryForList("select id from vendor_bill where id = ? for update", UUID.class, higher);
                return true;
            }));
            lowerHeld.await();
            var payout = pool.submit(() ->
                    payoutRequest(f, "lock-order", 2_000, higherFirst).andReturn().getResponse().getStatus());
            Thread.sleep(500);
            assertThat(payout.isDone()).as("the payout waits for the lower bill").isFalse();
            tryHigher.countDown();
            assertThat(other.get()).as("the higher bill is still free while the payout waits").isTrue();
            assertThat(payout.get()).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count(f, "payout_allocation", "bill_id in ('" + one + "', '" + two + "')")).isEqualTo(2);
    }

    private record Fixture(UUID society, UUID treasurer, UUID checker, UUID reader, UUID vendor) {}

    private Fixture fixture() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Bill Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY"))
                .getId();
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'MONTHLY')", society, YEAR));
        UUID vendor = inSociety(society, () -> VendorTestData.vendorWithBankAccount(jdbc, society, "Lift Co"));
        return new Fixture(society, member(society), member(society), member(society), vendor);
    }

    private ResultActions record(Fixture f, String invoice, long gross, long gst, String section, long tds,
            LocalDate dueOn, String key) throws Exception {
        String body = "{\"vendorId\":\"" + f.vendor + "\",\"vendorInvoiceNo\":\"" + invoice + "\",\"billDate\":\""
                + YEAR.plusDays(5) + "\",\"dueOn\":\"" + dueOn + "\",\"grossMinor\":" + gross + ",\"gstInputMinor\":"
                + gst + (section == null ? "" : ",\"tdsSection\":\"" + section + "\"") + ",\"tdsMinor\":" + tds + "}";
        return mvc.perform(post("/api/v1/vendor-bills").with(actor(f.society, f.treasurer, "TREASURER"))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private UUID approved(Fixture f, String invoice, long gross, LocalDate dueOn) throws Exception {
        JsonNode bill = json(record(f, invoice, gross, 0, null, 0, dueOn, invoice).andExpect(status().isCreated()));
        UUID id = UUID.fromString(bill.get("id").asText());
        approve(f, id, f.checker, invoice + "-approve").andExpect(status().isOk());
        return id;
    }

    private ResultActions approve(Fixture f, UUID bill, UUID user, String key) throws Exception {
        return mvc.perform(post("/api/v1/vendor-bills/" + bill + "/approve").with(actor(f.society, user, "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key).header("If-Match", "\"" + version(f, bill) + "\""));
    }

    private ResultActions cancel(Fixture f, UUID bill, String key) throws Exception {
        return mvc.perform(post("/api/v1/vendor-bills/" + bill + "/cancel").with(actor(f.society, f.treasurer, "TREASURER"))
                .header("Idempotency-Key", key).header("If-Match", "\"" + version(f, bill) + "\"")
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Entered twice\"}"));
    }

    private ResultActions payoutRequest(Fixture f, String key, long base, Map<UUID, Long> bills) throws Exception {
        StringBuilder list = new StringBuilder();
        bills.forEach((bill, amount) -> list.append(list.isEmpty() ? "" : ",")
                .append("{\"billId\":\"").append(bill).append("\",\"amountMinor\":").append(amount).append('}'));
        String body = "{\"vendorId\":\"" + f.vendor + "\",\"payoutDate\":\"" + YEAR.plusDays(60)
                + "\",\"baseAmountMinor\":" + base + ",\"gstInputTaxMinor\":0,\"tdsWithheldMinor\":0,\"bills\":["
                + list + "]}";
        return mvc.perform(post("/api/v1/payouts").with(actor(f.society, f.treasurer, "TREASURER"))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private VendorPayout execute(Fixture f, UUID payoutId, String key) throws Exception {
        long version = inSociety(f.society, () -> jdbc.queryForObject(
                "select version from vendor_payout where id = ?", Long.class, payoutId));
        VendorPayout approved = payouts.approve(f.society, f.checker, payoutId, version, key + "-approve");
        VendorPayout submitted = payouts.submitForExecution(
                f.society, f.treasurer, payoutId, approved.version(), key + "-submit");
        String body = "{\"eventId\":\"" + key + "-ok\",\"type\":\"PAYOUT_SUCCESS\",\"merchantRef\":\"" + payoutId
                + "\",\"providerReference\":\"UTR-" + key + "\",\"amountMinor\":" + submitted.netAmountMinor() + "}";
        webhook(body).andExpect(jsonPath("$.outcome").value("APPLIED"));
        return submitted;
    }

    private ResultActions webhook(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        return mvc.perform(post("/webhooks/payouts/test").contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Societix-Payout-Signature", signature));
    }

    /** Net amount per account code (debit positive) over the matching journals. */
    private Map<String, Long> journal(Fixture f, String predicate) {
        return inSociety(f.society, () -> {
            Map<String, Long> lines = new java.util.TreeMap<>();
            jdbc.query("select account.code, sum(entry.debit_minor - entry.credit_minor) from ledger_entry entry "
                            + "join ledger_account account on account.id = entry.account_id "
                            + "join ledger_transaction txn on txn.id = entry.txn_id where " + predicate
                            + " group by account.code",
                    (org.springframework.jdbc.core.RowCallbackHandler) row -> lines.put(row.getString(1), row.getLong(2)));
            return lines;
        });
    }

    private long version(Fixture f, UUID bill) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select version from vendor_bill where id = ?", Long.class, bill));
    }

    private String billStatus(Fixture f, UUID bill) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select status from vendor_bill where id = ?", String.class, bill));
    }

    private int count(Fixture f, String table, String predicate) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "bill-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("bill-it-" + user)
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
}
