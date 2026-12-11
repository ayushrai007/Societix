package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
 * notification pipeline. WhatsApp is a test double here because the real gateway is disabled in tests;
 * SMS uses the shipped fail-closed stub.
 *
 * <ul>
 *   <li>AC1 "a notice can be scheduled with the required notice period":
 *       {@link #noticeCanBeScheduledWithTheRequiredNoticePeriod()},
 *       {@link #issuingNoticeRechecksTheNoticePeriodAndSendsNothingWhenTooLate()}</li>
 *   <li>AC2 "delivery is recorded as proof": {@link #deliveryIsRecordedAsProof()}</li>
 *   <li>AC3 "residents receive it on their preferred channel":
 *       {@link #residentsReceiveTheNoticeOnTheirPreferredChannel()},
 *       {@link #residentSetsOwnPreferenceAndGetsTheDefaultUntilThen()}</li>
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

    @AfterEach
    void resetGateway() {
        reset(whatsAppGateway);
    }

    /** AC1: scheduling enforces the society's notice period, defaulting to 14 clear days. */
    @Test
    void noticeCanBeScheduledWithTheRequiredNoticePeriod() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");

        mockMvc.perform(get("/api/v1/governance/notice-policy").with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minimumNoticeDays").value(14))
                .andExpect(jsonPath("$.isDefault").value(true))
                .andExpect(jsonPath("$.dayCounting").value("CLEAR_DAYS_IST"));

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

        // A society that must give 21 days' notice sets it, and scheduling enforces it.
        mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, secretary, "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": 21}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minimumNoticeDays").value(21))
                .andExpect(jsonPath("$.isDefault").value(false))
                .andExpect(jsonPath("$.updatedBy").value(secretary.toString()));
        schedule(society, secretary, "inside-21", daysFromNow(16))
                .andExpect(status().isUnprocessableContent());
        schedule(society, secretary, "outside-21", daysFromNow(23))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requiredNoticeDays").value(21));

        mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, secretary, "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": 0}"))
                .andExpect(status().isBadRequest());
    }

    /** AC1: issuing re-checks the period at issue time; a too-late notice sends nothing. */
    @Test
    void issuingNoticeRechecksTheNoticePeriodAndSendsNothingWhenTooLate() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(16));

        mockMvc.perform(put("/api/v1/governance/notice-policy")
                        .with(actor(society, secretary, "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minimumNoticeDays\": 21}"))
                .andExpect(status().isOk());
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
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));

        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.recipientCount").value(3))
                .andExpect(jsonPath("$.requiredNoticeDays").value(14))
                .andExpect(jsonPath("$.title").value(org.hamcrest.Matchers.startsWith("Notice of Annual General Meeting")))
                .andExpect(jsonPath("$.issuedBy").value(secretary.toString())));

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
        assertThat(failed.get("outcome").asText()).isEqualTo("FAILED");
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
        UUID smsResident = member(society, "RESIDENT", "APPROVED");
        setPreference(society, whatsAppResident, "whatsapp");
        setPreference(society, smsResident, "sms");
        UUID meetingId = scheduledMeeting(society, secretary, daysFromNow(20));
        JsonNode notice = json(mockMvc.perform(post("/api/v1/meetings/{id}/notices", meetingId)
                        .with(actor(society, secretary, "SECRETARY")))
                .andExpect(status().isCreated()));

        Map<UUID, UUID> events = eventsByResident(society);
        assertThat(outboxChannel(society, events.get(secretary))).isEqualTo("in-app");
        assertThat(outboxChannel(society, events.get(whatsAppResident))).isEqualTo("whatsapp");
        assertThat(outboxChannel(society, events.get(smsResident))).isEqualTo("sms");

        processor.process(society, events.get(secretary));
        processor.process(society, events.get(whatsAppResident));
        assertThatThrownBy(() -> processor.process(society, events.get(smsResident)))
                .isInstanceOf(NotificationDeliveryException.class);

        // The default (in-app) resident has the notice in their inbox.
        assertThat(count(society, "resident_notification",
                        "resident_id = '" + secretary + "' and title = '" + notice.get("title").asText() + "'"))
                .isEqualTo(1);
        // The WhatsApp resident was sent it on WhatsApp, not in-app.
        verify(whatsAppGateway, times(1)).send(
                eq(society),
                eq(whatsAppResident),
                eq(notice.get("title").asText()),
                eq(notice.get("body").asText()),
                eq(events.get(whatsAppResident)));
        assertThat(count(society, "resident_notification", "resident_id = '" + whatsAppResident + "'")).isZero();

        JsonNode report = proof(society, secretary, "SECRETARY", meetingId);
        JsonNode viaWhatsApp = recipient(report, whatsAppResident);
        assertThat(viaWhatsApp.get("preferredChannel").asText()).isEqualTo("whatsapp");
        assertThat(viaWhatsApp.get("outcome").asText()).isEqualTo("SENT");
        assertThat(viaWhatsApp.get("outcomeChannel").asText()).isEqualTo("whatsapp");
        assertThat(attemptSummary(viaWhatsApp)).containsExactly("whatsapp:SENT");
        JsonNode viaInApp = recipient(report, secretary);
        assertThat(viaInApp.get("preferredChannel").asText()).isEqualTo("in-app");
        assertThat(attemptSummary(viaInApp)).containsExactly("in-app:DELIVERED");
        // SMS is a fail-closed stub until a provider is configured: the attempt is evidence of non-delivery.
        JsonNode viaSms = recipient(report, smsResident);
        assertThat(viaSms.get("preferredChannel").asText()).isEqualTo("sms");
        assertThat(attemptSummary(viaSms)).containsExactly("sms:FAILED");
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
                .andExpect(jsonPath("$.availableChannels.length()").value(3));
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
                .andExpect(jsonPath("$.code").value("SOC-400-NOTIFICATION-PREFERENCE"));
        mockMvc.perform(put("/api/v1/me/notification-preference")
                        .with(actor(society, guard, "GUARD"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\": \"sms\"}"))
                .andExpect(status().isForbidden());
        assertThat(count(society, "resident_notification_preference", "resident_id = '" + guard + "'")).isZero();
    }

    /** Issuing twice, or concurrently, yields one notice and one notification per resident. */
    @Test
    void issuingIsIdempotentWithOneNotificationPerResident() throws Exception {
        UUID society = society();
        UUID secretary = member(society, "RESIDENT", "APPROVED");
        member(society, "RESIDENT", "APPROVED");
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
                        .content("{\"minimumNoticeDays\": 1}"))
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
