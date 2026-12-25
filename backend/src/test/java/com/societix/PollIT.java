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
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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

/** SOC-167 acceptance tests: non-binding polls. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PollIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;

    /** AC 1, 2 and 3: create, respond once per member, read live results; every poll says non-binding. */
    @Test
    void membersRespondOnceAndSeeLiveResults() throws Exception {
        Society s = society();
        Person secretary = s.member();
        Person first = s.member();
        Person second = s.member();
        create(s, s.member(), "OWNER", "MEMBERS", "MEMBER", "LIVE", "own").andExpect(status().isForbidden());
        UUID poll = id(create(s, secretary, "SECRETARY", "MEMBERS", "MEMBER", "LIVE", "p1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.tenantsIncluded").value(true))
                .andExpect(jsonPath("$.label").value("non-binding"))
                .andExpect(jsonPath("$.binding").value(false))
                .andExpect(jsonPath("$.acceptingResponses").value(true)));

        respond(s, first, poll, 0, null, "r1").andExpect(status().isCreated())
                .andExpect(jsonPath("$.label").value("non-binding"));
        respond(s, first, poll, 1, null, "r1-again").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        respond(s, second, poll, 3, null, "r2-bad").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-POLL"));
        respond(s, second, poll, 0, null, "r2").andExpect(status().isCreated());
        Person outsider = new Person(UUID.randomUUID(), null);
        respond(s, outsider, poll, 1, null, "r3").andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/polls/" + poll + "/results").with(actor(s.id, first, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("non-binding"))
                .andExpect(jsonPath("$.binding").value(false))
                .andExpect(jsonPath("$.tenantsIncluded").value(true))
                .andExpect(jsonPath("$.options[0].responses").value(2))
                .andExpect(jsonPath("$.options[1].responses").value(0))
                .andExpect(jsonPath("$.totalResponses").value(2));
        mvc.perform(get("/api/v1/polls").with(actor(s.id, first, "TENANT")))
                .andExpect(jsonPath("$.items[0].label").value("non-binding"));
    }

    /** AC 2 and 4: one response per unit, from the unit's owners only, when the audience is owners. */
    @Test
    void aUnitPollTakesOneResponsePerUnitFromItsOwners() throws Exception {
        Society s = society();
        UUID flat = s.unit();
        Person owner = s.member();
        Person coOwner = s.member();
        Person tenant = s.member();
        s.own(owner, flat, 5_000);
        s.own(coOwner, flat, 5_000);
        s.live(tenant, flat, "TENANT");
        UUID poll = id(create(s, s.member(), "COMMITTEE_MEMBER", "OWNERS", "UNIT", "LIVE", "unit")
                .andExpect(jsonPath("$.tenantsIncluded").value(false)));

        respond(s, owner, poll, 1, null, "no-unit").andExpect(status().isBadRequest());
        respond(s, tenant, poll, 1, flat, "tenant").andExpect(status().isForbidden());
        respond(s, owner, poll, 1, flat, "owner").andExpect(status().isCreated());
        respond(s, coOwner, poll, 0, flat, "co-owner").andExpect(status().isConflict());
        assertThat(inSociety(s.id, () -> jdbc.queryForObject(
                "select respondent_key from poll_response where poll_id = ?", String.class, poll)))
                .isEqualTo("UNIT:" + flat);
    }

    /** Review of #77: a poll scheduled to open later can be closed early; its schedule is kept. */
    @Test
    void aPollScheduledForLaterCanBeClosedBeforeItOpens() throws Exception {
        Society s = society();
        Person secretary = s.member();
        Instant opensAt = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant closesAt = opensAt.plus(5, ChronoUnit.DAYS);
        String body = "{\"question\":\"Should we repaint the lobby in March?\",\"options\":[\"Yes\",\"No\"],"
                + "\"audience\":\"MEMBERS\",\"oneResponsePer\":\"MEMBER\",\"opensAt\":\"" + opensAt
                + "\",\"closesAt\":\"" + closesAt + "\",\"resultsVisibility\":\"LIVE\"}";
        UUID poll = id(mvc.perform(post("/api/v1/polls").with(actor(s.id, secretary, "SECRETARY"))
                        .header("Idempotency-Key", "scheduled").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()));
        long version = inSociety(s.id, () -> jdbc.queryForObject("select version from poll where id = ?", Long.class, poll));

        mvc.perform(post("/api/v1/polls/" + poll + "/close").with(actor(s.id, secretary, "SECRETARY"))
                        .header("Idempotency-Key", "close-early").header("If-Match", "\"" + version + "\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.closedAt").isNotEmpty())
                .andExpect(jsonPath("$.opensAt").value(opensAt.toString()))
                .andExpect(jsonPath("$.closesAt").value(closesAt.toString()))
                .andExpect(jsonPath("$.acceptingResponses").value(false));
        respond(s, s.member(), poll, 0, null, "after-early-close").andExpect(status().isConflict());
    }

    /** AC 4: results follow LIVE, AFTER_CLOSE or COMMITTEE_ONLY; a closed poll takes no responses. */
    @Test
    void resultsFollowTheVisibilityRule() throws Exception {
        Society s = society();
        Person secretary = s.member();
        Person member = s.member();
        UUID later = id(create(s, secretary, "SECRETARY", "MEMBERS", "MEMBER", "AFTER_CLOSE", "after"));
        respond(s, member, later, 1, null, "after-r").andExpect(status().isCreated());
        mvc.perform(get("/api/v1/polls/" + later + "/results").with(actor(s.id, member, "OWNER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/polls/" + later + "/results").with(actor(s.id, secretary, "SECRETARY")))
                .andExpect(status().isForbidden());
        long version = inSociety(s.id, () -> jdbc.queryForObject("select version from poll where id = ?", Long.class, later));
        mvc.perform(post("/api/v1/polls/" + later + "/close").with(actor(s.id, secretary, "SECRETARY"))
                        .header("Idempotency-Key", "close").header("If-Match", "\"" + version + "\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.acceptingResponses").value(false));
        mvc.perform(get("/api/v1/polls/" + later + "/results").with(actor(s.id, member, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closed").value(true))
                .andExpect(jsonPath("$.options[1].responses").value(1));
        respond(s, s.member(), later, 0, null, "too-late").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-POLL"));

        UUID committeeOnly = id(create(s, secretary, "SECRETARY", "MEMBERS", "MEMBER", "COMMITTEE_ONLY", "committee"));
        mvc.perform(get("/api/v1/polls/" + committeeOnly + "/results").with(actor(s.id, member, "OWNER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/polls/" + committeeOnly + "/results").with(actor(s.id, secretary, "TREASURER")))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/polls").with(actor(s.id, secretary, "SECRETARY"))
                        .header("Idempotency-Key", "bad-rule").contentType(MediaType.APPLICATION_JSON)
                        .content(body("MEMBERS", "HOUSEHOLD", "LIVE")))
                .andExpect(status().isBadRequest());
    }

    /** AC 3: a poll can never be binding, never changes, and is never deleted, even in SQL. */
    @Test
    void aPollCanNeverBeBindingOrChange() throws Exception {
        Society s = society();
        UUID poll = id(create(s, s.member(), "SECRETARY", "MEMBERS", "MEMBER", "LIVE", "fixed"));
        assertThatThrownBy(() -> inSociety(s.id, () -> jdbc.update("update poll set binding = true where id = ?", poll)))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> inSociety(s.id, () -> jdbc.update(
                "update poll set question = 'Changed?' where id = ?", poll)))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> inSociety(s.id, () -> jdbc.update("delete from poll where id = ?", poll)))
                .isInstanceOf(Exception.class);
        assertThat(inSociety(s.id, () -> jdbc.queryForObject(
                "select count(*) from information_schema.constraint_column_usage where table_name = 'poll' "
                        + "and constraint_name not like 'poll%' and constraint_name not like '%poll_response%'",
                Integer.class))).isZero();
    }

    /** Polls stay in their society. */
    @Test
    void pollsStayInTheirSociety() throws Exception {
        Society s = society();
        UUID poll = id(create(s, s.member(), "SECRETARY", "MEMBERS", "MEMBER", "LIVE", "mine"));
        Society other = society();
        Person stranger = other.member();
        mvc.perform(get("/api/v1/polls/" + poll).with(actor(other.id, stranger, "OWNER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-POLL"));
        respond(other, stranger, poll, 0, null, "cross").andExpect(status().isNotFound());
        assertThat(inSociety(other.id, () -> jdbc.queryForObject(
                "select count(*) from poll where id = ?", Integer.class, poll))).isZero();
    }

    // ---------------------------------------------------------------------------------------------------

    private record Person(UUID identity, UUID membership) {}

    private final class Society {
        final UUID id;

        Society(UUID id) {
            this.id = id;
        }

        Person member() {
            UUID identity = UUID.randomUUID();
            UUID membership = UUID.randomUUID();
            jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                    identity, "poll-it-" + identity, new byte[] {1});
            inSociety(id, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                    + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                    membership, id, identity));
            return new Person(identity, membership);
        }

        UUID unit() {
            UUID unit = UUID.randomUUID();
            inSociety(id, () -> jdbc.update("insert into society_unit (id, tenant_id, unit_label, wing, floor_label) "
                    + "values (?, ?, ?, 'A', '1')", unit, id, "Flat " + unit));
            return unit;
        }

        void own(Person person, UUID unit, int shareBasisPoints) {
            inSociety(id, () -> jdbc.update("insert into unit_ownership (id, tenant_id, unit_id, membership_id, "
                    + "share_basis_points, starts_on) values (?, ?, ?, ?, ?, ?)", UUID.randomUUID(), id, unit,
                    person.membership(), shareBasisPoints, LocalDate.now().minusYears(1)));
        }

        void live(Person person, UUID unit, String relationship) {
            inSociety(id, () -> jdbc.update("insert into unit_occupancy (id, tenant_id, unit_id, membership_id, "
                    + "relationship) values (?, ?, ?, ?, ?)", UUID.randomUUID(), id, unit, person.membership(),
                    relationship));
        }
    }

    private Society society() {
        return new Society(onboarding.onboard(new CreateSocietyRequest(
                        "Poll Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY"))
                .getId());
    }

    private String body(String audience, String per, String visibility) {
        return "{\"question\":\"Should we repaint the lobby in March?\",\"options\":[\"Yes\",\"No\",\"Later\"],"
                + "\"audience\":\"" + audience + "\",\"oneResponsePer\":\"" + per + "\",\"closesAt\":\""
                + Instant.now().plus(7, ChronoUnit.DAYS) + "\",\"resultsVisibility\":\"" + visibility + "\"}";
    }

    private ResultActions create(Society s, Person actor, String role, String audience, String per, String visibility,
            String key) throws Exception {
        return mvc.perform(post("/api/v1/polls").with(actor(s.id, actor, role)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body(audience, per, visibility)));
    }

    private ResultActions respond(Society s, Person person, UUID poll, int option, UUID unit, String key)
            throws Exception {
        String body = "{\"option\":" + option + (unit == null ? "" : ",\"unitId\":\"" + unit + "\"") + "}";
        return mvc.perform(post("/api/v1/polls/" + poll + "/responses").with(actor(s.id, person, "OWNER"))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private UUID id(ResultActions result) throws Exception {
        JsonNode body = jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
        return UUID.fromString(body.get("id").asText());
    }

    private static RequestPostProcessor actor(UUID society, Person person, String role) {
        return jwt().jwt(token -> token
                        .subject("poll-it-" + person.identity())
                        .claim("tenantId", society.toString())
                        .claim("userId", person.identity().toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private <T> T inSociety(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
