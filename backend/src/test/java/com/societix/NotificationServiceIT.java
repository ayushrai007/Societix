package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.notification.internal.InAppNotificationChannel;
import com.societix.platform.notification.internal.NotificationFallbackDispatcher;
import com.societix.platform.notification.internal.MembershipResidentContactResolver;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** SOC-30 acceptance and RLS checks using the real PostgreSQL runtime role. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
@Timeout(20)
class NotificationServiceIT {

    private final NotificationService notificationService;
    private final OutboxEventProcessor processor;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final InAppNotificationChannel inAppChannel;
    private final NotificationFallbackDispatcher fallbackDispatcher;
    private final MembershipResidentContactResolver contactResolver;
    private final PhoneNumberProtector phoneNumberProtector;

    @Autowired
    NotificationServiceIT(
            NotificationService notificationService,
            OutboxEventProcessor processor,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            InAppNotificationChannel inAppChannel,
            NotificationFallbackDispatcher fallbackDispatcher,
            MembershipResidentContactResolver contactResolver,
            PhoneNumberProtector phoneNumberProtector,
            PlatformTransactionManager transactionManager) {
        this.notificationService = notificationService;
        this.processor = processor;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.inAppChannel = inAppChannel;
        this.fallbackDispatcher = fallbackDispatcher;
        this.contactResolver = contactResolver;
        this.phoneNumberProtector = phoneNumberProtector;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** AC1 + AC3: a module request is stored in the outbox and delivered by the outbox processor. */
    @Test
    void moduleRequestIsDispatchedFromOutboxIntoResidentInbox() {
        Society society = createSociety("Notification delivery");
        UUID residentId = UUID.randomUUID();
        UUID eventId = notificationService.notifyResident(
                new NotificationRequest(society.getId(), residentId, "in-app", "Notice", "Water service at 3 PM"));

        assertThat(countOutboxEvents(society.getId(), eventId)).isEqualTo(1);
        assertThat(countNotifications(society.getId(), eventId)).isZero();

        assertThat(processor.process(society.getId(), eventId)).isTrue();
        assertThat(notificationFor(society.getId(), eventId))
                .containsExactly(residentId, "Notice", "Water service at 3 PM");
    }

    /** The database idempotency constraint holds even if the in-app adapter is invoked repeatedly. */
    @Test
    void inAppAdapterDoesNotCreateDuplicateInboxItemWhenInvokedTwice() {
        Society society = createSociety("Notification idempotency");
        UUID residentId = UUID.randomUUID();
        UUID eventId = notificationService.notifyResident(new NotificationRequest(
                society.getId(), residentId, "in-app", "Notice", "Building maintenance"));

        assertThat(processor.process(society.getId(), eventId)).isTrue();
        inTenant(society.getId(), () -> {
            inAppChannel.send(society.getId(), residentId, "Notice", "Building maintenance", eventId);
            return null;
        });
        inTenant(society.getId(), () -> {
            inAppChannel.send(society.getId(), residentId, "Notice", "Building maintenance", eventId);
            return null;
        });

        assertThat(countNotifications(society.getId(), eventId)).isEqualTo(1);
    }

    /** Tenant table requirement: RLS hides tenant A's inbox item while tenant B is active. */
    @Test
    void residentNotificationsAreIsolatedByTenant() {
        Society societyA = createSociety("Notification tenant A");
        Society societyB = createSociety("Notification tenant B");
        UUID eventId = notificationService.notifyResident(
                new NotificationRequest(societyA.getId(), UUID.randomUUID(), "in-app", "Private", "Tenant A only"));
        assertThat(processor.process(societyA.getId(), eventId)).isTrue();
        assertThat(countNotifications(societyA.getId(), eventId)).isEqualTo(1);

        assertThat(countNotifications(societyB.getId(), eventId)).isZero();
    }

    @Test
    void tenantCannotInsertNotificationForAnotherTenant() {
        Society societyA = createSociety("Notification write tenant A");
        Society societyB = createSociety("Notification write tenant B");
        UUID eventId = notificationService.notifyResident(new NotificationRequest(
                societyA.getId(), UUID.randomUUID(), "in-app", "Notice", "Tenant A event"));

        assertThatThrownBy(() -> inTenant(societyB.getId(), () -> jdbcTemplate.update(
                        "insert into resident_notification "
                                + "(tenant_id, event_id, resident_id, title, body) values (?, ?, ?, ?, ?)",
                        societyA.getId(),
                        eventId,
                        UUID.randomUUID(),
                        "Injected",
                        "Tenant B cannot write for tenant A")))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));
    }

    @Test
    void notificationTableFailsClosedWithoutTenantAndWithMalformedTenant() {
        Society society = createSociety("Notification fail closed");
        UUID eventId = notificationService.notifyResident(new NotificationRequest(
                society.getId(), UUID.randomUUID(), "in-app", "Notice", "Fail closed"));

        assertThat(processor.process(society.getId(), eventId)).isTrue();
        assertThat(countNotifications(society.getId(), eventId)).isEqualTo(1);
        assertThat(countWithoutTenant()).isZero();
        assertThatThrownBy(() -> insertNotificationWithoutTenant(society.getId(), eventId))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));
        assertThat(countWithTenantValue("not-a-uuid")).isZero();
        assertThatThrownBy(() -> insertNotificationWithTenantValue(
                        society.getId(), eventId, "not-a-uuid"))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));
    }

    /** AC2: the selected channel outcome and its delivery time are retained under tenant RLS. */
    @Test
    void deliveryAttemptIsLoggedWithTimestampAndIsolatedByTenant() {
        Society societyA = createSociety("Notification log tenant A");
        Society societyB = createSociety("Notification log tenant B");
        UUID eventId = notificationService.notifyResident(new NotificationRequest(
                societyA.getId(), UUID.randomUUID(), "in-app", "Notice", "Meter reading tomorrow"));

        assertThat(processor.process(societyA.getId(), eventId)).isTrue();
        assertThat(deliveryAttemptCount(societyA.getId(), eventId)).isEqualTo(1);
        assertThat(inTenant(societyA.getId(), () -> jdbcTemplate.queryForObject(
                        "select status = 'DELIVERED' and delivered_at is not null "
                                + "and attempted_at is not null from notification_delivery_attempt "
                                + "where event_id = ?",
                        Boolean.class,
                        eventId)))
                .isTrue();
        assertThat(deliveryAttemptCount(societyB.getId(), eventId)).isZero();
        assertThat(deliveryAttemptsWithoutTenant()).isZero();
        assertThatThrownBy(() -> inTenant(societyB.getId(), () -> jdbcTemplate.update(
                        "insert into notification_delivery_attempt "
                                + "(tenant_id, event_id, channel_key, status) values (?, ?, 'sms', 'FAILED')",
                        societyA.getId(),
                        eventId)))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));
        assertThatThrownBy(() -> insertDeliveryAttemptWithoutTenant(societyA.getId(), eventId))
                .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("row-level security"));

        // Reprocessing the same outbox event is a no-op, and the unique log key remains one row.
        assertThat(processor.process(societyA.getId(), eventId)).isFalse();
        assertThat(deliveryAttemptCount(societyA.getId(), eventId)).isEqualTo(1);
    }

    /** AC1 + AC2: a signed provider failure resumes at the next rung and logs the SMS failure. */
    @Test
    void smsFallbackAttemptIsLoggedAfterWhatsAppFailure() {
        Society society = createSociety("Notification callback fallback");
        UUID eventId = notificationService.notifyResident(new NotificationRequest(
                society.getId(), UUID.randomUUID(), "whatsapp", "Meeting notice", "AGM begins at 6 PM"));

        fallbackDispatcher.fallbackAfterWhatsAppFailure(society.getId(), eventId);

        assertThat(inTenant(society.getId(), () -> jdbcTemplate.queryForObject(
                        "select count(*) from notification_delivery_attempt "
                                + "where event_id = ? and channel_key = 'sms' and status = 'FAILED' "
                                + "and delivered_at is null and attempted_at is not null",
                        Integer.class,
                        eventId)))
                .isEqualTo(1);
        assertThat(inTenant(society.getId(), () -> jdbcTemplate.queryForObject(
                        "select count(*) from notification_delivery_attempt "
                                + "where event_id = ? and channel_key = 'whatsapp'",
                        Integer.class,
                        eventId)))
                .isZero();
    }

    @Test
    void notificationRequestCannotRebindAnExistingTenantTransaction() {
        Society societyA = createSociety("Notification binding tenant A");
        Society societyB = createSociety("Notification binding tenant B");
        transactions.executeWithoutResult(status -> {
            setTenant(societyA.getId());
            assertThatThrownBy(() -> notificationService.notifyResident(new NotificationRequest(
                            societyB.getId(), UUID.randomUUID(), "in-app", "Notice", "Wrong tenant")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not match");
            assertThat(currentTenant()).isEqualTo(societyA.getId().toString());
            status.setRollbackOnly();
        });
    }

    @Test
    void whatsappContactLookupDecryptsOnlyAnApprovedResidentInTheActiveSociety() {
        Society societyA = createSociety("WhatsApp contact tenant A");
        Society societyB = createSociety("WhatsApp contact tenant B");
        UUID residentUserIdA = createApprovedResident(societyA.getId(), "+919876543210");
        UUID residentUserIdB = createApprovedResident(societyB.getId(), "+919876543211");

        assertThat(inTenant(societyA.getId(), () ->
                        contactResolver.resolveWhatsAppNumber(societyA.getId(), residentUserIdA)))
                .isEqualTo("+919876543210");
        assertThatThrownBy(() -> inTenant(societyA.getId(), () ->
                        contactResolver.resolveWhatsAppNumber(societyB.getId(), residentUserIdB)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");
        assertThatThrownBy(() -> inTenant(societyA.getId(), () ->
                        contactResolver.resolveWhatsAppNumber(societyA.getId(), residentUserIdB)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("was not found");
    }

    @Test
    void whatsappContactLookupRejectsPendingMemberships() {
        Society society = createSociety("WhatsApp pending contact");
        UUID residentUserId = createResidentMembership(society.getId(), "+919876543212", "PENDING");

        assertThatThrownBy(() -> inTenant(society.getId(), () ->
                        contactResolver.resolveWhatsAppNumber(society.getId(), residentUserId)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("was not found");
    }

    private UUID createApprovedResident(UUID societyId, String phoneNumber) {
        return createResidentMembership(societyId, phoneNumber, "APPROVED");
    }

    private UUID createResidentMembership(UUID societyId, String phoneNumber, String status) {
        UUID identityId = UUID.randomUUID();
        UUID membershipId = UUID.randomUUID();
        inTenant(societyId, () -> {
            jdbcTemplate.update(
                    "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                    identityId,
                    "whatsapp-test-" + UUID.randomUUID(),
                    phoneNumberProtector.encrypt(phoneNumber));
            jdbcTemplate.update(
                    """
                    INSERT INTO society_membership (id, tenant_id, identity_id, display_name, membership_type, status)
                    VALUES (?, ?, ?, 'Test Member', 'RESIDENT', ?)
                    """,
                    membershipId,
                    societyId,
                    identityId,
                    status);
            return null;
        });
        return identityId;
    }

    private Society createSociety(String prefix) {
        return onboarding.onboard(new CreateSocietyRequest(
                prefix + " " + UUID.randomUUID(), "5 Notification Road, Pune", "MH"));
    }

    private int countOutboxEvents(UUID societyId, UUID eventId) {
        return inTenant(societyId, () -> jdbcTemplate.queryForObject(
                "select count(*) from outbox where id = ?", Integer.class, eventId));
    }

    private int countNotifications(UUID societyId, UUID eventId) {
        return inTenant(societyId, () -> jdbcTemplate.queryForObject(
                "select count(*) from resident_notification where event_id = ?", Integer.class, eventId));
    }

    private int deliveryAttemptCount(UUID societyId, UUID eventId) {
        return inTenant(societyId, () -> jdbcTemplate.queryForObject(
                "select count(*) from notification_delivery_attempt where event_id = ?", Integer.class, eventId));
    }

    private int deliveryAttemptsWithoutTenant() {
        return transactions.execute(status -> jdbcTemplate.queryForObject(
                "select count(*) from notification_delivery_attempt", Integer.class));
    }

    private void insertDeliveryAttemptWithoutTenant(UUID societyId, UUID eventId) {
        transactions.executeWithoutResult(status -> jdbcTemplate.update(
                "insert into notification_delivery_attempt "
                        + "(tenant_id, event_id, channel_key, status) values (?, ?, 'sms', 'FAILED')",
                societyId,
                eventId));
    }

    private java.util.List<Object> notificationFor(UUID societyId, UUID eventId) {
        return inTenant(societyId, () -> jdbcTemplate.queryForList(
                "select resident_id, title, body from resident_notification where event_id = ?",
                eventId).stream().flatMap(row -> java.util.stream.Stream.of(
                        row.get("resident_id"), row.get("title"), row.get("body"))).toList());
    }

    private int countWithoutTenant() {
        return transactions.execute(status -> jdbcTemplate.queryForObject(
                "select count(*) from resident_notification", Integer.class));
    }

    private int countWithTenantValue(String tenantValue) {
        return transactions.execute(status -> {
            setTenantValue(tenantValue);
            return jdbcTemplate.queryForObject("select count(*) from resident_notification", Integer.class);
        });
    }

    private void insertNotificationWithoutTenant(UUID societyId, UUID eventId) {
        transactions.executeWithoutResult(status -> jdbcTemplate.update(
                "insert into resident_notification "
                        + "(tenant_id, event_id, resident_id, title, body) values (?, ?, ?, ?, ?)",
                societyId,
                eventId,
                UUID.randomUUID(),
                "No tenant",
                "Must fail closed"));
    }

    private void insertNotificationWithTenantValue(UUID societyId, UUID eventId, String tenantValue) {
        transactions.executeWithoutResult(status -> {
            setTenantValue(tenantValue);
            jdbcTemplate.update(
                    "insert into resident_notification "
                            + "(tenant_id, event_id, resident_id, title, body) values (?, ?, ?, ?, ?)",
                    societyId,
                    eventId,
                    UUID.randomUUID(),
                    "Malformed tenant",
                    "Must fail closed");
        });
    }

    private String currentTenant() {
        return jdbcTemplate.queryForObject("select current_setting('app.tenant_id', true)", String.class);
    }

    private void setTenant(UUID societyId) {
        setTenantValue(societyId.toString());
    }

    private void setTenantValue(String tenantValue) {
        jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenantValue);
    }

    private <T> T inTenant(UUID societyId, java.util.function.Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return work.get();
        });
    }
}
