package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.identity.internal.FirebaseClaimsClient;
import com.societix.platform.identity.internal.MembershipService;
import com.societix.platform.notification.DeepLink;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-32: a resident reads and marks their own in-app inbox, and nobody else's. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ResidentInboxIT {

    @Autowired private MembershipService memberships;
    @Autowired private SocietyOnboardingService societies;
    @Autowired private NotificationService notifications;
    @Autowired private OutboxEventProcessor processor;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private MockMvc mockMvc;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    @BeforeEach
    void configureFirebaseClaimsClient() {
        when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    @Test
    void residentPagesTheirInboxNewestFirstAndFiltersUnread() throws Exception {
        UUID society = createSociety();
        Member asha = approvedMember(society, "asha");
        Member ravi = approvedMember(society, "ravi");
        UUID invoice = UUID.randomUUID();
        List<UUID> ashaIds = new java.util.ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            ashaIds.add(deliver(society, asha.identityId(), "Notice " + i, i == 5 ? new DeepLink("invoice", invoice) : null));
        }
        deliver(society, ravi.identityId(), "For Ravi", null);

        JsonNode first = json(mockMvc.perform(get("/api/v1/me/notifications?limit=2").with(asha.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].title").value("Notice 5"))
                .andExpect(jsonPath("$.items[0].resourceType").value("invoice"))
                .andExpect(jsonPath("$.items[0].resourceId").value(invoice.toString()))
                .andExpect(jsonPath("$.items[0].readAt").doesNotExist())
                .andExpect(jsonPath("$.items[1].title").value("Notice 4"))
                .andExpect(jsonPath("$.items[1].resourceType").doesNotExist()));
        String cursor = first.get("nextCursor").stringValue();
        JsonNode second = json(mockMvc.perform(get("/api/v1/me/notifications?limit=2&cursor=" + cursor).with(asha.token()))
                .andExpect(jsonPath("$.items[0].title").value("Notice 3"))
                .andExpect(jsonPath("$.items[1].title").value("Notice 2")));
        mockMvc.perform(get("/api/v1/me/notifications?limit=2&cursor=" + second.get("nextCursor").stringValue())
                        .with(asha.token()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].title").value("Notice 1"))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        mockMvc.perform(post("/api/v1/me/notifications/{id}/read", ashaIds.get(3)).with(asha.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readAt").exists());
        mockMvc.perform(get("/api/v1/me/notifications?unread=true").with(asha.token()))
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[*].title").value(org.hamcrest.Matchers.contains(
                        "Notice 5", "Notice 3", "Notice 2", "Notice 1")));
        mockMvc.perform(get("/api/v1/me/notifications?unread=true&limit=2").with(asha.token()))
                .andExpect(jsonPath("$.items[*].title").value(org.hamcrest.Matchers.contains("Notice 5", "Notice 3")));
        mockMvc.perform(get("/api/v1/me/notifications").with(ravi.token()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].title").value("For Ravi"));
        mockMvc.perform(get("/api/v1/me/notifications?cursor=not-a-cursor").with(asha.token()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void readMarkersAndUnreadCountAreIdempotent() throws Exception {
        UUID society = createSociety();
        Member asha = approvedMember(society, "asha");
        UUID one = deliver(society, asha.identityId(), "One", null);
        deliver(society, asha.identityId(), "Two", null);
        deliver(society, asha.identityId(), "Three", null);

        mockMvc.perform(get("/api/v1/me/notifications/unread-count").with(asha.token()))
                .andExpect(jsonPath("$.unreadCount").value(3));
        String firstRead = json(mockMvc.perform(post("/api/v1/me/notifications/{id}/read", one).with(asha.token()))
                .andExpect(status().isOk())).get("readAt").stringValue();
        mockMvc.perform(post("/api/v1/me/notifications/{id}/read", one).with(asha.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readAt").value(firstRead));
        mockMvc.perform(get("/api/v1/me/notifications/unread-count").with(asha.token()))
                .andExpect(jsonPath("$.unreadCount").value(2));

        mockMvc.perform(post("/api/v1/me/notifications/read-all").with(asha.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.markedRead").value(2));
        mockMvc.perform(post("/api/v1/me/notifications/read-all").with(asha.token()))
                .andExpect(jsonPath("$.markedRead").value(0));
        mockMvc.perform(get("/api/v1/me/notifications/unread-count").with(asha.token()))
                .andExpect(jsonPath("$.unreadCount").value(0));
        mockMvc.perform(get("/api/v1/me/notifications").with(asha.token()))
                .andExpect(jsonPath("$.items[?(@.title == 'One')].readAt").value(firstRead));
    }

    @Test
    void aResidentCannotReadOrMarkAnotherResidentsOrSocietysNotification() throws Exception {
        UUID society = createSociety();
        UUID otherSociety = createSociety();
        Member asha = approvedMember(society, "asha");
        Member ravi = approvedMember(society, "ravi");
        Member meera = approvedMember(otherSociety, "meera");
        UUID ravis = deliver(society, ravi.identityId(), "Ravi's dues", null);
        UUID meeras = deliver(otherSociety, meera.identityId(), "Meera's notice", null);

        mockMvc.perform(post("/api/v1/me/notifications/{id}/read", ravis).with(asha.token()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/me/notifications/{id}/read", meeras).with(asha.token()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/me/notifications/read-all").with(asha.token()))
                .andExpect(jsonPath("$.markedRead").value(0));
        mockMvc.perform(get("/api/v1/me/notifications/unread-count").with(ravi.token()))
                .andExpect(jsonPath("$.unreadCount").value(1));
        mockMvc.perform(get("/api/v1/me/notifications/unread-count").with(meera.token()))
                .andExpect(jsonPath("$.unreadCount").value(1));
        mockMvc.perform(get("/api/v1/me/notifications")).andExpect(status().isUnauthorized());
    }

    @Test
    void theRuntimeRoleMayUpdateOnlyTheReadTime() {
        UUID society = createSociety();
        UUID resident = UUID.randomUUID();
        UUID id = deliver(society, resident, "Notice", null);

        assertThat(jdbcTemplate.queryForList(
                        "SELECT column_name FROM information_schema.column_privileges "
                                + "WHERE table_name = 'resident_notification' AND privilege_type = 'UPDATE' "
                                + "AND grantee = current_user",
                        String.class))
                .containsExactly("read_at");
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> transactions.executeWithoutResult(transaction -> {
                    setTenant(society);
                    jdbcTemplate.update("UPDATE resident_notification SET title = 'Changed' WHERE id = ?", id);
                }))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> transactions.executeWithoutResult(transaction -> {
                    setTenant(society);
                    jdbcTemplate.update("DELETE FROM resident_notification WHERE id = ?", id);
                }))
                .rootCause().hasMessageContaining("permission denied");
        // Once read, the read time cannot be cleared or moved.
        java.sql.Timestamp read = transactions.execute(transaction -> {
            setTenant(society);
            jdbcTemplate.update("UPDATE resident_notification SET read_at = now() WHERE id = ?", id);
            jdbcTemplate.update("UPDATE resident_notification SET read_at = NULL WHERE id = ?", id);
            return jdbcTemplate.queryForObject("SELECT read_at FROM resident_notification WHERE id = ?",
                    java.sql.Timestamp.class, id);
        });
        assertThat(read).isNotNull();
    }

    @Test
    void aDeepLinkIsATypeAndIdNeverAUrl() {
        assertThatThrownBy(() -> new DeepLink("https://evil.example", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeepLink("Invoice", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        UUID society = createSociety();
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        UUID eventId = notifications.notifyResident(
                new NotificationRequest(society, UUID.randomUUID(), "in-app", "Notice", "Body"));
        assertThatThrownBy(() -> transactions.executeWithoutResult(transaction -> {
                    setTenant(society);
                    jdbcTemplate.update("INSERT INTO resident_notification "
                                    + "(tenant_id, event_id, resident_id, title, body, resource_type) VALUES (?, ?, ?, 'T', 'B', 'invoice')",
                            society, eventId, UUID.randomUUID());
                }))
                .hasMessageContaining("resident_notification_link_complete");
    }

    private UUID deliver(UUID society, UUID resident, String title, DeepLink link) {
        UUID eventId = notifications.notifyResident(
                new NotificationRequest(society, resident, "in-app", title, "Body of " + title, link));
        assertThat(processor.process(society, eventId)).isTrue();
        return new TransactionTemplate(transactionManager).execute(transaction -> {
            setTenant(society);
            return jdbcTemplate.queryForObject(
                    "SELECT id FROM resident_notification WHERE tenant_id = ? AND event_id = ?",
                    UUID.class, society, eventId);
        });
    }

    private Member approvedMember(UUID society, String name) {
        String uid = name + "-" + UUID.randomUUID();
        MembershipResponse pending = memberships.requestMembership(
                uid, "+919876543240", society, MembershipType.RESIDENT,
                new UnitApplicationRequest(null,
                        new ProposedUnitDetails(name + "-" + UUID.randomUUID(), "A", "1", BigDecimal.valueOf(800)),
                        UnitRelationship.OWNER),
                "Test Member", null);
        MembershipResponse approved = memberships.approve(society, pending.membershipId(), Set.of(Role.OWNER), "platform-admin");
        UUID identityId = jdbcTemplate.queryForObject(
                "SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identityId.toString())
                        .claim("tenantId", society.toString())
                        .claim("authorizationVersion", approved.authorizationVersion())
                        .claim("membershipAuthorizationVersion", approved.authorizationVersion())
                        .claim("roles", List.of(Role.OWNER.name())))
                .authorities(new SimpleGrantedAuthority(Role.OWNER.authority()));
        return new Member(identityId, token);
    }

    private record Member(UUID identityId, RequestPostProcessor token) {}

    private JsonNode json(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private void setTenant(UUID society) {
        jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
    }

    private UUID createSociety() {
        return societies.onboard(new CreateSocietyRequest("Inbox " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }
}
