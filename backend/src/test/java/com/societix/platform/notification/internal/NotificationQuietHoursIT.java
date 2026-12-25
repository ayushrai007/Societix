package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.notification.MessageClass;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxDeferral;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.outbox.internal.OutboxFailureRecorder;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** SOC-33: message classes, quiet hours and late WhatsApp callbacks against the real database. */
@SpringBootTest(properties = {
        "societix.outbox.poller.enabled=false",
        "societix.notifications.quiet-hours-enabled=true"})
@Import(TestcontainersConfiguration.class)
class NotificationQuietHoursIT {

    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    @Autowired private NotificationService notifications;
    @Autowired private OutboxEventProcessor processor;
    @Autowired private OutboxFailureRecorder failureRecorder;
    @Autowired private NotificationFallbackDispatcher fallbackDispatcher;
    @Autowired private NotificationDeliveryAttemptStore attempts;
    @Autowired private SocietyOnboardingService societies;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private PostgreSQLContainer postgres;

    @Test
    void heldClassesOnWhatsAppAndSmsWaitForTheEndOfQuietHoursAndUrgentOnesDoNot() throws Exception {
        UUID society = createSociety();
        Instant end = quietNow(society);

        UUID transactional = send(society, "whatsapp", MessageClass.TRANSACTIONAL);
        UUID community = send(society, "sms", MessageClass.COMMUNITY);
        UUID emergency = send(society, "whatsapp", MessageClass.EMERGENCY);
        UUID actionRequired = send(society, "sms", MessageClass.ACTION_REQUIRED);
        UUID inApp = send(society, "in-app", MessageClass.COMMUNITY);
        UUID unnamed = inTenant(society, () -> notifications.notifyResident(
                new NotificationRequest(society, UUID.randomUUID(), "whatsapp", "Receipt", "Paid")));

        assertThat(dueAt(society, transactional)).isEqualTo(end);
        assertThat(dueAt(society, community)).isEqualTo(end);
        assertThat(dueAt(society, unnamed)).as("no class means TRANSACTIONAL").isEqualTo(end);
        assertThat(dueAt(society, emergency)).isBefore(Instant.now().plusSeconds(1));
        assertThat(dueAt(society, actionRequired)).isBefore(Instant.now().plusSeconds(1));
        assertThat(dueAt(society, inApp)).isBefore(Instant.now().plusSeconds(1));
        assertThat(payloadClass(society, community)).isEqualTo("COMMUNITY");

        assertThat(process(society, transactional)).as("not due yet").isFalse();
        assertThat(process(society, inApp)).isTrue();
        // The emergency send is attempted now (the test WhatsApp and SMS providers are not configured).
        assertThatThrownBy(() -> process(society, emergency))
                .isInstanceOf(com.societix.platform.notification.NotificationDeliveryException.class);
        assertThat(attemptCount(society, emergency, "whatsapp")).isEqualTo(1);
    }

    @Test
    void aSendThatBecomesDueInsideQuietHoursIsDeferredWithoutCountingAnAttempt() throws Exception {
        UUID society = createSociety();
        setQuietHours(society, LocalTime.now(KOLKATA).plusHours(3), LocalTime.now(KOLKATA).plusHours(4));
        UUID event = send(society, "whatsapp", MessageClass.TRANSACTIONAL);
        Instant end = quietNow(society);

        assertThatThrownBy(() -> process(society, event))
                .isInstanceOfSatisfying(OutboxDeferral.class, deferral -> assertThat(deferral.until()).isEqualTo(end));
        assertThat(attemptCount(society, event, "whatsapp")).as("nothing was sent").isZero();

        failureRecorder.recordDeferral(society, event, end);
        assertThat(dueAt(society, event)).isEqualTo(end);
        assertThat(inTenant(society, () -> jdbcTemplate.queryForObject(
                        "SELECT attempts FROM outbox WHERE id = ?", Integer.class, event)))
                .isZero();
    }

    @Test
    void aFailedCallbackAfterSentFallsBackAndNeverReplacesDelivered() throws Exception {
        UUID society = createSociety();
        setQuietHours(society, LocalTime.now(KOLKATA).plusHours(3), LocalTime.now(KOLKATA).plusHours(4));

        // FAILED after SENT (the provider accepted the message): stored as FAILED and the SMS fallback runs.
        UUID afterSent = send(society, "whatsapp", MessageClass.TRANSACTIONAL);
        insertAttempt(society, afterSent, "whatsapp", "SENT");
        callback(society, afterSent, "failed");
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, afterSent);
        assertThat(attemptStatus(society, afterSent, "whatsapp")).isEqualTo("FAILED");
        assertThat(attemptCount(society, afterSent, "sms")).isEqualTo(1);

        // A late FAILED after DELIVERED changes nothing and sends no SMS.
        UUID afterDelivered = send(society, "whatsapp", MessageClass.TRANSACTIONAL);
        insertAttempt(society, afterDelivered, "whatsapp", "SENT");
        callback(society, afterDelivered, "delivered");
        callback(society, afterDelivered, "failed");
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, afterDelivered);
        assertThat(attemptStatus(society, afterDelivered, "whatsapp")).isEqualTo("DELIVERED");
        assertThat(attemptCount(society, afterDelivered, "sms")).isZero();
        // A late SENT after DELIVERED does not move it back either.
        callback(society, afterDelivered, "sent");
        assertThat(attemptStatus(society, afterDelivered, "whatsapp")).isEqualTo("DELIVERED");
    }

    @Test
    void aFallbackSmsInsideQuietHoursWaitsAsItsOwnEventOnce() throws Exception {
        UUID society = createSociety();
        setQuietHours(society, LocalTime.now(KOLKATA).plusHours(3), LocalTime.now(KOLKATA).plusHours(4));
        UUID event = send(society, "whatsapp", MessageClass.COMMUNITY);
        insertAttempt(society, event, "whatsapp", "SENT");
        Instant end = quietNow(society);

        callback(society, event, "failed");
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, event);
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, event);

        assertThat(attemptCount(society, event, "sms")).as("no SMS at night").isZero();
        UUID replacement = inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT id FROM outbox WHERE payload->>'fallbackOf' = ? AND payload->>'channelKey' = 'sms'",
                UUID.class, event.toString()));
        assertThat(dueAt(society, replacement)).isEqualTo(end);
        assertThat(payloadClass(society, replacement)).isEqualTo("COMMUNITY");
    }

    /**
     * The deferred SMS and a repeated callback after quiet hours both deliver the original notification,
     * so they claim one SMS attempt between them and the deferred event never sends a second SMS.
     */
    @Test
    void aRepeatedCallbackAfterQuietHoursAndTheDeferredSmsSendOneSms() throws Exception {
        UUID society = createSociety();
        UUID event = send(society, "whatsapp", MessageClass.COMMUNITY);
        insertAttempt(society, event, "whatsapp", "SENT");
        quietNow(society);
        callback(society, event, "failed");
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, event);
        UUID deferred = inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT id FROM outbox WHERE payload->>'fallbackOf' = ?", UUID.class, event.toString()));

        // Quiet hours end; WhatsApp repeats its failure callback, which takes the immediate path.
        setQuietHours(society, LocalTime.now(KOLKATA).plusHours(3), LocalTime.now(KOLKATA).plusHours(4));
        fallbackDispatcher.fallbackAfterWhatsAppFailure(society, event);
        assertThat(attemptCount(society, event, "sms")).isEqualTo(1);
        String smsAfterCallback = attemptStatus(society, event, "sms");

        // The deferred event becomes due and is processed.
        inTenant(society, () -> jdbcTemplate.update(
                "UPDATE outbox SET next_attempt_at = now() WHERE id = ?", deferred));
        // The SMS already ran under the original notification (the test provider fails it), so the deferred
        // event sends nothing and ends where the original's route ended.
        assertThatThrownBy(() -> process(society, deferred))
                .isInstanceOf(com.societix.platform.notification.NotificationDeliveryException.class)
                .hasMessageContaining("All notification channels failed");

        assertThat(attemptCount(society, event, "sms")).as("still the one SMS claim").isEqualTo(1);
        assertThat(attemptStatus(society, event, "sms")).isEqualTo(smsAfterCallback);
        assertThat(inTenant(society, () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM notification_delivery_attempt WHERE event_id = ?",
                        Integer.class, deferred)))
                .as("the deferred event records nothing under its own id")
                .isZero();
    }

    private UUID send(UUID society, String channel, MessageClass messageClass) {
        return inTenant(society, () -> notifications.notifyResident(new NotificationRequest(
                society, UUID.randomUUID(), channel, "Notice", "Water tank cleaning", messageClass)));
    }

    /** Makes it quiet now: from an hour ago to an hour ahead, society time. Returns when it ends. */
    private Instant quietNow(UUID society) throws Exception {
        LocalTime now = LocalTime.now(KOLKATA).withNano(0);
        LocalTime start = now.minusHours(1);
        LocalTime end = now.plusHours(1);
        setQuietHours(society, start, end);
        java.time.ZonedDateTime local = java.time.ZonedDateTime.now(KOLKATA);
        java.time.LocalDate endDate = end.isBefore(local.toLocalTime()) ? local.toLocalDate().plusDays(1) : local.toLocalDate();
        return endDate.atTime(end).atZone(KOLKATA).toInstant();
    }

    private void setQuietHours(UUID society, LocalTime start, LocalTime end) throws Exception {
        try (Connection owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                PreparedStatement update = owner.prepareStatement(
                        "UPDATE society SET quiet_hours_start = ?, quiet_hours_end = ? WHERE id = ?")) {
            update.setObject(1, start.withNano(0));
            update.setObject(2, end.withNano(0));
            update.setObject(3, society);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private void insertAttempt(UUID society, UUID event, String channel, String status) {
        inTenant(society, () -> jdbcTemplate.update(
                "INSERT INTO notification_delivery_attempt (tenant_id, event_id, channel_key, status) VALUES (?, ?, ?, ?)",
                society, event, channel, status));
    }

    private boolean process(UUID society, UUID event) {
        return processor.process(society, event);
    }

    private Instant dueAt(UUID society, UUID event) {
        return inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT next_attempt_at FROM outbox WHERE id = ?", Timestamp.class, event)).toInstant();
    }

    private String payloadClass(UUID society, UUID event) {
        return inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT payload->>'messageClass' FROM outbox WHERE id = ?", String.class, event));
    }

    private int attemptCount(UUID society, UUID event, String channel) {
        return inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery_attempt WHERE event_id = ? AND channel_key = ?",
                Integer.class, event, channel));
    }

    private String attemptStatus(UUID society, UUID event, String channel) {
        return inTenant(society, () -> jdbcTemplate.queryForObject(
                "SELECT status FROM notification_delivery_attempt WHERE event_id = ? AND channel_key = ? "
                        + "ORDER BY attempt_number DESC LIMIT 1",
                String.class, event, channel));
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }

    private UUID createSociety() {
        return societies.onboard(new CreateSocietyRequest("Quiet " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }

    /** A signed WhatsApp status callback, which runs in the webhook's transaction. */
    private void callback(UUID society, UUID event, String status) {
        inTenant(society, () -> {
            attempts.recordWhatsAppStatus(society, event, status);
            return null;
        });
    }
}
