package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.governance.internal.CommitteeDelegationService;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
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

/** SOC-169: committee post titles, dated leave cover that grants a role, and a member-readable roster. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CommitteeDelegationIT {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Kolkata"));

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final CommitteeDelegationService delegations;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    CommitteeDelegationIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            CommitteeDelegationService delegations) {
        this.mockMvc = mockMvc;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.delegations = delegations;
        this.jdbcTemplate = jdbcTemplate;
    }

    private record Committee(UUID tenant, Member secretary, Member treasurer, Member member, Member owner, Member guard) {}

    @Test
    void seatsCarryPostTitlesAndEveryMemberReadsTheRoster() throws Exception {
        Committee c = committee();

        perform(get("/api/v1/committee"), c.owner())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seats.length()").value(3))
                .andExpect(jsonPath("$.seats[?(@.membershipId=='" + c.secretary().membershipId() + "')].postTitle")
                        .value("Honorary Secretary"))
                .andExpect(jsonPath("$.seats[?(@.membershipId=='" + c.member().membershipId() + "')].postTitle")
                        .value("Chairman"))
                .andExpect(jsonPath("$.seats[?(@.membershipId=='" + c.member().membershipId() + "')].role")
                        .value("COMMITTEE_MEMBER"))
                .andExpect(jsonPath("$.coverToday").isEmpty());
        perform(get("/api/v1/committee-terms"), c.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].seats[?(@.role=='TREASURER')].postTitle").value("Treasurer"));
        perform(get("/api/v1/committee"), c.guard()).andExpect(status().isForbidden());

        // A society with no committee recorded gets an empty roster.
        UUID bare = fixtures.society();
        perform(get("/api/v1/committee"), fixtures.member(bare, "OWNER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.termId").doesNotExist())
                .andExpect(jsonPath("$.seats").isEmpty());
    }

    @Test
    void leaveCoverGivesTheRoleForItsDatesOnlyAndIsAudited() throws Exception {
        Committee c = committee();
        LocalDate lastDay = TODAY.plusDays(7);
        String id = fixtures.read(delegate(c, "leave-1", cover(c.treasurer(), c.owner(), "TREASURER", TODAY, lastDay))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.status").value("ACTIVE"))
                        .andExpect(jsonPath("$.reason").value("Treasurer travelling"))
                        .andReturn().getResponse().getContentAsString())
                .get("id").asString();

        // The cover holds the role at once, with a new authorization version so old tokens stop working.
        assertThat(fixtures.rolesOf(c.owner())).containsExactlyInAnyOrder("OWNER", "TREASURER");
        perform(get("/api/v1/committee/delegations"), fixtures.asOf(c.owner(), 1, "OWNER", "TREASURER"))
                .andExpect(status().is4xxClientError());
        perform(get("/api/v1/committee"), c.member())
                .andExpect(jsonPath("$.coverToday.length()").value(1))
                .andExpect(jsonPath("$.coverToday[0].delegateMembershipId").value(c.owner().membershipId().toString()))
                .andExpect(jsonPath("$.coverToday[0].role").value("TREASURER"))
                .andExpect(jsonPath("$.coverToday[0].reason").doesNotExist());
        // The treasurer on leave keeps their own seat and access.
        assertThat(fixtures.rolesOf(c.treasurer())).contains("TREASURER");
        // A replayed request returns the same cover and records nothing more.
        delegate(c, "leave-1", cover(c.treasurer(), c.owner(), "TREASURER", TODAY, lastDay))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(id));
        assertThat(audit(c, "COMMITTEE_DELEGATION_GRANTED")).isEqualTo(1);

        delegations.reconcile(c.tenant(), lastDay);
        assertThat(fixtures.rolesOf(c.owner())).as("on the last day").contains("TREASURER");
        delegations.reconcile(c.tenant(), lastDay.plusDays(1));
        delegations.reconcile(c.tenant(), lastDay.plusDays(2));
        assertThat(fixtures.rolesOf(c.owner())).as("after the last day").containsExactly("OWNER");
        assertThat(fixtures.rolesOf(c.treasurer())).contains("TREASURER");
        perform(get("/api/v1/committee/delegations/{id}", UUID.fromString(id)), c.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void revokedCoverEndsAtOnceAndScheduledCoverStartsOnItsDate() throws Exception {
        Committee c = committee();
        String running = id(delegate(c, "running", cover(c.secretary(), c.owner(), "SECRETARY", TODAY, TODAY.plusDays(3)))
                .andExpect(status().isCreated()));
        assertThat(fixtures.rolesOf(c.owner())).contains("SECRETARY");
        perform(post("/api/v1/committee/delegations/{id}/revoke", UUID.fromString(running)), c.secretary())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));
        assertThat(fixtures.rolesOf(c.owner())).containsExactly("OWNER");
        perform(post("/api/v1/committee/delegations/{id}/revoke", UUID.fromString(running)), c.secretary())
                .andExpect(status().isOk());
        assertThat(audit(c, "COMMITTEE_DELEGATION_REVOKED")).isEqualTo(1);

        LocalDate later = TODAY.plusDays(10);
        delegate(c, "scheduled", cover(c.treasurer(), c.owner(), "TREASURER", later, later.plusDays(2)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SCHEDULED"));
        assertThat(fixtures.rolesOf(c.owner())).containsExactly("OWNER");
        delegations.reconcile(c.tenant(), later.minusDays(1));
        assertThat(fixtures.rolesOf(c.owner())).containsExactly("OWNER");
        delegations.reconcile(c.tenant(), later);
        assertThat(fixtures.rolesOf(c.owner())).containsExactlyInAnyOrder("OWNER", "TREASURER");
    }

    /**
     * Review of #71: a delegate suspended after their cover was approved gets nothing when it starts,
     * and does not stop another member's expired cover from being taken away in the same run.
     */
    @Test
    void aSuspendedDelegateDoesNotHoldUpOtherCover() throws Exception {
        Committee c = committee();
        Member secondOwner = fixtures.member(c.tenant(), "OWNER");
        delegate(c, "ending", cover(c.treasurer(), c.owner(), "TREASURER", TODAY, TODAY)).andExpect(status().isCreated());
        assertThat(fixtures.rolesOf(c.owner())).containsExactlyInAnyOrder("OWNER", "TREASURER");
        String starting = id(delegate(c, "starting",
                        cover(c.secretary(), secondOwner, "SECRETARY", TODAY.plusDays(1), TODAY.plusDays(3)))
                .andExpect(status().isCreated()));
        setStatus(secondOwner, "SUSPENDED");

        delegations.reconcile(c.tenant(), TODAY.plusDays(1));
        assertThat(fixtures.rolesOf(c.owner())).as("the expired cover is taken away").containsExactly("OWNER");
        assertThat(fixtures.rolesOf(secondOwner)).as("the suspended delegate gets nothing").containsExactly("OWNER");
        assertThat(fixtures.count(c.tenant(), "committee_delegation",
                        "id = ? AND applied_at IS NULL AND lifted_at IS NULL", UUID.fromString(starting)))
                .as("the cover stays open, unapplied, to be tried again")
                .isEqualTo(1);

        // Reinstated while the cover still runs: the next run gives the role.
        setStatus(secondOwner, "APPROVED");
        delegations.reconcile(c.tenant(), TODAY.plusDays(2));
        assertThat(fixtures.rolesOf(secondOwner)).containsExactlyInAnyOrder("OWNER", "SECRETARY");
    }

    /**
     * Review of #62: an ACCOUNTANT never also holds a committee role (SOC-51), so leave cover can't give
     * them one. It is refused when the cover is recorded, and a member who became an accountant before
     * a scheduled cover starts gets nothing when it does.
     */
    @Test
    void anAccountantCannotCoverACommitteeSeat() throws Exception {
        Committee c = committee();
        Member accountant = fixtures.member(c.tenant(), "OWNER", "ACCOUNTANT");
        delegate(c, "accountant", cover(c.treasurer(), accountant, "TREASURER", TODAY, TODAY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail")
                        .value("An ACCOUNTANT cannot cover a committee seat; change their roles first (SOC-51)"));
        assertThat(fixtures.rolesOf(accountant)).containsExactlyInAnyOrder("OWNER", "ACCOUNTANT");
        assertThat(fixtures.count(c.tenant(), "committee_delegation", "delegate_membership_id = ?",
                        accountant.membershipId()))
                .isZero();

        LocalDate later = TODAY.plusDays(3);
        String scheduled = id(delegate(c, "later-accountant", cover(c.treasurer(), c.owner(), "TREASURER", later, later))
                .andExpect(status().isCreated()));
        fixtures.inTenant(c.tenant(), () -> jdbcTemplate.update(
                "UPDATE society_membership SET roles = '[\"OWNER\", \"ACCOUNTANT\"]'::jsonb WHERE id = ?",
                c.owner().membershipId()));
        delegations.reconcile(c.tenant(), later);
        assertThat(fixtures.rolesOf(c.owner())).containsExactlyInAnyOrder("OWNER", "ACCOUNTANT");
        assertThat(fixtures.count(c.tenant(), "committee_delegation",
                        "id = ? AND applied_at IS NULL", UUID.fromString(scheduled)))
                .isEqualTo(1);
    }

    private void setStatus(Member member, String status) {
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update(
                "UPDATE society_membership SET status = ? WHERE id = ?", status, member.membershipId()));
    }

    @Test
    void overlappingCoverKeepsTheRoleUntilTheLastOneEnds() throws Exception {
        Committee c = committee();
        // The committee member keeps their own COMMITTEE_MEMBER seat throughout.
        Member secondMember = c.member();
        Map<String, Object> body = cover(c.treasurer(), secondMember, "TREASURER", TODAY, TODAY);
        delegate(c, "stacked", body).andExpect(status().isCreated());
        assertThat(fixtures.rolesOf(secondMember)).containsExactlyInAnyOrder("OWNER", "COMMITTEE_MEMBER", "TREASURER");

        // Two overlapping covers of one role: the role stays until the second ends.
        delegate(c, "overlap", cover(c.treasurer(), secondMember, "TREASURER", TODAY, TODAY.plusDays(5)))
                .andExpect(status().isCreated());
        delegations.reconcile(c.tenant(), TODAY.plusDays(1));
        assertThat(fixtures.rolesOf(secondMember)).contains("TREASURER");
        delegations.reconcile(c.tenant(), TODAY.plusDays(6));
        assertThat(fixtures.rolesOf(secondMember)).containsExactlyInAnyOrder("OWNER", "COMMITTEE_MEMBER");
    }

    @Test
    void onlyTheSecretaryRecordsValidCoverInTheirOwnSociety() throws Exception {
        Committee c = committee();
        perform(post("/api/v1/committee/delegations").header("Idempotency-Key", "by-treasurer"), c.treasurer(),
                        cover(c.secretary(), c.owner(), "SECRETARY", TODAY, TODAY))
                .andExpect(status().isForbidden());
        delegate(c, "not-their-seat", cover(c.treasurer(), c.owner(), "SECRETARY", TODAY, TODAY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The member on leave does not hold that seat in the sitting committee"));
        delegate(c, "past", cover(c.treasurer(), c.owner(), "TREASURER", TODAY.minusDays(1), TODAY))
                .andExpect(status().isBadRequest());
        delegate(c, "backwards", cover(c.treasurer(), c.owner(), "TREASURER", TODAY.plusDays(2), TODAY.plusDays(1)))
                .andExpect(status().isBadRequest());
        delegate(c, "self", cover(c.treasurer(), c.treasurer(), "TREASURER", TODAY, TODAY))
                .andExpect(status().isBadRequest());
        delegate(c, "guard", cover(c.treasurer(), c.guard(), "TREASURER", TODAY, TODAY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The cover must be an approved resident member of this society"));
        Map<String, Object> noReason = cover(c.treasurer(), c.owner(), "TREASURER", TODAY, TODAY);
        noReason.put("reason", " ");
        delegate(c, "no-reason", noReason).andExpect(status().isBadRequest());
        assertThat(fixtures.rolesOf(c.owner())).containsExactly("OWNER");

        String id = id(delegate(c, "isolated", cover(c.treasurer(), c.owner(), "TREASURER", TODAY.plusDays(1), TODAY.plusDays(1)))
                .andExpect(status().isCreated()));
        Committee other = committee();
        perform(get("/api/v1/committee/delegations/{id}", UUID.fromString(id)), other.secretary())
                .andExpect(status().isNotFound());
        perform(post("/api/v1/committee/delegations/{id}/revoke", UUID.fromString(id)), other.secretary())
                .andExpect(status().isNotFound());
        assertThat(fixtures.count(c.tenant(), "committee_delegation", "revoked_at IS NOT NULL")).isZero();
    }

    private Committee committee() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Member member = fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER");
        Member owner = fixtures.member(tenant, "OWNER");
        Member guard = fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD");
        perform(post("/api/v1/committee-terms"), secretary, Map.of(
                        "startsOn", "2025-04-01",
                        "seats", List.of(
                                seat(secretary, "SECRETARY", "Honorary Secretary"),
                                seat(treasurer, "TREASURER", "Treasurer"),
                                seat(member, "COMMITTEE_MEMBER", "Chairman"))))
                .andExpect(status().isCreated());
        return new Committee(tenant, secretary, treasurer, member, owner, guard);
    }

    private static Map<String, String> seat(Member member, String role, String postTitle) {
        return Map.of("membershipId", member.membershipId().toString(), "role", role, "postTitle", postTitle);
    }

    private static Map<String, Object> cover(Member onLeave, Member cover, String role, LocalDate from, LocalDate to) {
        Map<String, Object> body = new HashMap<>();
        body.put("delegatorMembershipId", onLeave.membershipId().toString());
        body.put("delegateMembershipId", cover.membershipId().toString());
        body.put("role", role);
        body.put("startsOn", from.toString());
        body.put("endsOn", to.toString());
        body.put("reason", "Treasurer travelling");
        return body;
    }

    private ResultActions delegate(Committee c, String key, Map<String, Object> body) throws Exception {
        return perform(post("/api/v1/committee/delegations").header("Idempotency-Key", key), c.secretary(), body);
    }

    private int audit(Committee c, String action) {
        return fixtures.count(c.tenant(), "audit_log", "action = ?", action);
    }

    private String id(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString()).get("id").asString();
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request,
            org.springframework.test.web.servlet.request.RequestPostProcessor token) throws Exception {
        return mockMvc.perform(request.with(token));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member, Object body) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }
}
