package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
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
import tools.jackson.databind.json.JsonMapper;

/** SOC-164 resident and committee tickets: the open items a committee hands over. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class TicketIT {

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    TicketIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    @Test
    void residentsRaiseTicketsAndOnlyTheReporterAndCommitteeReadThem() throws Exception {
        Society society = society();
        UUID ticket = raise(society.owner(), "Water leak in B-204 ceiling");
        raise(society.guard(), "Gate 2 boom barrier stuck");

        perform(get("/api/v1/tickets/{id}", ticket), society.owner())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").value("Seepage after rain"))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.history[0].action").value("RAISED"));
        perform(get("/api/v1/tickets/{id}", ticket), society.otherOwner())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-HELPDESK"));
        perform(get("/api/v1/tickets/{id}", ticket), society.committeeMember()).andExpect(status().isOk());
        perform(get("/api/v1/tickets/{id}", ticket), society.auditor()).andExpect(status().isOk());
        perform(get("/api/v1/tickets/mine"), society.owner())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].description").isEmpty());
        perform(get("/api/v1/tickets"), society.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
        perform(get("/api/v1/tickets"), society.owner()).andExpect(status().isForbidden());
        perform(post("/api/v1/tickets"), society.owner(), Map.of("title", " ", "description", "x", "category", "OTHER"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        perform(get("/api/v1/tickets?size=0"), society.secretary()).andExpect(status().isBadRequest());
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'helpdesk.ticket.raised'")).isEqualTo(2);
        assertThat(fixtures.count(society.tenant(), "outbox",
                        "event_type = 'helpdesk.ticket.raised' and payload::text like '%leak%'"))
                .isZero();
    }

    @Test
    void committeeAssignsAndMovesTicketsThroughTheirWorkflow() throws Exception {
        Society society = society();
        UUID ticket = raise(society.owner(), "Lift A noisy");

        perform(put("/api/v1/tickets/{id}/assignee", ticket), society.secretary(),
                        Map.of("assigneeMembershipId", society.otherOwner().membershipId().toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Tickets can only be assigned to a current committee member"));
        perform(put("/api/v1/tickets/{id}/assignee", ticket), society.secretary(),
                        Map.of("assigneeMembershipId", society.committeeMember().membershipId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assigneeMembershipId").value(society.committeeMember().membershipId().toString()));
        perform(put("/api/v1/tickets/{id}/status", ticket), society.owner(), Map.of("status", "CLOSED"))
                .andExpect(status().isForbidden());

        for (String next : new String[] {"IN_PROGRESS", "RESOLVED", "IN_PROGRESS", "RESOLVED", "CLOSED"}) {
            perform(put("/api/v1/tickets/{id}/status", ticket), society.committeeMember(),
                            Map.of("status", next, "note", "Moved to " + next))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value(next));
        }
        perform(put("/api/v1/tickets/{id}/status", ticket), society.committeeMember(), Map.of("status", "OPEN"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("A CLOSED ticket cannot move to OPEN"));
        perform(put("/api/v1/tickets/{id}/assignee", ticket), society.secretary(),
                        Map.of("assigneeMembershipId", society.secretary().membershipId().toString()))
                .andExpect(status().isConflict());
        perform(get("/api/v1/tickets/{id}", ticket), society.owner())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.history.length()").value(7))
                .andExpect(jsonPath("$.closedAt").isNotEmpty())
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty());
        perform(get("/api/v1/tickets?status=CLOSED"), society.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        perform(get("/api/v1/tickets"), society.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        assertThat(fixtures.count(society.tenant(), "outbox", "event_type = 'helpdesk.ticket.status-changed'"))
                .isEqualTo(5);
        assertThatThrownBy(() -> fixtures.inTenant(society.tenant(), () -> jdbcTemplate.update(
                        "update ticket_event set note = 'rewritten' where ticket_id = ?", ticket)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
    }

    /** Mandatory tenancy test for ticket and ticket_event (read and write, fail-closed). */
    @Test
    void ticketTablesIsolateSocietiesAndFailClosed() throws Exception {
        Society societyA = society();
        Society societyB = society();
        raise(societyA.owner(), "A's ticket");
        UUID ticketB = raise(societyB.owner(), "B's ticket");

        for (String table : new String[] {"ticket", "ticket_event"}) {
            assertThat(fixtures.count(societyA.tenant(), table, "true")).as(table).isEqualTo(1);
            assertThat(fixtures.count(societyA.tenant(), table, "tenant_id = ?", societyB.tenant())).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table).isZero();
            assertThat(fixtures.count("not-a-uuid", table, "true")).as(table).isZero();
        }
        assertThat(fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update ticket set status = 'CLOSED', closed_at = now() where id = ?", ticketB)))
                .isZero();
        assertThatThrownBy(() -> fixtures.inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "insert into ticket_event(tenant_id, ticket_id, action, actor_membership_id, to_status, acted_at) "
                                + "values (?, ?, 'STATUS_CHANGED', ?, 'CLOSED', now())",
                        societyB.tenant(), ticketB, societyA.secretary().membershipId())))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("42501");
        perform(get("/api/v1/tickets/{id}", ticketB), societyA.secretary()).andExpect(status().isNotFound());
        perform(put("/api/v1/tickets/{id}/status", ticketB), societyA.secretary(), Map.of("status", "CLOSED"))
                .andExpect(status().isNotFound());
        assertThat(fixtures.count(societyB.tenant(), "ticket", "id = ? and status = 'OPEN'", ticketB)).isEqualTo(1);
    }

    private Society society() {
        UUID tenant = fixtures.society();
        return new Society(
                tenant,
                fixtures.member(tenant, "OWNER", "SECRETARY"),
                fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER"),
                fixtures.member(tenant, "OWNER"),
                fixtures.member(tenant, "TENANT"),
                fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD"),
                fixtures.member(tenant, "AUDITOR"));
    }

    private UUID raise(Member reporter, String title) throws Exception {
        String body = perform(post("/api/v1/tickets"), reporter, Map.of(
                        "title", title, "description", "Seepage after rain", "category", "MAINTENANCE",
                        "locationLabel", "Block B lobby"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return UUID.fromString(fixtures.read(body).get("id").asString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member, Object body) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    private record Society(
            UUID tenant, Member secretary, Member committeeMember, Member owner, Member otherOwner, Member guard,
            Member auditor) {}
}
