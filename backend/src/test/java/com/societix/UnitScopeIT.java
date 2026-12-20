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
import java.time.LocalDate;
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
                .containsExactlyInAnyOrder(UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK);
        assertThat(purposes(fixture.exTenant, MID_2026)).as("after the move-out date").isEmpty();
        assertThat(purposes(fixture.exTenant, LocalDate.of(2025, 6, 1))).as("while they lived there")
                .containsExactlyInAnyOrder(UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK);
        assertThat(purposes(fixture.exTenant, UnitScopeFixture.EX_TENANT_LEFT)).as("on the move-out date").isEmpty();
        assertThat(purposes(fixture.unrelated, MID_2026)).as("a resident of the next flat").isEmpty();
        assertThat(purposes(fixture.guard, MID_2026)).isEmpty();
        assertThat(policy.access(fixture.society, fixture.owner.membershipId(), fixture.unit, MID_2026).orElseThrow()
                        .relationships())
                .containsExactlyInAnyOrder(UnitRelationshipKind.OWNER, UnitRelationshipKind.OWNER_RESIDENT);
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
