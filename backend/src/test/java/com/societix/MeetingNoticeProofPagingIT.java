package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.societix.governance.domain.DeliveryProof.DeliveryOutcome;
import com.societix.governance.domain.MeetingNotFoundException;
import com.societix.governance.internal.MeetingNoticeService;
import com.societix.governance.internal.MeetingNoticeService.NoticeProof;
import com.societix.governance.internal.MeetingNoticeService.RecipientProof;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.notification.NotificationDeliveryLog;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SOC-160: the proof report reads only the requested page of recipients, while its totals cover the
 * whole notice and agree with the rows. Delivery facts are stored directly, so every outcome is covered
 * with expectations written by hand rather than derived from the code under test.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class MeetingNoticeProofPagingIT {

    /** One stored attempt: channel, attempt number, status. */
    private record Attempt(String channel, int number, String status) {}

    private record Scenario(
            String name, String firstChannel, String outboxState, DeliveryOutcome expected, List<Attempt> attempts) {}

    private record Seeded(UUID society, UUID meeting, Map<UUID, Scenario> byResident, Map<UUID, UUID> eventByResident) {}

    private static final List<Scenario> SCENARIOS = List.of(
            scenario("queued, no attempt", "in-app", "QUEUED", DeliveryOutcome.PENDING),
            scenario("parked, no attempt", "in-app", "PARKED", DeliveryOutcome.FAILED),
            scenario("processed, no attempt", "in-app", "PROCESSED", DeliveryOutcome.PENDING),
            scenario("in-app delivered", "in-app", "PROCESSED", DeliveryOutcome.DELIVERED,
                    new Attempt("in-app", 1, "DELIVERED")),
            scenario("delivered on the third attempt", "whatsapp", "PROCESSED", DeliveryOutcome.DELIVERED,
                    new Attempt("whatsapp", 1, "RETRYABLE"),
                    new Attempt("whatsapp", 2, "RETRYABLE"),
                    new Attempt("whatsapp", 3, "DELIVERED")),
            scenario("sent on the fallback channel", "whatsapp", "PROCESSED", DeliveryOutcome.SENT,
                    new Attempt("whatsapp", 1, "FAILED"),
                    new Attempt("sms", 1, "SENT")),
            scenario("provider result unknown", "whatsapp", "PARKED", DeliveryOutcome.OUTCOME_UNKNOWN,
                    new Attempt("whatsapp", 1, "UNKNOWN")),
            scenario("parked with a provider call left started", "whatsapp", "PARKED", DeliveryOutcome.OUTCOME_UNKNOWN,
                    new Attempt("whatsapp", 1, "STARTED")),
            scenario("parked with an in-app write left started", "in-app", "PARKED", DeliveryOutcome.FAILED,
                    new Attempt("in-app", 1, "STARTED")),
            scenario("provider call in progress", "whatsapp", "QUEUED", DeliveryOutcome.PENDING,
                    new Attempt("whatsapp", 1, "STARTED")),
            scenario("fallback still to run", "whatsapp", "QUEUED", DeliveryOutcome.PENDING,
                    new Attempt("whatsapp", 1, "FAILED")),
            scenario("same attempts, shorter route", "sms", "QUEUED", DeliveryOutcome.FAILED,
                    new Attempt("sms", 1, "FAILED")),
            scenario("every channel failed", "whatsapp", "QUEUED", DeliveryOutcome.FAILED,
                    new Attempt("whatsapp", 1, "FAILED"),
                    new Attempt("sms", 1, "FAILED")),
            scenario("retry left on the last channel", "sms", "QUEUED", DeliveryOutcome.PENDING,
                    new Attempt("sms", 1, "RETRYABLE"),
                    new Attempt("sms", 2, "RETRYABLE")),
            scenario("retries used up on the last channel", "sms", "QUEUED", DeliveryOutcome.FAILED,
                    new Attempt("sms", 1, "RETRYABLE"),
                    new Attempt("sms", 2, "RETRYABLE"),
                    new Attempt("sms", 3, "RETRYABLE")));

    private final SocietyOnboardingService onboarding;
    private final MeetingNoticeService meetingNotices;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final NotificationDeliveryLog realDeliveryLog;

    @MockitoSpyBean
    private NotificationDeliveryLog deliveryLog;

    @Autowired
    MeetingNoticeProofPagingIT(
            SocietyOnboardingService onboarding,
            MeetingNoticeService meetingNotices,
            JdbcTemplate jdbcTemplate,
            TenantSql tenantSql,
            PlatformTransactionManager transactionManager) {
        this.onboarding = onboarding;
        this.meetingNotices = meetingNotices;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
        this.realDeliveryLog = new NotificationDeliveryLog(jdbcTemplate, tenantSql);
    }

    /** Pages cover every recipient once in a stable order, and each page's totals match all the rows. */
    @Test
    void rowsAndTotalsAgreeAcrossPagesForEveryOutcome() {
        Seeded notice = seed(2);
        int total = notice.byResident().size();
        Map<DeliveryOutcome, Integer> expectedTotals = new EnumMap<>(DeliveryOutcome.class);
        notice.byResident().values().forEach(scenario -> expectedTotals.merge(scenario.expected(), 1, Integer::sum));
        assertThat(expectedTotals).as("scenarios cover every outcome").containsOnlyKeys(DeliveryOutcome.values());

        List<RecipientProof> rows = new ArrayList<>();
        int size = 7;
        int pages = (total + size - 1) / size;
        for (int page = 0; page < pages; page++) {
            NoticeProof report = meetingNotices.proof(notice.society(), notice.meeting(), page, size);
            assertThat(report.summary()).as("totals on page " + page).isEqualTo(expectedTotals);
            assertThat(report.totalRecipients()).isEqualTo(total);
            assertThat(report.recipients()).hasSize(Math.min(size, total - page * size));
            rows.addAll(report.recipients());
        }

        assertThat(rows).extracting(row -> row.recipient().residentId())
                .containsExactlyElementsOf(notice.byResident().keySet().stream()
                        .sorted(Comparator.comparing(UUID::toString))
                        .toList());
        Map<DeliveryOutcome, Integer> rowTotals = new EnumMap<>(DeliveryOutcome.class);
        for (RecipientProof row : rows) {
            Scenario scenario = notice.byResident().get(row.recipient().residentId());
            assertThat(row.proof().outcome()).as(scenario.name()).isEqualTo(scenario.expected());
            assertThat(row.proof().attempts()).as(scenario.name()).hasSameSizeAs(scenario.attempts());
            rowTotals.merge(row.proof().outcome(), 1, Integer::sum);
        }
        assertThat(rowTotals).isEqualTo(expectedTotals);

        NoticeProof beyond = meetingNotices.proof(notice.society(), notice.meeting(), pages, size);
        assertThat(beyond.recipients()).isEmpty();
        assertThat(beyond.summary()).isEqualTo(expectedTotals);
        assertThat(meetingNotices.proof(notice.society(), notice.meeting(), Integer.MAX_VALUE, 200).recipients())
                .isEmpty();
    }

    /** A page request reads delivery attempts for exactly the recipients on that page. */
    @Test
    void pageLoadsAttemptsOnlyForItsOwnRecipients() {
        Seeded notice = seed(1);
        clearInvocations(deliveryLog);

        NoticeProof report = meetingNotices.proof(notice.society(), notice.meeting(), 1, 4);

        ArgumentCaptor<Collection<UUID>> events = ArgumentCaptor.captor();
        verify(deliveryLog, times(1)).dispatches(eq(notice.society()), events.capture());
        assertThat(report.recipients()).hasSize(4);
        assertThat(events.getValue()).containsExactlyInAnyOrderElementsOf(report.recipients().stream()
                .map(row -> notice.eventByResident().get(row.recipient().residentId()))
                .toList());
    }

    /** Concurrent delivery changes cannot make a report's rows disagree with its totals. */
    @Test
    void totalsAndRowsUseOneDatabaseSnapshot() {
        Seeded notice = seed(1);
        UUID resident = notice.byResident().entrySet().stream()
                .filter(entry -> entry.getValue().name().equals("provider call in progress"))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow();
        UUID event = notice.eventByResident().get(resident);

        doAnswer(invocation -> {
                    CompletableFuture.runAsync(() -> inTenant(notice.society(), () -> {
                                jdbcTemplate.update(
                                        """
                                        update notification_delivery_attempt
                                        set status = 'DELIVERED', delivered_at = now()
                                        where tenant_id = ? and event_id = ? and channel_key = 'whatsapp'
                                            and attempt_number = 1
                                        """,
                                        notice.society(), event);
                                return null;
                            }))
                            .join();
                    return realDeliveryLog.dispatches(invocation.getArgument(0), invocation.getArgument(1));
                })
                .when(deliveryLog)
                .dispatches(any(), any());

        NoticeProof duringUpdate = meetingNotices.proof(notice.society(), notice.meeting(), 0, 200);

        assertThat(tally(duringUpdate.recipients())).isEqualTo(duringUpdate.summary());
        assertThat(duringUpdate.recipients().stream()
                        .filter(row -> row.recipient().residentId().equals(resident))
                        .findFirst()
                        .orElseThrow()
                        .proof()
                        .outcome())
                .isEqualTo(DeliveryOutcome.PENDING);

        NoticeProof afterUpdate = meetingNotices.proof(notice.society(), notice.meeting(), 0, 200);
        assertThat(tally(afterUpdate.recipients())).isEqualTo(afterUpdate.summary());
        assertThat(afterUpdate.recipients().stream()
                        .filter(row -> row.recipient().residentId().equals(resident))
                        .findFirst()
                        .orElseThrow()
                        .proof()
                        .outcome())
                .isEqualTo(DeliveryOutcome.DELIVERED);
    }

    /** The meeting view and a repeated issue need only totals, so they load no recipient's attempts. */
    @Test
    void meetingViewAndReissueReportTotalsWithoutLoadingAttempts() {
        Seeded notice = seed(1);
        Map<DeliveryOutcome, Integer> totals =
                meetingNotices.proof(notice.society(), notice.meeting(), 0, 1).summary();
        clearInvocations(deliveryLog);

        assertThat(meetingNotices.meetingView(notice.society(), notice.meeting()).delivery()).isEqualTo(totals);
        MeetingNoticeService.Issued reissued =
                meetingNotices.issueNotice(notice.society(), UUID.randomUUID(), notice.meeting());
        assertThat(reissued.created()).isFalse();
        assertThat(reissued.delivery()).isEqualTo(totals);
        verify(deliveryLog, never()).dispatches(any(), any());
    }

    /** Totals and rows hold only the caller's society, even with another society's notice in the tables. */
    @Test
    void totalsAndPagesStayInsideTheSociety() {
        Seeded a = seed(1);
        Seeded b = seed(2);

        NoticeProof reportA = meetingNotices.proof(a.society(), a.meeting(), 0, 200);
        assertThat(reportA.totalRecipients()).isEqualTo(a.byResident().size());
        assertThat(reportA.summary().values().stream().mapToInt(Integer::intValue).sum())
                .isEqualTo(a.byResident().size());
        assertThat(reportA.recipients()).extracting(row -> row.recipient().residentId())
                .containsExactlyInAnyOrderElementsOf(a.byResident().keySet())
                .doesNotContainAnyElementsOf(b.byResident().keySet());

        assertThatThrownBy(() -> meetingNotices.proof(b.society(), a.meeting(), 0, 50))
                .isInstanceOf(MeetingNotFoundException.class);
        assertThatThrownBy(() -> meetingNotices.meetingView(b.society(), a.meeting()))
                .isInstanceOf(MeetingNotFoundException.class);
    }

    private static Scenario scenario(
            String name, String firstChannel, String outboxState, DeliveryOutcome expected, Attempt... attempts) {
        return new Scenario(name, firstChannel, outboxState, expected, List.of(attempts));
    }

    private static Map<DeliveryOutcome, Integer> tally(List<RecipientProof> recipients) {
        Map<DeliveryOutcome, Integer> totals = new EnumMap<>(DeliveryOutcome.class);
        for (DeliveryOutcome outcome : DeliveryOutcome.values()) {
            totals.put(outcome, 0);
        }
        recipients.forEach(row -> totals.merge(row.proof().outcome(), 1, Integer::sum));
        return totals;
    }

    /** Stores an issued notice with {@code copies} recipients for each scenario. */
    private Seeded seed(int copies) {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Proof Paging Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"))
                .getId();
        UUID meeting = UUID.randomUUID();
        UUID notice = UUID.randomUUID();
        Map<UUID, Scenario> byResident = new HashMap<>();
        Map<UUID, UUID> eventByResident = new HashMap<>();
        inTenant(society, () -> {
            jdbcTemplate.update(
                    """
                    insert into governance_meeting (id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                        required_notice_days, scheduled_by, idempotency_key)
                    values (?, ?, 'AGM', 'AGM', 'Accounts', 'Clubhouse', now() + interval '60 days', 14, ?, 'paging')
                    """,
                    meeting, society, UUID.randomUUID());
            jdbcTemplate.update(
                    """
                    insert into governance_meeting_notice (id, tenant_id, meeting_id, title, body,
                        required_notice_days, recipient_count, issued_by, issued_at)
                    values (?, ?, ?, 'Notice', 'Body', 14, ?, ?, now())
                    """,
                    notice, society, meeting, copies * SCENARIOS.size(), UUID.randomUUID());
            for (int copy = 0; copy < copies; copy++) {
                for (Scenario scenario : SCENARIOS) {
                    UUID resident = UUID.randomUUID();
                    eventByResident.put(resident, insertRecipient(society, notice, resident, scenario));
                    byResident.put(resident, scenario);
                }
            }
            return null;
        });
        return new Seeded(society, meeting, byResident, eventByResident);
    }

    private UUID insertRecipient(UUID society, UUID notice, UUID resident, Scenario scenario) {
        UUID event = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                resident, "proof-paging-it-" + resident, new byte[] {1});
        jdbcTemplate.update(
                """
                insert into outbox (id, tenant_id, event_type, payload, processed_at, failed_at)
                values (?, ?, 'notification.requested', '{}'::jsonb,
                    case when ? = 'PROCESSED' then now() end, case when ? = 'PARKED' then now() end)
                """,
                event, society, scenario.outboxState(), scenario.outboxState());
        jdbcTemplate.update(
                """
                insert into governance_notice_recipient (tenant_id, notice_id, resident_id, preferred_channel,
                    first_channel, notification_event_id)
                values (?, ?, ?, ?, ?, ?)
                """,
                society, notice, resident, scenario.firstChannel(), scenario.firstChannel(), event);
        int second = 0;
        for (Attempt attempt : scenario.attempts()) {
            jdbcTemplate.update(
                    """
                    insert into notification_delivery_attempt (tenant_id, event_id, channel_key, attempt_number,
                        status, attempted_at, delivered_at)
                    values (?, ?, ?, ?, ?, now() + make_interval(secs => ?), case when ? = 'DELIVERED' then now() end)
                    """,
                    society, event, attempt.channel(), attempt.number(), attempt.status(), second++, attempt.status());
        }
        return event;
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
            return work.get();
        });
    }
}
