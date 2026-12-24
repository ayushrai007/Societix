package com.societix;

import static org.hamcrest.Matchers.nullValue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.governance.internal.MeetingNoticeService;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.internal.WhatsAppGateway;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-160 acceptance coverage against the real PostgreSQL Testcontainer and the SOC-30/SOC-31
 * notification pipeline. WhatsApp is a test double here (available unless a test turns it off) because
 * the real gateway is disabled in tests; SMS uses the shipped fail-closed stub, so it is unavailable.
 *
 * <ul>
 *   <li>AC1 "a notice can be scheduled with the required notice period":
 *       {@link #noticeCanBeScheduledWithTheRequiredNoticePeriod()},
 *       {@link #unconfiguredSocietyCannotScheduleOrQueueNotices()},
 *       {@link #issuingNoticeRechecksTheNoticePeriodAndSendsNothingWhenTooLate()}</li>
 *   <li>AC2 "delivery is recorded as proof": {@link #deliveryIsRecordedAsProof()},
 *       {@link #parkedNotificationIsTerminalFailureAndReissueShowsIt()}</li>
 *   <li>AC3 "residents receive it on their preferred channel":
 *       {@link #residentsReceiveTheNoticeOnTheirPreferredChannel()},
 *       {@link #residentSetsOwnPreferenceAndGetsTheDefaultUntilThen()},
 *       {@link #unavailablePreferenceIsRejectedAndFallsBackAtIssue()}</li>
 * </ul>
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MeetingNoticeIT {

    private final MockMvc mockMvc;
    private final SocietyOnboardingService onboarding;
    private final OutboxEventProcessor processor;
    private final MeetingNoticeService meetingNotices;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

    @MockitoBean
    private WhatsAppGateway whatsAppGateway;

    @Autowired
    MeetingNoticeIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            OutboxEventProcessor processor,
            MeetingNoticeService meetingNotices,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.processor = processor;
        this.meetingNotices = meetingNotices;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @BeforeEach
    void whatsAppAvailable() {
        when(whatsAppGateway.available()).thenReturn(true);
    }

    @AfterEach
    void resetGateway() {
        reset(whatsAppGateway);
    }

    /** AC1: scheduling enforces the society's confirmed notice period, in clear days. */
    @Test
    void noticeCanBeScheduledWithTheRequiredNoticePeriod() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        confirmPolicy(society, secretary, 14)
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.minimumNoticeDays").value(14))
                .andExpect(jsonPath("$.dayCounting").value("CLEAR_DAYS_IST"))
                .andExpect(jsonPath("$.confirmedBy").value(secretary.toString()));

        schedule(society, secretary, "too-soon", daysFromNow(13))
                .andExpect(status().isUnprocessableContent())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-PERIOD"));
        assertThat(count(society, "governance_meeting", "true")).isZero();

        JsonNode meeting = json(schedule(society, secretary, "in-time", daysFromNow(16))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/api/v1/meetings/")))
                .andExpect(jsonPath("$.requiredNoticeDays").value(14))
                .andExpect(jsonPath("$.notice").isEmpty()));

        // An idempotent retry returns the same meeting; reusing the key for another meeting conflicts.
        schedule(society, secretary, "in-time", Instant.parse(meeting.get("scheduledAt").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(meeting.get("id").asText()));
        schedule(society, secretary, "in-time", daysFromNow(30))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-MEETING"));

        // A society that must give 21 days' notice confirms it, and scheduling enforces it.
        confirmPolicy(society, secretary, 21).andExpect(jsonPath("$.minimumNoticeDays").value(21));
        schedule(society, secretary, "inside-21", daysFromNow(16))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-PERIOD"));
        schedule(society, secretary, "outside-21", daysFromNow(23))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requiredNoticeDays").value(21));

        mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, secretary, "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": 0, \"confirmed\": true}"))
                .andExpect(status().isBadRequest());
    }

    /** AC1: with no confirmed notice policy, nothing can be scheduled or queued; there is no default. */
    @Test
    void unconfiguredSocietyCannotScheduleOrQueueNotices() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        member(society, "RESIDENT", "APPROVED");

        mockMvc.perform(get("/api/v1/governance/notice-policy").with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.minimumNoticeDays").isEmpty())
                .andExpect(jsonPath("$.documentedStatutoryDays[0]").value(14))
                .andExpect(jsonPath("$.documentedStatutoryDays[1]").value(21));
        schedule(society, secretary, "unconfigured", daysFromNow(60))
                .andExpect(status().isUnprocessableContent())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-POLICY-REQUIRED"));
        assertThat(count(society, "governance_meeting", "true")).isZero();

        // A meeting that predates the policy requirement still cannot have its notice queued.
        UUID legacyMeeting = UUID.randomUUID();
        inTenant(society, () -> jdbcTemplate.update(
                """
                insert into governance_meeting (id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                    required_notice_days, scheduled_by, idempotency_key)
                values (?, ?, 'AGM', 'AGM', 'Accounts', 'Clubhouse', ?, 14, ?, 'legacy')
                """,
                legacyMeeting,
                society,
                java.sql.Timestamp.from(daysFromNow(60)),
                secretary));
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", legacyMeeting)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-POLICY-REQUIRED"));
        assertThat(count(society, "governance_meeting_notice", "true")).isZero();
        assertThat(count(society, "outbox", "event_type = 'notification.requested'")).isZero();

        // An unconfirmed value is refused and stores nothing.
        for (String body : List.of(
                "{\"minimumNoticeDays\": 21}", "{\"minimumNoticeDays\": 21, \"confirmed\": false}")) {
            mockMvc.perform(put("/api/v1/governance/notice-policy")
                            .with(actor(society, secretary, "SECRETARY"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        assertThat(count(society, "governance_notice_policy", "true")).isZero();

        // Once a 21-day period is confirmed, issuing is allowed and enforces 21 days.
        confirmPolicy(society, secretary, 21);
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", legacyMeeting)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requiredNoticeDays").value(21));
        schedule(society, secretary, "inside-21", daysFromNow(20))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-PERIOD"));
    }

    /** AC1: issuing re-checks the period at issue time; a too-late notice sends nothing. */
    @Test
    void issuingNoticeRechecksTheNoticePeriodAndSendsNothingWhenTooLate() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(16));

        confirmPolicy(society, secretary, 21);
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SOC-422-NOTICE-PERIOD"));

        assertThat(count(society, "governance_meeting_notice", "true")).isZero();
        assertThat(count(society, "governance_notice_recipient", "true")).isZero();
        assertThat(count(society, "outbox", "event_type = 'notification.requested'")).isZero();
    }

    /** AC2: every recipient has a durable, queryable proof built on SOC-31's attempt log. */
    @Test
    void deliveryIsRecordedAsProof() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID inAppResident = member(society, "RESIDENT", "APPROVED");
        UUID whatsAppResident = member(society, "RESIDENT", "APPROVED");
        member(society, "RESIDENT", "PENDING");
        member(society, "SECURITY_GUARD", "APPROVED");
        setPreference(society, whatsAppResident, "whatsapp");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));

        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.recipientCount").value(3))
                .andExpect(jsonPath("$.requiredNoticeDays").value(14))
                .andExpect(jsonPath("$.title").value(org.hamcrest.Matchers.startsWith("Notice of Annual General Meeting")))
                .andExpect(jsonPath("$.issuedBy").value(secretary.toString()))
                .andExpect(jsonPath("$.delivery.PENDING").value(3)));

        JsonNode queued = proof(society, secretary, "SECRETARY", meetingId);
        assertThat(queued.get("summary").get("PENDING").intValue()).isEqualTo(3);
        assertThat(queued.get("noticeId").asText()).isEqualTo(notice.get("id").asText());

        Map<UUID, UUID> events = eventsByResident(society);
        assertThat(events).containsOnlyKeys(secretary, inAppResident, whatsAppResident);
        doThrow(new NotificationDeliveryException("rejected", false))
                .when(whatsAppGateway).send(any(), eq(whatsAppResident), any(), any(), any());
        processor.process(society, events.get(secretary));
        processor.process(society, events.get(inAppResident));
        assertThatThrownBy(() -> processor.process(society, events.get(whatsAppResident)))
                .isInstanceOf(NotificationDeliveryException.class);

        JsonNode report = proof(society, secretary, "AUDITOR", meetingId);
        assertThat(report.get("totalRecipients").intValue()).isEqualTo(3);
        assertThat(report.get("summary").get("DELIVERED").intValue()).isEqualTo(2);
        assertThat(report.get("summary").get("FAILED").intValue()).isEqualTo(1);
        JsonNode delivered = recipient(report, inAppResident);
        assertThat(delivered.get("outcome").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.get("outcomeChannel").asText()).isEqualTo("in-app");
        assertThat(delivered.get("outcomeAt").isNull()).isFalse();
        assertThat(delivered.get("attempts")).hasSize(1);
        assertThat(delivered.get("attempts").get(0).get("status").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.get("attempts").get(0).get("deliveredAt").isNull()).isFalse();
        JsonNode failed = recipient(report, whatsAppResident);
        // FAILED only because every channel on its route (WhatsApp, then SMS) failed definitively.
        assertThat(failed.get("outcome").asText()).isEqualTo("FAILED");
        assertThat(failed.get("firstChannel").asText()).isEqualTo("whatsapp");
        assertThat(failed.get("outcomeChannel").isNull()).isTrue();
        assertThat(attemptSummary(failed)).containsExactly("whatsapp:FAILED", "sms:FAILED");

        // The proof is the SOC-31 log itself, not a copy, and the recipient list cannot be rewritten.
        assertThat(count(society, "notification_delivery_attempt",
                        "event_id = '" + events.get(inAppResident) + "' and status = 'DELIVERED'"))
                .isEqualTo(1);
        assertThatThrownBy(() -> inTenant(society, () -> jdbcTemplate.update(
                        "update governance_notice_recipient set preferred_channel = 'sms' where resident_id = ?",
                        inAppResident)))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> inTenant(society, () -> jdbcTemplate.update(
                        "delete from governance_notice_recipient where resident_id = ?", inAppResident)))
                .isInstanceOf(DataAccessException.class);

        JsonNode paged = json(mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingId)
                        .with(actor(society, secretary, "COMMITTEE_MEMBER"))
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk()));
        assertThat(paged.get("recipients")).hasSize(1);
        assertThat(paged.get("totalPages").intValue()).isEqualTo(2);
        assertThat(paged.get("summary").get("DELIVERED").intValue()).isEqualTo(2);
    }

    /** AC3: each resident's preference is the first rung; residents with none get in-app. */
    @Test
    void residentsReceiveTheNoticeOnTheirPreferredChannel() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID whatsAppResident = member(society, "RESIDENT", "APPROVED");
        setPreference(society, whatsAppResident, "whatsapp");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated()));

        Map<UUID, UUID> events = eventsByResident(society);
        assertThat(outboxChannel(society, events.get(secretary))).isEqualTo("in-app");
        assertThat(outboxChannel(society, events.get(whatsAppResident))).isEqualTo("whatsapp");

        processor.process(society, events.get(secretary));
        processor.process(society, events.get(whatsAppResident));

        // The default (in-app) resident has the notice in their inbox.
        assertThat(count(society, "resident_notification",
                        "resident_id = '" + secretary + "' and title = '" + notice.get("title").asText() + "'"))
                .isEqualTo(1);
        // The WhatsApp resident was sent it on WhatsApp, not in-app, as compliant template parameters:
        // the multi-line notice (venue and agenda on separate lines) is replaced by a single-line summary
        // with the meeting type, date and time, and a pointer to the full notice in-app.
        org.mockito.ArgumentCaptor<String> whatsAppBody = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(whatsAppGateway, times(1)).send(
                eq(society),
                eq(whatsAppResident),
                eq(notice.get("title").asText()),
                whatsAppBody.capture(),
                eq(events.get(whatsAppResident)));
        assertThat(notice.get("body").asText()).contains("\n").contains("Agenda:");
        assertThat(whatsAppBody.getValue())
                .doesNotContain("\n", "\t", "  ", "Agenda:")
                .startsWith("Annual General Meeting on ")
                .contains(" IST: Annual General Meeting 2027")
                .endsWith("Read the full notice, venue and agenda in the Societix app under Notices.");
        assertThat(whatsAppBody.getValue().codePointCount(0, whatsAppBody.getValue().length()))
                .isLessThanOrEqualTo(com.societix.platform.notification.WhatsAppTemplateText.BODY_MAX_CHARS);
        // The full text stays in the outbox event for in-app delivery and in the stored notice.
        assertThat(inTenant(society, () -> jdbcTemplate.queryForObject(
                        "select payload ->> 'body' from outbox where id = ?", String.class, events.get(whatsAppResident))))
                .isEqualTo(notice.get("body").asText());
        assertThat(count(society, "resident_notification", "resident_id = '" + whatsAppResident + "'")).isZero();

        JsonNode report = proof(society, secretary, "SECRETARY", meetingId);
        JsonNode viaWhatsApp = recipient(report, whatsAppResident);
        assertThat(viaWhatsApp.get("preferredChannel").asText()).isEqualTo("whatsapp");
        assertThat(viaWhatsApp.get("firstChannel").asText()).isEqualTo("whatsapp");
        assertThat(viaWhatsApp.get("outcome").asText()).isEqualTo("SENT");
        assertThat(viaWhatsApp.get("outcomeChannel").asText()).isEqualTo("whatsapp");
        assertThat(attemptSummary(viaWhatsApp)).containsExactly("whatsapp:SENT");
        JsonNode viaInApp = recipient(report, secretary);
        assertThat(viaInApp.get("preferredChannel").asText()).isEqualTo("in-app");
        assertThat(attemptSummary(viaInApp)).containsExactly("in-app:DELIVERED");
    }

    /**
     * A resident reached on WhatsApp gets no in-app inbox item, so the full notice, venue and agenda are
     * read from the notices sent to them. Owners and tenants see only notices addressed to them, and the
     * committee meeting routes stay closed to them.
     */
    @Test
    void recipientsReadTheFullNoticeWhicheverChannelDeliveredIt() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID whatsAppOwner = member(society, "RESIDENT", "APPROVED");
        UUID inAppTenant = member(society, "RESIDENT", "APPROVED");
        setPreference(society, whatsAppOwner, "whatsapp");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated()));
        UUID joinedLater = member(society, "RESIDENT", "APPROVED");

        Map<UUID, UUID> events = eventsByResident(society);
        processor.process(society, events.get(whatsAppOwner));
        processor.process(society, events.get(inAppTenant));
        // The owner's notice went out on WhatsApp and left nothing in their in-app inbox.
        assertThat(attemptSummary(recipient(proof(society, secretary, "SECRETARY", meetingId), whatsAppOwner)))
                .containsExactly("whatsapp:SENT");
        assertThat(count(society, "resident_notification", "resident_id = '" + whatsAppOwner + "'")).isZero();

        String noticeId = notice.get("id").asText();
        mockMvc.perform(get("/api/v1/me/meeting-notices").with(actor(society, whatsAppOwner, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].noticeId").value(noticeId))
                .andExpect(jsonPath("$.items[0].meetingId").value(meetingId.toString()))
                .andExpect(jsonPath("$.items[0].venue").value("Clubhouse"))
                .andExpect(jsonPath("$.items[0].agenda").value("1. Adopt accounts\n2. Elect committee"))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        for (Map.Entry<UUID, String> reader : Map.of(whatsAppOwner, "OWNER", inAppTenant, "TENANT").entrySet()) {
            mockMvc.perform(get("/api/v1/me/meeting-notices/{id}", meetingId)
                            .with(actor(society, reader.getKey(), reader.getValue())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.noticeId").value(noticeId))
                    .andExpect(jsonPath("$.meetingType").value("AGM"))
                    .andExpect(jsonPath("$.meetingTitle").value("Annual General Meeting 2027"))
                    .andExpect(jsonPath("$.scheduledAt").exists())
                    .andExpect(jsonPath("$.venue").value("Clubhouse"))
                    .andExpect(jsonPath("$.agenda").value("1. Adopt accounts\n2. Elect committee"))
                    .andExpect(jsonPath("$.title").value(notice.get("title").asText()))
                    .andExpect(jsonPath("$.body").value(notice.get("body").asText()))
                    .andExpect(jsonPath("$.requiredNoticeDays").value(14))
                    .andExpect(jsonPath("$.deliveryAttempts").doesNotExist());
            mockMvc.perform(get("/api/v1/meetings/{id}", meetingId)
                            .with(actor(society, reader.getKey(), reader.getValue())))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingId)
                            .with(actor(society, reader.getKey(), reader.getValue())))
                    .andExpect(status().isForbidden());
        }

        // A resident who joined after the notice was issued was not sent it.
        mockMvc.perform(get("/api/v1/me/meeting-notices").with(actor(society, joinedLater, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mockMvc.perform(get("/api/v1/me/meeting-notices/{id}", meetingId).with(actor(society, joinedLater, "OWNER")))
                .andExpect(status().isNotFound());

        // Another society's resident cannot read it, through their own society or by claiming this one.
        UUID otherSociety = society();
        UUID outsider = member(otherSociety, "RESIDENT", "APPROVED");
        mockMvc.perform(get("/api/v1/me/meeting-notices/{id}", meetingId).with(actor(otherSociety, outsider, "OWNER")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/me/meeting-notices/{id}", meetingId).with(actor(society, outsider, "OWNER")))
                .andExpect(status().isForbidden());
    }

    /**
     * AC3: a channel that cannot send (the SMS stub, WhatsApp once its gateway is disabled) cannot be
     * chosen; a resident whose chosen provider has become unavailable since is reached on the next
     * working channel instead, and the proof records both their preference and the channel used.
     */
    @Test
    void unavailablePreferenceIsRejectedAndFallsBackAtIssue() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID whatsAppResident = member(society, "RESIDENT", "APPROVED");
        UUID smsResident = member(society, "RESIDENT", "APPROVED");

        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, smsResident, "OWNER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"sms\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-NOTIFICATION-CHANNEL-UNAVAILABLE"));
        assertThat(count(society, "resident_notification_preference", "resident_id = '" + smsResident + "'"))
                .isZero();

        // WhatsApp is chosen while it works; an SMS choice stored before SMS stopped working stands in
        // for a provider that was withdrawn after the resident chose it.
        setPreference(society, whatsAppResident, "whatsapp");
        inTenant(society, () -> jdbcTemplate.update(
                "insert into resident_notification_preference (tenant_id, resident_id, channel_key) values (?, ?, 'sms')",
                society,
                smsResident));
        when(whatsAppGateway.available()).thenReturn(false);

        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, secretary, "OWNER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"whatsapp\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-NOTIFICATION-CHANNEL-UNAVAILABLE"));
        mockMvc.perform(get("/api/v1/me/notification-preference").with(actor(society, whatsAppResident, "OWNER")))
                .andExpect(jsonPath("$.channel").value("whatsapp"))
                .andExpect(jsonPath("$.channelAvailable").value(false))
                .andExpect(jsonPath("$.availableChannels.length()").value(1))
                .andExpect(jsonPath("$.availableChannels[0]").value("in-app"));

        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated()));

        // Neither withdrawn channel is queued: both residents start on in-app, the only working channel.
        Map<UUID, UUID> events = eventsByResident(society);
        assertThat(outboxChannel(society, events.get(whatsAppResident))).isEqualTo("in-app");
        assertThat(outboxChannel(society, events.get(smsResident))).isEqualTo("in-app");
        for (UUID eventId : events.values()) {
            processor.process(society, eventId);
        }
        verify(whatsAppGateway, never()).send(any(), any(), any(), any(), any());
        for (UUID resident : List.of(whatsAppResident, smsResident)) {
            assertThat(count(society, "resident_notification",
                            "resident_id = '" + resident + "' and title = '" + notice.get("title").asText() + "'"))
                    .isEqualTo(1);
        }

        JsonNode report = proof(society, secretary, "SECRETARY", meetingId);
        assertThat(report.get("summary").get("DELIVERED").intValue()).isEqualTo(3);
        JsonNode rerouted = recipient(report, whatsAppResident);
        assertThat(rerouted.get("preferredChannel").asText()).isEqualTo("whatsapp");
        assertThat(rerouted.get("firstChannel").asText()).isEqualTo("in-app");
        assertThat(rerouted.get("outcome").asText()).isEqualTo("DELIVERED");
        assertThat(attemptSummary(rerouted)).containsExactly("in-app:DELIVERED");
        JsonNode fromSms = recipient(report, smsResident);
        assertThat(fromSms.get("preferredChannel").asText()).isEqualTo("sms");
        assertThat(fromSms.get("firstChannel").asText()).isEqualTo("in-app");
        assertThat(attemptSummary(fromSms)).containsExactly("in-app:DELIVERED");
    }

    /**
     * AC2: an event the outbox parks before any channel attempt is a terminal failure in the proof,
     * and issuing again does not hide it: the stored notice comes back with its delivery counts.
     */
    @Test
    void parkedNotificationIsTerminalFailureAndReissueShowsIt() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID neverSent = member(society, "RESIDENT", "APPROVED");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        String noticeId = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated())).get("id").asText();

        Map<UUID, UUID> events = eventsByResident(society);
        processor.process(society, events.get(secretary));
        // The outbox gives up on the other resident's event before any channel was attempted.
        inTenant(society, () -> jdbcTemplate.update(
                "update outbox set failed_at = now() where id = ?", events.get(neverSent)));

        JsonNode report = proof(society, secretary, "SECRETARY", meetingId);
        JsonNode parked = recipient(report, neverSent);
        assertThat(parked.get("outcome").asText()).isEqualTo("FAILED");
        assertThat(parked.get("attempts")).isEmpty();
        assertThat(report.get("summary").get("FAILED").intValue()).isEqualTo(1);
        assertThat(report.get("summary").get("PENDING").intValue()).isZero();

        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(noticeId))
                .andExpect(jsonPath("$.delivery.DELIVERED").value(1))
                .andExpect(jsonPath("$.delivery.FAILED").value(1));
        mockMvc.perform(get("/api/v1/meetings/{id}", meetingId).with(actor(society, secretary, "COMMITTEE_MEMBER")))
                .andExpect(jsonPath("$.notice.delivery.FAILED").value(1));
        assertThat(count(society, "outbox", "event_type = 'notification.requested'")).isEqualTo(2);
    }

    @Test
    void noticeProofTracksTheSmsFallbackOutboxRow() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID resident = member(society, "RESIDENT", "APPROVED");
        setPreference(society, resident, "whatsapp");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated());
        UUID event = eventsByResident(society).get(resident);
        assertThat(processor.process(society, event)).isTrue();

        UUID fallback = UUID.randomUUID();
        inTenant(society, () -> {
            jdbcTemplate.update("update notification_delivery_attempt set status = 'FAILED' where event_id = ?", event);
            return jdbcTemplate.update("""
                    insert into outbox (id, tenant_id, event_type, payload)
                    values (?, ?, 'notification.sms-fallback.requested', jsonb_build_object('notificationEventId', ?::text))
                    """, fallback, society, event);
        });

        JsonNode queued = proof(society, secretary, "SECRETARY", meetingId);
        assertThat(recipient(queued, resident).get("outcome").asText()).isEqualTo("PENDING");
        assertThat(queued.get("summary").get("FAILED").intValue()).isZero();
        inTenant(society, () -> jdbcTemplate.update("update outbox set failed_at = now() where id = ?", fallback));

        JsonNode parked = proof(society, secretary, "SECRETARY", meetingId);
        assertThat(recipient(parked, resident).get("outcome").asText()).isEqualTo("FAILED");
        assertThat(parked.get("summary").get("FAILED").intValue()).isEqualTo(1);
    }

    /** AC3: a resident sets only their own preference; the default applies until they do. */
    @Test
    void residentSetsOwnPreferenceAndGetsTheDefaultUntilThen() throws Exception {
        UUID society = society();
        UUID resident = member(society, "RESIDENT", "APPROVED");
        UUID guard = member(society, "SECURITY_GUARD", "APPROVED");

        mockMvc.perform(get("/api/v1/me/notification-preference").with(actor(society, resident, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.channel").value("in-app"))
                .andExpect(jsonPath("$.isDefault").value(true))
                .andExpect(jsonPath("$.channelAvailable").value(true))
                .andExpect(jsonPath("$.availableChannels.length()").value(2))
                .andExpect(jsonPath("$.availableChannels[0]").value("in-app"))
                .andExpect(jsonPath("$.availableChannels[1]").value("whatsapp"));
        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, resident, "OWNER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"whatsapp\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.channel").value("whatsapp"))
                .andExpect(jsonPath("$.isDefault").value(false))
                .andExpect(jsonPath("$.updatedAt").isNotEmpty());
        mockMvc.perform(get("/api/v1/me/notification-preference").with(actor(society, resident, "TENANT")))
                .andExpect(jsonPath("$.channel").value("whatsapp"));

        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, resident, "OWNER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"pigeon\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-NOTIFICATION-PREFERENCE"));
        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, guard, "GUARD"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"in-app\"}"))
                .andExpect(status().isForbidden());
        assertThat(count(society, "resident_notification_preference", "resident_id = '" + guard + "'")).isZero();
    }

    /** Issuing twice, or concurrently, yields one notice and one notification per resident. */
    @Test
    void issuingIsIdempotentWithOneNotificationPerResident() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        member(society, "RESIDENT", "APPROVED");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));

        String first = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated())).get("id").asText();
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(first));
        mockMvc.perform(get("/api/v1/meetings/{id}", meetingId).with(actor(society, secretary, "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice.id").value(first));

        assertThat(count(society, "outbox", "event_type = 'notification.requested'")).isEqualTo(2);
        assertThat(count(society, "governance_notice_recipient", "true")).isEqualTo(2);
        for (UUID eventId : eventsByResident(society).values()) {
            assertThat(processor.process(society, eventId)).isTrue();
            assertThat(processor.process(society, eventId)).isFalse();
        }
        assertThat(count(society, "resident_notification", "true")).isEqualTo(2);

        // Concurrent issuers for a fresh meeting: exactly one creates, the other returns it.
        UUID concurrentMeeting = scheduledMeeting(society, secretary, daysFromNow(25));
        CountDownLatch start = new CountDownLatch(1);
        Callable<MeetingNoticeService.Issued> issue = () -> {
            start.await();
            return meetingNotices.issueNotice(society, secretary, concurrentMeeting);
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<MeetingNoticeService.Issued>> results = new ArrayList<>();
            results.add(executor.submit(issue));
            results.add(executor.submit(issue));
            start.countDown();
            List<MeetingNoticeService.Issued> issued = new ArrayList<>();
            for (Future<MeetingNoticeService.Issued> result : results) {
                issued.add(result.get(30, TimeUnit.SECONDS));
            }
            assertThat(issued).filteredOn(MeetingNoticeService.Issued::created).hasSize(1);
            assertThat(issued.get(0).notice().id()).isEqualTo(issued.get(1).notice().id());
        } finally {
            executor.shutdownNow();
        }
        assertThat(count(society, "outbox", "event_type = 'notification.requested'")).isEqualTo(4);
        assertThat(count(society, "governance_notice_recipient", "true")).isEqualTo(4);
    }

    /** SOC-12 RBAC: only the Secretary schedules and issues; the committee and auditors read. */
    @Test
    void onlyTheSecretarySchedulesAndIssuesNotices() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID owner = member(society, "RESIDENT", "APPROVED");
        confirmPolicy(society, secretary, 14);
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));

        mockMvc.perform(post("/api/v1/meetings")
                        .with(actor(society, owner, "OWNER"))
                        .header("Idempotency-Key", "owner-attempt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(meetingBody(daysFromNow(20))))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, owner, "COMMITTEE_MEMBER")))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, owner, "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": 1, \"confirmed\": true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/meetings/{id}", meetingId).with(actor(society, owner, "OWNER")))
                .andExpect(status().isForbidden());
        assertThat(count(society, "governance_meeting_notice", "true")).isZero();

        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId).with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingId).with(actor(society, owner, "TENANT")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingId).with(actor(society, owner, "AUDITOR")))
                .andExpect(status().isOk());
    }

    /** Cross-tenant: another society's Secretary cannot see, issue, or read proof for a meeting. */
    @Test
    void anotherSocietyCannotReadOrIssueTheMeetingNotice() throws Exception {
        UUID societyA = society();
        UUID secretaryA = member(societyA, "RESIDENT", "APPROVED");
        UUID societyB = society();
        UUID secretaryB = member(societyB, "RESIDENT", "APPROVED");
        confirmPolicy(societyA, secretaryA, 14);
        UUID meetingA = scheduledMeeting(societyA, secretaryA, daysFromNow(20));

        mockMvc.perform(get("/api/v1/meetings/{id}", meetingA).with(actor(societyB, secretaryB, "SECRETARY")))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingA).with(actor(societyB, secretaryB, "SECRETARY")))
                .andExpect(status().isNotFound());
        assertThat(count(societyA, "governance_meeting_notice", "true")).isZero();
        assertThat(count(societyB, "outbox", "event_type = 'notification.requested'")).isZero();

        mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingA).with(actor(societyA, secretaryA, "SECRETARY")))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingA)
                        .with(actor(societyB, secretaryB, "SECRETARY")))
                .andExpect(status().isNotFound());
        // A token claiming society A for a society-B member is rejected by the SOC-12 filter.
        mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingA)
                        .with(actor(societyA, secretaryB, "SECRETARY")))
                .andExpect(status().isForbidden());
    }

    private ResultActions schedule(UUID society, UUID secretary, String key, Instant at) throws Exception {
        return mockMvc.perform(post("/api/v1/meetings")
                .with(actor(society, secretary, "SECRETARY"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(meetingBody(at)));
    }

    private UUID scheduledMeeting(UUID society, UUID secretary, Instant at) throws Exception {
        return UUID.fromString(json(schedule(society, secretary, UUID.randomUUID().toString(), at)
                        .andExpect(status().isCreated()))
                .get("id")
                .asText());
    }

    private String meetingBody(Instant at) {
        return """
                {
                  "type": "AGM",
                  "title": "Annual General Meeting 2027",
                  "agenda": "1. Adopt accounts\\n2. Elect committee",
                  "venue": "Clubhouse",
                  "scheduledAt": "%s"
                }
                """.formatted(at);
    }

    private ResultActions confirmPolicy(UUID society, UUID secretary, int days) throws Exception {
        return mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, secretary, "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": " + days + ", \"confirmed\": true}"))
                .andExpect(status().isOk());
    }

    private void setPreference(UUID society, UUID resident, String channel) throws Exception {
        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, resident, "OWNER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"" + channel + "\"}"))
                .andExpect(status().isOk());
    }

    private JsonNode proof(UUID society, UUID user, String role, UUID meetingId) throws Exception {
        return json(mockMvc.perform(get("/api/v1/meetings/{id}/notices/proof", meetingId)
                        .with(actor(society, user, role)))
                .andExpect(status().isOk()));
    }

    private static JsonNode recipient(JsonNode report, UUID residentId) {
        for (JsonNode recipient : report.get("recipients")) {
            if (recipient.get("residentId").asText().equals(residentId.toString())) {
                return recipient;
            }
        }
        throw new AssertionError("Recipient not in proof report");
    }

    private static List<String> attemptSummary(JsonNode recipient) {
        List<String> summary = new ArrayList<>();
        recipient.get("attempts").forEach(attempt ->
                summary.add(attempt.get("channel").asText() + ":" + attempt.get("status").asText()));
        return summary;
    }

    private Map<UUID, UUID> eventsByResident(UUID society) {
        Map<UUID, UUID> events = new HashMap<>();
        inTenant(society, () -> {
            jdbcTemplate.query(
                    "select resident_id, notification_event_id from governance_notice_recipient",
                    row -> {
                        events.put(
                                row.getObject("resident_id", UUID.class),
                                row.getObject("notification_event_id", UUID.class));
                    });
            return null;
        });
        return events;
    }

    private String outboxChannel(UUID society, UUID eventId) {
        return inTenant(society, () -> jdbcTemplate.queryForObject(
                "select payload ->> 'channelKey' from outbox where id = ?", String.class, eventId));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static Instant daysFromNow(int days) {
        return Instant.now().plus(Duration.ofDays(days));
    }

    private UUID society() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Meeting Notice Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"));
        return society.getId();
    }

    /** Creates a member with the given membership type and status. */
    private UUID member(UUID tenantId, String membershipType, String status) {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId,
                firebaseUid(userId),
                new byte[] {1});
        inTenant(tenantId, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, ?, ?, 1)",
                UUID.randomUUID(),
                tenantId,
                userId,
                membershipType,
                status));
        return userId;
    }

    private static String firebaseUid(UUID userId) {
        return "meeting-notice-it-" + userId;
    }

    private RequestPostProcessor actor(UUID tenantId, UUID userId, String role) {
        return jwt()
                .jwt(token -> token
                        .subject(firebaseUid(userId))
                        .claim("tenantId", tenantId.toString())
                        .claim("userId", userId.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private int count(UUID tenantId, String table, String predicate) {
        return inTenant(tenantId, () -> jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
            return work.get();
        });
    }
}
