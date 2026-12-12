package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CommitteeTermTest {

    private final UUID secretary = UUID.randomUUID();
    private final UUID member = UUID.randomUUID();
    private final CommitteeTerm term = new CommitteeTerm(
            UUID.randomUUID(), CommitteeTermStatus.ACTIVE, null, null, null, null, null,
            List.of(
                    new CommitteeTerm.Seat(secretary, Role.SECRETARY),
                    new CommitteeTerm.Seat(secretary, Role.COMMITTEE_MEMBER),
                    new CommitteeTerm.Seat(member, Role.TREASURER)));

    @Test
    void groupsSeatsIntoEachMembersCommitteeRoles() {
        assertThat(term.rolesByMember())
                .containsEntry(secretary, Set.of(Role.SECRETARY, Role.COMMITTEE_MEMBER))
                .containsEntry(member, Set.of(Role.TREASURER))
                .hasSize(2);
    }

    @Test
    void knowsWhoSitsInWhichRole() {
        assertThat(term.seats(member)).isTrue();
        assertThat(term.seats(member, Role.SECRETARY)).isFalse();
        assertThat(term.seats(secretary, Role.SECRETARY)).isTrue();
        assertThat(term.seats(UUID.randomUUID())).isFalse();
    }

    @Test
    void onlySecretaryTreasurerAndCommitteeMemberAreCommitteeRoles() {
        assertThat(Role.COMMITTEE_ROLES).containsExactlyInAnyOrder(Role.SECRETARY, Role.TREASURER, Role.COMMITTEE_MEMBER);
        assertThat(Role.OWNER.isCommitteeRole()).isFalse();
        assertThat(Role.AUDITOR.isCommitteeRole()).isFalse();
    }
}
