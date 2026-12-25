package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-166: one notice model with drafts, a frozen audience, corrections and per-recipient read state. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class GeneralNoticeIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbc;

    @Autowired
    GeneralNoticeIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbc, JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
        this.fixtures = new SocietyFixtures(onboarding, jdbc, jsonMapper, transactionManager);
    }

    private record Society(UUID tenant, Member secretary, Member treasurer, Member owner, Member tenantResident,
                           Member guard) {}

    @Test
    void aDraftIsPublishedOnceToTheAudienceFrozenAtPublication() throws Exception {
        Society s = society();
        JsonNode draft = json(perform(post("/api/v1/notices").header("Idempotency-Key", "circular-1"), s.treasurer(),
                        notice("CIRCULAR", "ALL_RESIDENTS", "Water cut", "Tank cleaning on **Saturday**."))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.bodyHtml").value("<p>Tank cleaning on <strong>Saturday</strong>.</p>")));
        UUID id = UUID.fromString(draft.get("id").asString());

        perform(patch("/api/v1/notices/{id}", id), s.treasurer(), Map.of("expectedVersion", 0, "title", "Water cut on Saturday"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        perform(patch("/api/v1/notices/{id}", id), s.treasurer(), Map.of("expectedVersion", 0, "title", "Old edit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        perform(post("/api/v1/notices/{id}/publish", id).header("Idempotency-Key", "pub-t"), s.treasurer(),
                        Map.of("expectedVersion", 1))
                .andExpect(status().isForbidden());
        perform(post("/api/v1/notices/{id}/publish", id).header("Idempotency-Key", "pub-old"), s.secretary(),
                        Map.of("expectedVersion", 0))
                .andExpect(status().isConflict());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/notices/{id}/publish", id).header("Idempotency-Key", "pub-1"), s.secretary(),
                            Map.of("expectedVersion", 1))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PUBLISHED"))
                    .andExpect(jsonPath("$.recipientCount").value(4));
        }

        // Each of the four approved residents got one delivery, each tied to its notification event in
        // the outbox. The guard is not a resident.
        assertThat(fixtures.count(s.tenant(), "governance_notice_delivery", "notice_id = ?", id)).isEqualTo(4);
        assertThat(fixtures.count(s.tenant(), "governance_notice_delivery d join outbox o on o.id = d.notification_event_id",
                "d.notice_id = ? and o.event_type = 'notification.requested' and o.payload->>'residentId' = d.resident_id::text",
                id)).isEqualTo(4);
        assertThat(fixtures.count(s.tenant(), "governance_notice_delivery", "resident_id = ?", s.guard().userId())).isZero();

        // Someone who joins afterwards is not a recipient.
        Member newcomer = fixtures.member(s.tenant(), "OWNER");
        perform(get("/api/v1/me/notices"), newcomer).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        perform(get("/api/v1/me/notices/{id}", id), newcomer).andExpect(status().isNotFound());

        // A published notice never changes, through the API or SQL.
        perform(patch("/api/v1/notices/{id}", id), s.treasurer(), Map.of("expectedVersion", 2, "title", "Changed"))
                .andExpect(status().isConflict());
        assertThatThrownBy(() -> fixtures.inTenant(s.tenant(), () -> jdbc.update(
                        "update governance_notice set title = 'Changed' where id = ?", id)))
                .hasMessageContaining("a published notice cannot change");
    }

    @Test
    void recipientsReadTheirNoticesAndTheCommitteeSeesWhoHasNot() throws Exception {
        Society s = society();
        UUID id = published(s, "ALL_RESIDENTS", "AGM minutes", "Minutes are attached.");

        perform(get("/api/v1/me/notices"), s.owner())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id.toString()))
                .andExpect(jsonPath("$.items[0].readAt").doesNotExist())
                .andExpect(jsonPath("$.items[0].bodyHtml").value("<p>Minutes are attached.</p>"))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
        String firstRead = json(perform(post("/api/v1/me/notices/{id}/read", id), s.owner())
                        .andExpect(status().isOk())).get("readAt").asString();
        perform(post("/api/v1/me/notices/{id}/read", id), s.owner())
                .andExpect(jsonPath("$.readAt").value(firstRead));

        perform(get("/api/v1/notices/{id}/recipients?read=false", id), s.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[?(@.residentId=='" + s.owner().userId() + "')]").isEmpty());
        perform(get("/api/v1/notices/{id}/recipients?read=true", id), s.secretary())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].residentId").value(s.owner().userId().toString()));
        perform(get("/api/v1/notices/{id}/recipients", id), s.owner()).andExpect(status().isForbidden());
    }

    @Test
    void aCorrectionGoesToTheOriginalRecipientsAndLeavesTheOriginalAsItWas() throws Exception {
        Society s = society();
        UUID id = published(s, "OWNERS", "Maintenance due", "Pay by the 10th.");
        Member newOwner = fixtures.member(s.tenant(), "OWNER");

        JsonNode correction = json(perform(post("/api/v1/notices/{id}/corrections", id).header("Idempotency-Key", "fix-1"),
                        s.secretary(), Map.of("bodyMarkdown", "Pay by the **15th**."))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.title").value("Correction: Maintenance due"))
                .andExpect(jsonPath("$.correctsNoticeId").value(id.toString())));
        UUID correctionId = UUID.fromString(correction.get("id").asString());

        // OWNERS at publication: the secretary, the treasurer and the owner, not the tenant resident.
        assertThat(correction.get("recipientCount").asInt()).isEqualTo(3);
        perform(get("/api/v1/me/notices/{id}", correctionId), newOwner).andExpect(status().isNotFound());
        perform(get("/api/v1/me/notices/{id}", correctionId), s.tenantResident()).andExpect(status().isNotFound());
        perform(get("/api/v1/me/notices/{id}", correctionId), s.owner())
                .andExpect(jsonPath("$.correctsNoticeId").value(id.toString()));
        perform(get("/api/v1/notices/{id}", id), s.secretary())
                .andExpect(jsonPath("$.bodyMarkdown").value("Pay by the 10th."))
                .andExpect(jsonPath("$.correctionIds[0]").value(correctionId.toString()));
    }

    @Test
    void audiencesBodiesAndSocietiesAreKeptApart() throws Exception {
        Society s = society();
        UUID committeeOnly = published(s, "COMMITTEE", "Committee meeting", "<script>alert(1)</script> Sunday.");
        perform(get("/api/v1/me/notices/{id}", committeeOnly), s.treasurer())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bodyHtml").value("<p>&lt;script&gt;alert(1)&lt;/script&gt; Sunday.</p>"));
        perform(get("/api/v1/me/notices/{id}", committeeOnly), s.owner()).andExpect(status().isNotFound());

        Society other = society();
        perform(get("/api/v1/notices/{id}", committeeOnly), other.secretary()).andExpect(status().isNotFound());
        perform(post("/api/v1/notices/{id}/corrections", committeeOnly).header("Idempotency-Key", "x"),
                        other.secretary(), Map.of("bodyMarkdown", "Hijack"))
                .andExpect(status().isNotFound());

        Map<String, Object> past = notice("CIRCULAR", "ALL_RESIDENTS", "Old", "Old news");
        past.put("expiresOn", "2020-01-01");
        perform(post("/api/v1/notices").header("Idempotency-Key", "past"), s.treasurer(), past)
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/notices").header("Idempotency-Key", "bad-kind"), s.treasurer(),
                        notice("MEETING_NOTICE", "ALL_RESIDENTS", "AGM", "Use /meetings"))
                .andExpect(status().isBadRequest());
        perform(post("/api/v1/notices").header("Idempotency-Key", "owner"), s.owner(),
                        notice("CIRCULAR", "ALL_RESIDENTS", "Mine", "Body"))
                .andExpect(status().isForbidden());
    }

    private Society society() {
        UUID tenant = fixtures.society();
        return new Society(tenant,
                fixtures.member(tenant, "OWNER", "SECRETARY"),
                fixtures.member(tenant, "OWNER", "TREASURER"),
                fixtures.member(tenant, "OWNER"),
                fixtures.member(tenant, "TENANT"),
                fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD"));
    }

    private UUID published(Society s, String audience, String title, String body) throws Exception {
        UUID id = UUID.fromString(json(perform(post("/api/v1/notices").header("Idempotency-Key", UUID.randomUUID().toString()),
                        s.treasurer(), notice("CIRCULAR", audience, title, body))
                .andExpect(status().isCreated())).get("id").asString());
        perform(post("/api/v1/notices/{id}/publish", id).header("Idempotency-Key", UUID.randomUUID().toString()),
                        s.secretary(), Map.of("expectedVersion", 0))
                .andExpect(status().isOk());
        return id;
    }

    private static Map<String, Object> notice(String kind, String audience, String title, String body) {
        Map<String, Object> notice = new HashMap<>();
        notice.put("kind", kind);
        notice.put("audience", audience);
        notice.put("title", title);
        notice.put("bodyMarkdown", body);
        return notice;
    }

    private JsonNode json(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member, Object body) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }
}
