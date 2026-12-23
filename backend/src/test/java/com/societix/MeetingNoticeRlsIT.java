package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SOC-160 tenancy isolation for every new society-owned table, as the RLS-bound runtime role: society
 * B cannot read or write society A's rows, and a missing or malformed society reads and writes nothing.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class MeetingNoticeRlsIT {

    private static final List<String> TABLES = List.of(
            "resident_notification_preference",
            "governance_notice_policy",
            "governance_meeting",
            "governance_meeting_notice",
            "governance_notice_recipient");

    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;

    @Autowired
    MeetingNoticeRlsIT(
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager) {
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Test
    void anotherSocietyCannotReadSocietyRows() {
        Rows a = seed(society("A"));
        UUID societyB = society("B");

        for (String table : TABLES) {
            assertThat(inTenant(a.society().toString(), () -> countAll(table))).as(table).isEqualTo(1);
            assertThat(inTenant(societyB.toString(), () -> countAll(table))).as(table).isZero();
        }
    }

    @Test
    void anotherSocietyCannotWriteSocietyRows() {
        Rows a = seed(society("A"));
        UUID societyB = society("B");
        String tenantB = societyB.toString();

        // Inserting a row that belongs to society A while bound to B fails the RLS check.
        assertThatThrownBy(() -> inTenant(tenantB, () -> insertPreference(a.society(), resident())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> inTenant(tenantB, () -> insertPolicy(a.society())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> inTenant(tenantB, () -> insertMeeting(a.society())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> inTenant(tenantB, () -> insertNotice(a.society(), a.meeting())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> inTenant(tenantB, () -> insertRecipient(a.society(), a.notice(), resident(), a.event())))
                .isInstanceOf(DataAccessException.class);

        // Updates from B match none of A's rows, so A's data is unchanged.
        assertThat(inTenant(tenantB, () -> jdbcTemplate.update(
                        "update resident_notification_preference set channel_key = 'sms' where tenant_id = ?",
                        a.society())))
                .isZero();
        assertThat(inTenant(tenantB, () -> jdbcTemplate.update(
                        "update governance_notice_policy set minimum_notice_days = 1 where tenant_id = ?",
                        a.society())))
                .isZero();
        assertThat(inTenant(a.society().toString(), () -> jdbcTemplate.queryForObject(
                        "select channel_key from resident_notification_preference", String.class)))
                .isEqualTo("whatsapp");
        assertThat(inTenant(a.society().toString(), () -> jdbcTemplate.queryForObject(
                        "select minimum_notice_days from governance_notice_policy", Integer.class)))
                .isEqualTo(21);
    }

    @Test
    void missingOrMalformedSocietyFailsClosed() {
        Rows a = seed(society("A"));

        for (String tenant : new String[] {"", "not-a-uuid"}) {
            for (String table : TABLES) {
                assertThat(inTenant(tenant, () -> countAll(table))).as(table + " with '" + tenant + "'").isZero();
            }
            assertThatThrownBy(() -> inTenant(tenant, () -> insertPreference(a.society(), resident())))
                    .isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> inTenant(tenant, () -> insertMeeting(a.society())))
                    .isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> inTenant(tenant, () -> insertNotice(a.society(), a.meeting())))
                    .isInstanceOf(DataAccessException.class);
        }
    }

    private Rows seed(UUID society) {
        String tenant = society.toString();
        UUID resident = resident();
        inTenant(tenant, () -> insertPreference(society, resident));
        inTenant(tenant, () -> insertPolicy(society));
        UUID meeting = inTenant(tenant, () -> insertMeeting(society));
        UUID notice = inTenant(tenant, () -> insertNotice(society, meeting));
        UUID event = inTenant(tenant, () -> insertEvent(society));
        inTenant(tenant, () -> insertRecipient(society, notice, resident, event));
        return new Rows(society, meeting, notice, event);
    }

    private int insertPreference(UUID society, UUID resident) {
        return jdbcTemplate.update(
                "insert into resident_notification_preference (tenant_id, resident_id, channel_key) values (?, ?, 'whatsapp')",
                society,
                resident);
    }

    private int insertPolicy(UUID society) {
        return jdbcTemplate.update(
                "insert into governance_notice_policy (tenant_id, minimum_notice_days, updated_by) values (?, 21, ?)",
                society,
                UUID.randomUUID());
    }

    private UUID insertMeeting(UUID society) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                """
                insert into governance_meeting (id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                    required_notice_days, scheduled_by, idempotency_key)
                values (?, ?, 'AGM', 'AGM', 'Accounts', 'Clubhouse', ?, 14, ?, ?)
                """,
                id,
                society,
                Timestamp.from(Instant.now().plus(30, ChronoUnit.DAYS)),
                UUID.randomUUID(),
                id.toString());
        return id;
    }

    private UUID insertNotice(UUID society, UUID meeting) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                """
                insert into governance_meeting_notice (id, tenant_id, meeting_id, title, body,
                    required_notice_days, recipient_count, issued_by, issued_at)
                values (?, ?, ?, 'Notice', 'Body', 14, 1, ?, now())
                """,
                id,
                society,
                meeting,
                UUID.randomUUID());
        return id;
    }

    private UUID insertEvent(UUID society) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into outbox (id, tenant_id, event_type, payload) values (?, ?, 'rls.test', '{}'::jsonb)",
                id,
                society);
        return id;
    }

    private int insertRecipient(UUID society, UUID notice, UUID resident, UUID event) {
        return jdbcTemplate.update(
                """
                insert into governance_notice_recipient (tenant_id, notice_id, resident_id, preferred_channel,
                    first_channel, notification_event_id)
                values (?, ?, ?, 'in-app', 'in-app', ?)
                """,
                society,
                notice,
                resident,
                event);
    }

    private UUID resident() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                id,
                "meeting-rls-it-" + id,
                new byte[] {1});
        return id;
    }

    private int countAll(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Integer.class);
    }

    private UUID society(String label) {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Meeting RLS " + label + " " + UUID.randomUUID(), "1 Test Road, Pune", "MH"))
                .getId();
    }

    private <T> T inTenant(String tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenant);
            return work.get();
        });
    }

    private record Rows(UUID society, UUID meeting, UUID notice, UUID event) {}
}
