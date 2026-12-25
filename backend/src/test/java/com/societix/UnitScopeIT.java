package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.authorization.UnitAccessPolicy;
import com.societix.platform.authorization.UnitPurpose;
import com.societix.platform.authorization.UnitRelationshipKind;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

/** SOC-19: what each member may do with a unit comes from their own dated ownership and residence. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class UnitScopeIT {

    private static final LocalDate MID_2026 = LocalDate.of(2026, 6, 1);

    @Autowired
    private UnitAccessPolicy policy;

    @Autowired
    private SocietyOnboardingService onboarding;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private com.societix.platform.identity.internal.UnitAdministrationService unitAdministration;

    @Autowired
    private org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    private com.societix.platform.identity.domain.TenantSql tenantSql;

    @Autowired
    private com.societix.platform.jobs.BusinessCalendar calendar;

    private UnitScopeFixture fixture;

    @BeforeEach
    void society() {
        fixture = new UnitScopeFixture(onboarding, jdbc, transactionManager);
    }

    @Test
    void eachRelationshipGetsItsPurposes() {
        assertThat(purposes(fixture.owner, MID_2026)).isEqualTo(EnumSet.allOf(UnitPurpose.class));
        assertThat(purposes(fixture.coOwner, MID_2026)).as("an owner who lives elsewhere")
                .containsExactlyInAnyOrder(UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET, UnitPurpose.VOTE);
        assertThat(purposes(fixture.tenant, MID_2026)).as("a tenant never sees the owner's dues or votes")
                .containsExactlyInAnyOrder(UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK,
                        UnitPurpose.MANAGE_VEHICLES);
        assertThat(purposes(fixture.exTenant, MID_2026)).as("after the move-out date").isEmpty();
        assertThat(purposes(fixture.exTenant, LocalDate.of(2025, 6, 1))).as("while they lived there")
                .containsExactlyInAnyOrder(UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK,
                        UnitPurpose.MANAGE_VEHICLES);
        assertThat(purposes(fixture.exTenant, UnitScopeFixture.EX_TENANT_LEFT)).as("on the move-out date").isEmpty();
        assertThat(purposes(fixture.unrelated, MID_2026)).as("a resident of the next flat").isEmpty();
        assertThat(purposes(fixture.guard, MID_2026)).isEmpty();
        assertThat(policy.access(fixture.society, fixture.owner.membershipId(), fixture.unit, MID_2026).orElseThrow()
                        .relationships())
                .containsExactlyInAnyOrder(UnitRelationshipKind.OWNER, UnitRelationshipKind.OWNER_RESIDENT);
    }

    @Test
    void ownershipInferredFromOldRecordsGivesNoVoteUntilTheSecretaryConfirmsIt() {
        // The co-owner's row as V27 back-fills it from an owner's stay.
        inTenant(() -> {
            jdbc.update("UPDATE unit_ownership SET ends_on = starts_on WHERE unit_id = ? AND membership_id = ?",
                    fixture.unit, fixture.coOwner.membershipId());
            return jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, "
                            + "starts_on, origin) VALUES (gen_random_uuid(), ?, ?, ?, 4000, DATE '2026-01-01', 'LEGACY_RESIDENCE')",
                    fixture.society, fixture.unit, fixture.coOwner.membershipId());
        });

        assertThat(purposes(fixture.coOwner, MID_2026)).as("unverified: dues, payment and tickets, no vote")
                .containsExactlyInAnyOrder(UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET);
        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE, MID_2026))
                .isFalse();
        assertThat(policy.access(fixture.society, fixture.coOwner.membershipId(), fixture.unit, MID_2026).orElseThrow()
                        .relationships())
                .containsExactly(UnitRelationshipKind.UNVERIFIED_OWNER);

        unitAdministration.confirmOwnership(fixture.society, fixture.unit, fixture.coOwner.membershipId(), "secretary");
        LocalDate confirmedOn = policy.today(fixture.society);

        assertThat(purposes(fixture.coOwner, confirmedOn)).as("from the day it is confirmed")
                .containsExactlyInAnyOrder(UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET, UnitPurpose.VOTE);
        // Confirmation does not reach back: on any earlier date, such as a frozen voter roll's record
        // date, the ownership was still unverified.
        assertThat(purposes(fixture.coOwner, confirmedOn.minusDays(1))).as("the day before it is confirmed")
                .containsExactlyInAnyOrder(UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET);
        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE, MID_2026))
                .isFalse();
    }

    @Test
    void ownershipAccessStartsAndEndsOnItsEffectiveDates() {
        // A scheduled hand-over: the co-owner's 40% passes to the neighbour on 1 September 2026.
        LocalDate handOver = LocalDate.of(2026, 9, 1);
        inTenant(() -> {
            jdbc.update("UPDATE unit_ownership SET ends_on = ? WHERE unit_id = ? AND membership_id = ?",
                    handOver, fixture.unit, fixture.coOwner.membershipId());
            jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on) "
                            + "VALUES (gen_random_uuid(), ?, ?, ?, 4000, ?)",
                    fixture.society, fixture.unit, fixture.unrelated.membershipId(), handOver);
            return null;
        });
        Set<UnitPurpose> ownerOnly = EnumSet.of(UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET, UnitPurpose.VOTE);

        LocalDate dayBefore = handOver.minusDays(1);
        assertThat(purposes(fixture.coOwner, dayBefore)).as("the outgoing owner, the day before").isEqualTo(ownerOnly);
        assertThat(purposes(fixture.unrelated, dayBefore)).as("the incoming owner, the day before").isEmpty();
        assertThat(policy.allows(fixture.society, fixture.unrelated.membershipId(), fixture.unit, UnitPurpose.VOTE, dayBefore))
                .isFalse();

        assertThat(purposes(fixture.coOwner, handOver)).as("the outgoing owner, from the date").isEmpty();
        assertThat(purposes(fixture.unrelated, handOver)).as("the incoming owner, from the date").isEqualTo(ownerOnly);
        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE, handOver))
                .isFalse();
        // The neighbour's own flat is untouched.
        assertThat(policy.access(fixture.society, fixture.unrelated.membershipId(), fixture.otherUnit, handOver)).isPresent();
    }

    /**
     * The default "today" is the society's own date (SOC-23), not Asia/Kolkata's. At 20:00 UTC on
     * 31 August 2026 it is still the 31st in London but already 1 September in Kolkata, so a London
     * society's hand-over on 1 September has not happened yet.
     */
    @Test
    void theDefaultDateIsTheSocietysOwnLocalDateAtAnEffectiveDateBoundary() {
        LocalDate handOver = LocalDate.of(2026, 9, 1);
        inTenant(() -> {
            jdbc.update("UPDATE society SET timezone = 'Europe/London' WHERE id = ?", fixture.society);
            jdbc.update("UPDATE unit_ownership SET ends_on = ? WHERE unit_id = ? AND membership_id = ?",
                    handOver, fixture.unit, fixture.coOwner.membershipId());
            return jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, "
                            + "starts_on) VALUES (gen_random_uuid(), ?, ?, ?, 4000, ?)",
                    fixture.society, fixture.unit, fixture.unrelated.membershipId(), handOver);
        });
        Instant londonEvening = Instant.parse("2026-08-31T20:00:00Z");
        assertThat(LocalDate.ofInstant(londonEvening, ZoneId.of("Asia/Kolkata"))).as("Kolkata's date").isEqualTo(handOver);

        UnitAccessPolicy evening = policyAt(londonEvening);
        assertThat(inTransaction(() -> evening.today(fixture.society))).isEqualTo(handOver.minusDays(1));
        assertThat(inTransaction(() -> evening.require(
                        fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE)).unitLabel())
                .as("the outgoing owner still votes on the evening of the 31st in London")
                .isEqualTo("A-1204");
        assertThatThrownBy(() -> inTransaction(() -> evening.require(
                        fixture.society, fixture.unrelated.membershipId(), fixture.unit, UnitPurpose.VIEW_DUES)))
                .as("the incoming owner has nothing yet")
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode().value()).isEqualTo(404));

        // 23:30 UTC is 00:30 on 1 September in London: the hand-over has happened.
        UnitAccessPolicy afterMidnight = policyAt(Instant.parse("2026-08-31T23:30:00Z"));
        assertThat(inTransaction(() -> afterMidnight.access(
                        fixture.society, fixture.coOwner.membershipId(), fixture.unit)))
                .isEmpty();
        assertThat(inTransaction(() -> afterMidnight.require(
                        fixture.society, fixture.unrelated.membershipId(), fixture.unit, UnitPurpose.VOTE)).unitLabel())
                .isEqualTo("A-1204");
    }

    /** A confirmation counts from its date in the society's time zone, not Kolkata's. */
    @Test
    void aConfirmationCountsFromItsDateInTheSocietysTimeZone() {
        inTenant(() -> {
            jdbc.update("UPDATE society SET timezone = 'Europe/London' WHERE id = ?", fixture.society);
            jdbc.update("UPDATE unit_ownership SET ends_on = starts_on WHERE unit_id = ? AND membership_id = ?",
                    fixture.unit, fixture.coOwner.membershipId());
            // Confirmed at 21:00 on 31 August in London, which is 01:30 on 1 September in Kolkata.
            return jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, "
                            + "starts_on, origin, confirmed_at, confirmed_by) VALUES (gen_random_uuid(), ?, ?, ?, 4000, "
                            + "DATE '2026-01-01', 'LEGACY_RESIDENCE', TIMESTAMPTZ '2026-08-31 20:00:00+00', 'secretary')",
                    fixture.society, fixture.unit, fixture.coOwner.membershipId());
        });

        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE,
                        LocalDate.of(2026, 8, 31)))
                .as("confirmed on the 31st, London time")
                .isTrue();
        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE,
                        LocalDate.of(2026, 8, 30)))
                .isFalse();
    }

    /** A policy on a fixed clock. Built by hand it has no transaction proxy, so calls run in {@link #inTransaction}. */
    private UnitAccessPolicy policyAt(Instant instant) {
        return new UnitAccessPolicy(namedJdbc, tenantSql, calendar, Clock.fixed(instant, ZoneOffset.UTC));
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(status -> work.get());
    }

    private void inTenant(java.util.function.Supplier<Object> work) {
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, fixture.society.toString());
            work.get();
        });
    }

    /** Called directly on the injected bean with no surrounding transaction, as another module would. */
    @Test
    void allowsWorksOutsideAnExistingTransaction() {
        assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                .isFalse();
        assertThat(policy.allows(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE, MID_2026))
                .isTrue();
        assertThat(policy.allows(fixture.society, fixture.tenant.membershipId(), fixture.unit, UnitPurpose.VOTE, MID_2026))
                .isFalse();
        assertThat(policy.allows(fixture.society, fixture.tenant.membershipId(), fixture.unit, UnitPurpose.BOOK, MID_2026))
                .isTrue();
        assertThat(policy.allows(fixture.society, fixture.unrelated.membershipId(), fixture.unit, UnitPurpose.BOOK, MID_2026))
                .isFalse();
    }

    @Test
    void aUnitTheMemberCannotUseIsNotFoundNotForbidden() {
        assertThatThrownBy(() -> policy.require(
                        fixture.society, fixture.tenant.membershipId(), fixture.unit, UnitPurpose.VIEW_DUES))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode().value()).isEqualTo(404));
        assertThatThrownBy(() -> policy.require(
                        fixture.society, fixture.unrelated.membershipId(), fixture.unit, UnitPurpose.RAISE_TICKET))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode().value()).isEqualTo(404));
        assertThat(policy.require(fixture.society, fixture.coOwner.membershipId(), fixture.unit, UnitPurpose.VOTE)
                        .unitLabel())
                .isEqualTo("A-1204");
    }

    @Test
    void meUnitsShowsOnlyTheCallersOwnUnits() throws Exception {
        mockMvc.perform(get("/api/v1/me/units").with(fixture.owner.token(fixture.society)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].unitLabel").value("A-1204"));
        mockMvc.perform(get("/api/v1/me/units/{unitId}", fixture.unit).with(fixture.tenant.token(fixture.society)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.relationships[0]").value("TENANT"));
        mockMvc.perform(get("/api/v1/me/units/{unitId}", fixture.unit).with(fixture.unrelated.token(fixture.society)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));
        mockMvc.perform(get("/api/v1/me/units/{unitId}", fixture.unit).with(fixture.exTenant.token(fixture.society)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/me/units/{unitId}", fixture.unit).with(fixture.guard.token(fixture.society)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/me/units").with(fixture.guard.token(fixture.society)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void anotherSocietysUnitIsNotFound() throws Exception {
        UnitScopeFixture other = new UnitScopeFixture(onboarding, jdbc, transactionManager);

        mockMvc.perform(get("/api/v1/me/units/{unitId}", other.unit).with(fixture.owner.token(fixture.society)))
                .andExpect(status().isNotFound());
        assertThat(policy.access(fixture.society, fixture.owner.membershipId(), other.unit, MID_2026)).isEmpty();
        assertThat(policy.access(other.society, fixture.owner.membershipId(), other.unit, MID_2026)).isEmpty();
    }

    private Set<UnitPurpose> purposes(UnitScopeFixture.Member member, LocalDate on) {
        return policy.access(fixture.society, member.membershipId(), fixture.unit, on)
                .map(access -> access.purposes())
                .orElse(Set.of());
    }
}
