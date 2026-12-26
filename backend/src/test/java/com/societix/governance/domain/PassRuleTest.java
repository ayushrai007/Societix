package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.governance.domain.PassRule.Base;
import com.societix.governance.domain.PassRule.Outcome;
import com.societix.governance.domain.PassRule.Type;
import org.junit.jupiter.api.Test;

/** The pass rule formulas (SOC-162, decided 2026-12-26). Option weights are for, against and abstain. */
class PassRuleTest {

    private static final PassRule SIMPLE = PassRule.simpleMajority();
    private static final PassRule TWO_THIRDS = new PassRule(Type.SPECIAL_MAJORITY, null, null, null);

    @Test
    void aSimpleMajorityNeedsMoreForThanAgainst() {
        assertThat(SIMPLE.outcome(new int[] {3, 2, 0}, 10)).isEqualTo(Outcome.PASSED);
        assertThat(SIMPLE.outcome(new int[] {2, 3, 0}, 10)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {1, 0}, 10)).as("two options, one vote").isEqualTo(Outcome.PASSED);
    }

    @Test
    void aTieFailsIncludingNoVotesCast() {
        assertThat(SIMPLE.outcome(new int[] {2, 2, 0}, 10)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {0, 0, 0}, 10)).isEqualTo(Outcome.FAILED);
        assertThat(SIMPLE.outcome(new int[] {0, 0, 5}, 10)).as("only abstentions").isEqualTo(Outcome.FAILED);
        assertThat(TWO_THIRDS.outcome(new int[] {0, 0, 5}, 10)).isEqualTo(Outcome.FAILED);
        PassRule half = PassRule.specialMajority(51, 100, Base.VOTES_CAST);
        assertThat(half.outcome(new int[] {50, 50, 0}, 100)).isEqualTo(Outcome.FAILED);
    }

    @Test
    void abstentionsAreNotVotesCast() {
        assertThat(SIMPLE.outcome(new int[] {1, 0, 9}, 10)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {2, 1, 50}, 60)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.baseWeight(new int[] {2, 1, 50}, 60)).isEqualTo(3);
    }

    @Test
    void aSpecialMajorityPassesAtExactlyTwoThirdsAndFailsJustUnder() {
        assertThat(TWO_THIRDS.numerator()).isEqualTo(2);
        assertThat(TWO_THIRDS.denominator()).isEqualTo(3);
        assertThat(TWO_THIRDS.base()).isEqualTo(Base.VOTES_CAST);
        assertThat(TWO_THIRDS.outcome(new int[] {2, 1, 0}, 10)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {200, 100, 7}, 400)).isEqualTo(Outcome.PASSED);
        assertThat(TWO_THIRDS.outcome(new int[] {199, 100, 7}, 400)).isEqualTo(Outcome.FAILED);
        assertThat(TWO_THIRDS.outcome(new int[] {3, 2, 0}, 10)).as("three fifths").isEqualTo(Outcome.FAILED);
        PassRule threeQuarters = PassRule.specialMajority(3, 4, Base.VOTES_CAST);
        assertThat(threeQuarters.outcome(new int[] {3, 1, 0}, 10)).isEqualTo(Outcome.PASSED);
        assertThat(threeQuarters.outcome(new int[] {2, 1, 0}, 10)).isEqualTo(Outcome.FAILED);
    }

    @Test
    void aSpecialMajorityOfTheRollCountsEveryoneWhoDidNotVoteFor() {
        PassRule ofRoll = PassRule.specialMajority(2, 3, Base.ROLL_WEIGHT);
        assertThat(ofRoll.outcome(new int[] {4, 0, 0}, 6)).isEqualTo(Outcome.PASSED);
        assertThat(ofRoll.outcome(new int[] {3, 0, 3}, 6)).isEqualTo(Outcome.FAILED);
        assertThat(ofRoll.outcome(new int[] {0, 0, 0}, 0)).isEqualTo(Outcome.FAILED);
        assertThat(ofRoll.baseWeight(new int[] {3, 0, 3}, 6)).isEqualTo(6);
    }

    @Test
    void largeWeightsDoNotOverflow() {
        assertThat(TWO_THIRDS.outcome(new int[] {Integer.MAX_VALUE, 1, 0}, Integer.MAX_VALUE)).isEqualTo(Outcome.PASSED);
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
        assertThat(PassRule.specialMajority(1, 1, Base.VOTES_CAST).outcome(new int[] {5, 0, 2}, 7))
                .as("unanimity of the votes cast").isEqualTo(Outcome.PASSED);
        assertThat(PassRule.fits(2)).isTrue();
        assertThat(PassRule.fits(3)).isTrue();
        assertThat(PassRule.fits(4)).isFalse();
    }
}
