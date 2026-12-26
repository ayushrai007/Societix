package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.governance.domain.PassRule.Base;
import com.societix.governance.domain.PassRule.Outcome;
import com.societix.governance.domain.PassRule.Type;
import org.junit.jupiter.api.Test;

/**
 * The pass rule formulas and the quorum (SOC-162, decided 2026-12-26). Option weights are for, against and
 * abstain. The rule tests use a quorum of zero, so only the rule decides; the quorum tests come last.
 */
class PassRuleTest {

    private static final int NO_QUORUM = 0;

    private static final PassRule SIMPLE = PassRule.simpleMajority();
    private static final PassRule TWO_THIRDS = PassRule.withDefaults(Type.SPECIAL_MAJORITY, null, null, null);

    @Test
    void aSimpleMajorityNeedsMoreForThanAgainst() {
        assertThat(SIMPLE.outcome(new int[] {3, 2, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(SIMPLE.outcome(new int[] {2, 3, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {1, 0}, 10, NO_QUORUM)).as("two options, one vote").isEqualTo(Outcome.PASSED);
    }

    @Test
    void aTieFailsIncludingNoVotesCast() {
        assertThat(SIMPLE.outcome(new int[] {2, 2, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {0, 0, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {0, 0, 5}, 10, NO_QUORUM)).as("only abstentions").isEqualTo(Outcome.FAILED);
        assertThat(TWO_THIRDS.outcome(new int[] {0, 0, 5}, 10, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        PassRule half = PassRule.specialMajority(51, 100, Base.VOTES_CAST);
        assertThat(half.outcome(new int[] {50, 50, 0}, 100, NO_QUORUM)).isEqualTo(Outcome.FAILED);
    }

    @Test
    void abstentionsAreNotVotesCast() {
        assertThat(SIMPLE.outcome(new int[] {1, 0, 9}, 10, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {2, 1, 50}, 60, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.baseWeight(new int[] {2, 1, 50}, 60)).isEqualTo(3);
    }

    @Test
    void aSpecialMajorityPassesAtExactlyTwoThirdsAndFailsJustUnder() {
        assertThat(TWO_THIRDS.numerator()).isEqualTo(2);
        assertThat(TWO_THIRDS.denominator()).isEqualTo(3);
        assertThat(TWO_THIRDS.base()).isEqualTo(Base.VOTES_CAST);
        assertThat(TWO_THIRDS.outcome(new int[] {2, 1, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {200, 100, 7}, 400, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {199, 100, 7}, 400, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(TWO_THIRDS.outcome(new int[] {3, 2, 0}, 10, NO_QUORUM)).as("three fifths").isEqualTo(Outcome.FAILED);
        PassRule threeQuarters = PassRule.specialMajority(3, 4, Base.VOTES_CAST);
        assertThat(threeQuarters.outcome(new int[] {3, 1, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(threeQuarters.outcome(new int[] {2, 1, 0}, 10, NO_QUORUM)).isEqualTo(Outcome.FAILED);
    }

    @Test
    void aSpecialMajorityOfTheRollCountsEveryoneWhoDidNotVoteFor() {
        PassRule ofRoll = PassRule.specialMajority(2, 3, Base.ROLL_WEIGHT);
        assertThat(ofRoll.outcome(new int[] {4, 0, 0}, 6, NO_QUORUM)).isEqualTo(Outcome.PASSED);
        assertThat(ofRoll.outcome(new int[] {3, 0, 3}, 6, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(ofRoll.outcome(new int[] {0, 0, 0}, 0, NO_QUORUM)).isEqualTo(Outcome.FAILED);
        assertThat(ofRoll.baseWeight(new int[] {3, 0, 3}, 6)).isEqualTo(6);
    }

    @Test
    void largeWeightsDoNotOverflow() {
        assertThat(TWO_THIRDS.outcome(new int[] {Integer.MAX_VALUE, 1, 0}, Integer.MAX_VALUE, NO_QUORUM)).isEqualTo(Outcome.PASSED);
    }

    @Test
    void aRuleIsWellFormed() {
        assertThat(SIMPLE.base()).isEqualTo(Base.VOTES_CAST);
        assertThatThrownBy(() -> new PassRule(Type.SIMPLE_MAJORITY, Base.ROLL_WEIGHT, null, null))
                .isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> new PassRule(Type.SIMPLE_MAJORITY, null, 2, 3)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> PassRule.specialMajority(1, 2, Base.VOTES_CAST))
                .as("one half is a simple majority").isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> PassRule.specialMajority(4, 3, Base.VOTES_CAST)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> PassRule.specialMajority(101, 101, Base.VOTES_CAST)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> new PassRule(Type.SPECIAL_MAJORITY, null, 3, null)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> new PassRule(null, null, null, null)).isInstanceOf(VoteException.class);
        assertThat(PassRule.specialMajority(1, 1, Base.VOTES_CAST).outcome(new int[] {5, 0, 2}, 7, NO_QUORUM))
                .as("unanimity of the votes cast").isEqualTo(Outcome.PASSED);
        assertThat(PassRule.fits(2)).isTrue();
        assertThat(PassRule.fits(3)).isTrue();
        assertThat(PassRule.fits(4)).isFalse();
    }

    @Test
    void aRequestsDefaultsAreFilledButAHalfFractionIsNot() {
        assertThat(PassRule.withDefaults(Type.SIMPLE_MAJORITY, null, null, null)).isEqualTo(SIMPLE);
        assertThat(PassRule.withDefaults(Type.SPECIAL_MAJORITY, Base.ROLL_WEIGHT, null, null))
                .isEqualTo(PassRule.specialMajority(2, 3, Base.ROLL_WEIGHT));
        assertThat(PassRule.withDefaults(Type.SPECIAL_MAJORITY, null, 3, 4))
                .isEqualTo(PassRule.specialMajority(3, 4, Base.VOTES_CAST));
        assertThatThrownBy(() -> PassRule.withDefaults(Type.SPECIAL_MAJORITY, null, null, 3))
                .as("a NULL numerator is not completed").isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> PassRule.withDefaults(Type.SPECIAL_MAJORITY, null, 2, null))
                .isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> PassRule.withDefaults(null, Base.VOTES_CAST, null, null))
                .isInstanceOf(VoteException.class);
    }

    @Test
    void theStoredRuleDefaultsNothing() {
        // The constructor is the stored shape, the one the database's check accepts: every field is given.
        assertThatThrownBy(() -> new PassRule(Type.SIMPLE_MAJORITY, null, null, null)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> new PassRule(Type.SPECIAL_MAJORITY, null, 2, 3)).isInstanceOf(VoteException.class);
        assertThatThrownBy(() -> new PassRule(Type.SPECIAL_MAJORITY, Base.VOTES_CAST, null, null))
                .isInstanceOf(VoteException.class);
    }

    @Test
    void nonpositiveAndOversizedFractionsAreRefusedWithoutWrapping() {
        // -1_500_000_000 doubles to 1_294_967_296 in int arithmetic, which would pass "2 × numerator > denominator".
        for (int[] fraction : new int[][] {
                {-1_500_000_000, 3}, {Integer.MIN_VALUE, 3}, {Integer.MIN_VALUE, 1}, {-1, 1}, {0, 1}, {-2, 3},
                {Integer.MAX_VALUE, 3}, {Integer.MAX_VALUE, Integer.MAX_VALUE}, {2, Integer.MAX_VALUE},
                {2, Integer.MIN_VALUE}, {1, 0}, {0, 0}, {-1, -1}, {51, 101}, {1, 2}, {50, 100}}) {
            assertThatThrownBy(() -> PassRule.specialMajority(fraction[0], fraction[1], Base.VOTES_CAST))
                    .as("%d/%d", fraction[0], fraction[1]).isInstanceOf(VoteException.class)
                    .extracting(e -> ((VoteException) e).problem()).isEqualTo(com.societix.platform.error.ProblemCode.VALIDATION);
        }
        assertThat(PassRule.specialMajority(100, 100, Base.VOTES_CAST).denominator()).isEqualTo(100);
        assertThat(PassRule.specialMajority(51, 100, Base.ROLL_WEIGHT).numerator()).isEqualTo(51);
    }

    @Test
    void quorumNotMetFailsEvenWithAClearMajority() {
        // Roll of 10, quorum 7: 6 for and none against is unanimous among those voting, but short of quorum.
        assertThat(SIMPLE.holds(new int[] {6, 0, 0}, 10)).isTrue();
        assertThat(SIMPLE.outcome(new int[] {6, 0, 0}, 10, 7)).isEqualTo(Outcome.FAILED);
        assertThat(TWO_THIRDS.outcome(new int[] {6, 0, 0}, 10, 7)).isEqualTo(Outcome.FAILED);
        assertThat(PassRule.quorumMet(6, 10, 7)).isFalse();
    }

    @Test
    void exactlyAtQuorumPasses() {
        assertThat(PassRule.quorumMet(7, 10, 7)).isTrue();
        assertThat(SIMPLE.outcome(new int[] {4, 3, 0}, 10, 7)).isEqualTo(Outcome.PASSED);
        assertThat(SIMPLE.outcome(new int[] {4, 2, 0}, 10, 7)).as("one short").isEqualTo(Outcome.FAILED);
    }

    @Test
    void abstentionsCountTowardTurnout() {
        assertThat(PassRule.turnout(new int[] {4, 1, 2})).isEqualTo(7);
        assertThat(SIMPLE.outcome(new int[] {4, 1, 2}, 10, 7)).isEqualTo(Outcome.PASSED);
        assertThat(SIMPLE.outcome(new int[] {4, 1, 1}, 10, 7)).isEqualTo(Outcome.FAILED);
        assertThat(PassRule.turnout(new int[] {Integer.MAX_VALUE, Integer.MAX_VALUE, 1}))
                .isEqualTo(2L * Integer.MAX_VALUE + 1);
    }

    @Test
    void anEmptyRollNeverMeetsQuorum() {
        assertThat(PassRule.quorumMet(0, 0, 0)).isFalse();
        assertThat(SIMPLE.outcome(new int[] {0, 0, 0}, 0, 0)).isEqualTo(Outcome.FAILED);
    }
}
