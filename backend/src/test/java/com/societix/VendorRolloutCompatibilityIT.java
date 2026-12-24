package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** SOC-112: V23's vendor link must not break writes from an instance still running the pre-V23 app. */
@Testcontainers
class VendorRolloutCompatibilityIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();

    /**
     * During a rolling deploy, or after an app-only rollback, the pre-V23 app still inserts payouts and
     * contracts with only a free-text vendor reference. Both inserts below are master's statements before
     * V23, run as the runtime role against the migrated schema.
     */
    @Test
    void thePreV23AppCanStillCreatePayoutsAndContracts() throws Exception {
        flyway(POSTGRES.getUsername(), POSTGRES.getPassword(), "latest").migrate();
        String society = "33333333-3333-3333-3333-333333333333";
        String member = java.util.UUID.randomUUID().toString();
        String account = java.util.UUID.randomUUID().toString();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + society + "', '"
                    + society + "', 'Rolling deploy', 'Test address', 'MH')");
            s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('" + account
                    + "', 'rollout-" + account + "', '\\x01')");
            s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status) VALUES ('"
                    + member + "', '" + society + "', '" + account + "', 'RESIDENT', 'APPROVED')");
            s.execute("INSERT INTO vendor(id, tenant_id, legal_name, display_name, category) VALUES "
                    + "(gen_random_uuid(), '" + society + "', 'Lift Care Private Limited', 'Lift Care', 'MAINTENANCE')");
            // As if V23 had backfilled the reference "Lift Care" to this vendor.
            s.execute("INSERT INTO vendor_legacy_reference(tenant_id, reference, vendor_id) SELECT tenant_id, "
                    + "'Lift Care', id FROM vendor WHERE tenant_id = '" + society + "'");
        }
        try (Connection c = owner(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SET ROLE " + TestcontainersConfiguration.APP_RUNTIME_ROLE);
            s.execute("SELECT set_config('app.tenant_id', '" + society + "', true)");
            for (String[] payout : new String[][] {{"Lift Care", "old-1"}, {"Garden Works", "old-2"}}) {
                s.execute("INSERT INTO vendor_payout(id, tenant_id, vendor_reference, payout_date, base_amount_minor, "
                        + "gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key, requested_at) "
                        + "VALUES (gen_random_uuid(), '" + society + "', '" + payout[0] + "', '2026-06-01', 100, 0, 0, '"
                        + account + "', '" + payout[1] + "', now()) ON CONFLICT (tenant_id, idempotency_key) DO NOTHING");
            }
            s.execute("INSERT INTO vendor_contract(id, tenant_id, vendor_reference, vendor_name, scope, "
                    + "contract_value_minor, starts_on, ends_on, renewal_type, renewal_notice_days, document_reference, "
                    + "created_by_membership_id, created_at) VALUES (gen_random_uuid(), '" + society + "', 'Garden Works', "
                    + "'Garden Works', 'old-contract', 100, '2026-04-01', NULL, 'NONE', NULL, NULL, '" + member + "', now())");
            c.commit();
        }
        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select v.display_name from vendor_payout p join vendor v on v.tenant_id = p.tenant_id "
                    + "and v.id = p.vendor_id where p.idempotency_key = 'old-1'")).isEqualTo("Lift Care");
            assertThat(scalar(s, "select count(distinct vendor_id) from (select vendor_id from vendor_payout "
                    + "where idempotency_key = 'old-2' union all select vendor_id from vendor_contract "
                    + "where scope = 'old-contract') linked")).isEqualTo(1L);
            assertThat(scalar(s, "select count(*) from vendor where tenant_id = '" + society + "'")).isEqualTo(2L);
            assertThat(scalar(s, "select category from vendor where tenant_id = '" + society
                    + "' and display_name = 'Garden Works'")).isEqualTo("UNCATEGORISED");
        }
    }

    /**
     * A pre-V23 write is linked only through the references V23 backfilled. A reference that merely
     * matches the display name of two current vendors gets a vendor of its own with no bank account,
     * so neither vendor's account can be picked for it.
     */
    @Test
    void anAmbiguousReferenceNeverPicksAnExistingVendorsBankAccount() throws Exception {
        flyway(POSTGRES.getUsername(), POSTGRES.getPassword(), "latest").migrate();
        String society = "44444444-4444-4444-4444-444444444444";
        String account = java.util.UUID.randomUUID().toString();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + society + "', '"
                    + society + "', 'Two Sparkles', 'Test address', 'MH')");
            s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('" + account
                    + "', 'rollout-" + account + "', '\\x01')");
            for (String legal : new String[] {"Sparkle Cleaning LLP", "Sparkle Facility Services"}) {
                s.execute("INSERT INTO vendor(id, tenant_id, legal_name, display_name, category) VALUES "
                        + "(gen_random_uuid(), '" + society + "', '" + legal + "', 'Sparkle', 'HOUSEKEEPING')");
            }
        }
        try (Connection c = owner(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SET ROLE " + TestcontainersConfiguration.APP_RUNTIME_ROLE);
            s.execute("SELECT set_config('app.tenant_id', '" + society + "', true)");
            for (String key : new String[] {"sparkle-1", "sparkle-2"}) {
                s.execute("INSERT INTO vendor_payout(id, tenant_id, vendor_reference, payout_date, base_amount_minor, "
                        + "gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key, requested_at) "
                        + "VALUES (gen_random_uuid(), '" + society + "', 'Sparkle', '2026-06-01', 100, 0, 0, '"
                        + account + "', '" + key + "', now())");
            }
            c.commit();
        }
        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select count(distinct vendor_id) from vendor_payout where tenant_id = '"
                    + society + "'")).isEqualTo(1L);
            assertThat(scalar(s, "select v.legal_name || ':' || v.category from vendor_payout p join vendor v "
                    + "on v.tenant_id = p.tenant_id and v.id = p.vendor_id where p.idempotency_key = 'sparkle-1'"))
                    .isEqualTo("Sparkle:UNCATEGORISED");
            assertThat(scalar(s, "select count(*) from vendor_bank_revision r join vendor_payout p "
                    + "on p.tenant_id = r.tenant_id and p.vendor_id = r.vendor_id where p.idempotency_key = 'sparkle-1'"))
                    .isEqualTo(0L);
        }
    }

    /**
     * The pre-V23 app approves and submits with master's statements: approval sets only status,
     * checker and time, and submission only status and time. Against the migrated schema, approval
     * takes the vendor's current approved bank account as its snapshot and still refuses the maker;
     * a vendor with no approved account cannot be approved; and an approval made before V23, which has
     * no snapshot, cannot be submitted until it is approved again with an account.
     */
    @Test
    void thePreV23AppApprovesAndSubmitsWithTheCurrentBankAccount() throws Exception {
        flyway(POSTGRES.getUsername(), POSTGRES.getPassword(), "latest").migrate();
        String society = "55555555-5555-5555-5555-555555555555";
        String maker = java.util.UUID.randomUUID().toString();
        String checker = java.util.UUID.randomUUID().toString();
        String proposer = java.util.UUID.randomUUID().toString();
        String approver = java.util.UUID.randomUUID().toString();
        String revision = java.util.UUID.randomUUID().toString();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + society + "', '"
                    + society + "', 'Rolling approvals', 'Test address', 'MH')");
            for (String account : new String[] {maker, checker, proposer, approver}) {
                s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('" + account
                        + "', 'rollout-" + account + "', '\\x01')");
            }
            for (String[] vendor : new String[][] {{"Lift Care", "Lift Care Private Limited"}, {"No Bank", "No Bank LLP"}}) {
                s.execute("INSERT INTO vendor(id, tenant_id, legal_name, display_name, category) VALUES "
                        + "(gen_random_uuid(), '" + society + "', '" + vendor[1] + "', '" + vendor[0] + "', 'MAINTENANCE')");
                s.execute("INSERT INTO vendor_legacy_reference(tenant_id, reference, vendor_id) SELECT tenant_id, '"
                        + vendor[0] + "', id FROM vendor WHERE tenant_id = '" + society + "' AND display_name = '"
                        + vendor[0] + "'");
            }
            s.execute("INSERT INTO vendor_bank_revision (id, tenant_id, vendor_id, account_last4, account_enc, ifsc, "
                    + "beneficiary_name, status, proposed_by, proposed_at, approved_by, approved_at, valid_during, "
                    + "idempotency_key) SELECT '" + revision + "', tenant_id, id, '1234', '\\x" + "00".repeat(32)
                    + "', 'HDFC0001234', 'Lift Care', 'APPROVED', '" + proposer + "', now() - interval '1 minute', '"
                    + approver + "', now() - interval '30 seconds', tstzrange(now() - interval '30 seconds', NULL, '[)'), "
                    + "'rollout-bank' FROM vendor WHERE tenant_id = '" + society + "' AND display_name = 'Lift Care'");
        }
        for (String[] payout : new String[][] {{"Lift Care", "lift"}, {"No Bank", "nobank"}, {"No Bank", "legacy"}}) {
            asOldApp(society, "INSERT INTO vendor_payout(id, tenant_id, vendor_reference, payout_date, base_amount_minor, "
                    + "gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key, requested_at) "
                    + "VALUES (gen_random_uuid(), '" + society + "', '" + payout[0] + "', '2026-06-01', 100, 0, 0, '"
                    + maker + "', '" + payout[1] + "', now())");
        }
        // As if "legacy" had been approved before V23 ran: approved, with no bank snapshot.
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("ALTER TABLE vendor_payout DISABLE TRIGGER vendor_payout_transition");
            s.execute("UPDATE vendor_payout SET status = 'APPROVED', checker_id = '" + checker
                    + "', approved_at = now() WHERE idempotency_key = 'legacy'");
            s.execute("ALTER TABLE vendor_payout ENABLE TRIGGER vendor_payout_transition");
        }

        String approve = "UPDATE vendor_payout SET status = 'APPROVED', checker_id = '%s', approved_at = now() "
                + "WHERE idempotency_key = '%s' AND status = 'REQUESTED'";
        String submit = "UPDATE vendor_payout SET status = 'SUBMITTED', submitted_at = now() "
                + "WHERE idempotency_key = '%s' AND status = 'APPROVED'";
        assertThat(refusal(society, approve.formatted(maker, "lift"))).contains("checker different from the maker");
        asOldApp(society, approve.formatted(checker, "lift"));
        asOldApp(society, submit.formatted("lift"));
        assertThat(refusal(society, approve.formatted(checker, "nobank"))).contains("current approved bank account");
        assertThat(refusal(society, submit.formatted("legacy"))).contains("approve the payout again");
        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select status || ':' || vendor_bank_revision_id from vendor_payout "
                    + "where idempotency_key = 'lift'")).isEqualTo("SUBMITTED:" + revision);
            assertThat(scalar(s, "select status from vendor_payout where idempotency_key = 'nobank'"))
                    .isEqualTo("REQUESTED");
            assertThat(scalar(s, "select status from vendor_payout where idempotency_key = 'legacy'"))
                    .isEqualTo("APPROVED");
        }
    }

    private static void asOldApp(String society, String sql) throws SQLException {
        try (Connection c = owner(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SET ROLE " + TestcontainersConfiguration.APP_RUNTIME_ROLE);
            s.execute("SELECT set_config('app.tenant_id', '" + society + "', true)");
            s.execute(sql);
            c.commit();
        }
    }

    private static String refusal(String society, String sql) {
        try {
            asOldApp(society, sql);
        } catch (SQLException exception) {
            return exception.getMessage();
        }
        throw new AssertionError("the pre-V23 statement was not refused: " + sql);
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Object scalar(Statement s, String sql) throws SQLException {
        try (var r = s.executeQuery(sql)) {
            assertThat(r.next()).isTrue();
            return r.getObject(1);
        }
    }

    private static Flyway flyway(String user, String password, String target) {
        return Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), user, password)
                .placeholders(Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .target(target).load();
    }
}
