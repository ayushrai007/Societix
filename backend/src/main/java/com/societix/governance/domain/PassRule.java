package com.societix.governance.domain;

/**
 * How a resolution passes (SOC-162 follow-up, decided by the product owner on 2026-12-26). Every resolution
 * is binding, so every resolution has one, chosen when it is put and frozen with it. A resolution is
 * therefore a motion: its options are, in order, for (0), against (1) and, optionally, abstain (2). Only
 * the weights matter; every ballot in the box is valid, because the database refuses one whose commitment
 * does not open.
 *
 * <ul>
 *   <li>{@link Type#SIMPLE_MAJORITY}: holds when the for weight is greater than the against weight
 *       ("a majority of the members present and voting"). Abstentions are not votes cast. A tie, including
 *       no votes cast, fails: the chair's casting vote has no place in a secret ballot.</li>
 *   <li>{@link Type#SPECIAL_MAJORITY}: holds when {@code base > 0} and
 *       {@code for × denominator ≥ numerator × base}, so exactly the fraction passes ("not less than two
 *       thirds"). The fraction is above one half and at most one, so a tie always fails. The base is
 *       {@link Base#VOTES_CAST} (for + against, the members present and voting; the default) or
 *       {@link Base#ROLL_WEIGHT} (every line of the frozen roll, for a rule that counts all members).</li>
 * </ul>
 *
 * <p>A resolution passes only when its rule holds <em>and</em> quorum is met (decided 2026-12-26). The quorum
 * is the meeting's (SOC-161: the frozen roll's {@code quorumRequired}), frozen with the resolution. The
 * turnout is the weight of every ballot cast, abstentions included; quorum is met when the roll's weight is
 * above zero and {@code turnout ≥ quorumRequired}, the test live quorum applies to the weight present.
 */
public record PassRule(Type type, Base base, Integer numerator, Integer denominator) {

    public static final int FOR = 0;
    public static final int AGAINST = 1;
    public static final int ABSTAIN = 2;
    public static final int MAX_DENOMINATOR = 100;

    public enum Type { SIMPLE_MAJORITY, SPECIAL_MAJORITY }

    /** What the special majority's fraction is taken of. */
    public enum Base { VOTES_CAST, ROLL_WEIGHT }

    public enum Outcome { PASSED, FAILED }

    public PassRule {
        if (type == null) {
            throw VoteException.invalid("passRule.type is SIMPLE_MAJORITY or SPECIAL_MAJORITY");
        }
        if (type == Type.SIMPLE_MAJORITY) {
            if ((base != null && base != Base.VOTES_CAST) || numerator != null || denominator != null) {
                throw VoteException.invalid("A simple majority is of the votes cast and takes no fraction");
            }
            base = Base.VOTES_CAST;
        } else {
            base = base == null ? Base.VOTES_CAST : base;
            if (numerator == null && denominator == null) {
                numerator = 2;
                denominator = 3;
            }
            if (numerator == null || denominator == null || denominator < 1 || denominator > MAX_DENOMINATOR
                    || numerator > denominator || 2 * numerator <= denominator) {
                throw VoteException.invalid("A special majority's fraction is above one half and at most one, with a"
                        + " denominator of at most " + MAX_DENOMINATOR);
            }
        }
    }

    public static PassRule simpleMajority() {
        return new PassRule(Type.SIMPLE_MAJORITY, null, null, null);
    }

    public static PassRule specialMajority(int numerator, int denominator, Base base) {
        return new PassRule(Type.SPECIAL_MAJORITY, base, numerator, denominator);
    }

    /** Whether a resolution with this many options can carry a pass rule: for, against and an optional abstain. */
    public static boolean fits(int optionCount) {
        return optionCount == 2 || optionCount == 3;
    }

    /**
     * The outcome from the weight given to each option, the frozen roll's weight and the resolution's frozen
     * quorum: PASSED when the rule {@link #holds holds} and {@link #quorumMet quorum is met}.
     */
    public Outcome outcome(int[] optionWeights, int rollWeight, int quorumRequired) {
        return holds(optionWeights, rollWeight) && quorumMet(turnout(optionWeights), rollWeight, quorumRequired)
                ? Outcome.PASSED : Outcome.FAILED;
    }

    /** Whether the rule's test holds for the totals, before quorum is considered. */
    public boolean holds(int[] optionWeights, int rollWeight) {
        long inFavour = optionWeights[FOR];
        long against = optionWeights[AGAINST];
        return switch (type) {
            case SIMPLE_MAJORITY -> inFavour > against;
            case SPECIAL_MAJORITY -> {
                long weight = base == Base.VOTES_CAST ? inFavour + against : rollWeight;
                yield weight > 0 && inFavour * denominator >= (long) numerator * weight;
            }
        };
    }

    /** The turnout: the weight of every ballot cast, for, against and abstain alike. */
    public static long turnout(int[] optionWeights) {
        long turnout = 0;
        for (int weight : optionWeights) {
            turnout += weight;
        }
        return turnout;
    }

    /** Quorum for an e-vote: the roll has weight and the turnout reaches the frozen quorum. */
    public static boolean quorumMet(long turnout, int rollWeight, int quorumRequired) {
        return rollWeight > 0 && turnout >= quorumRequired;
    }

    /** The weight the rule is measured against: the votes cast, or the roll's. */
    public int baseWeight(int[] optionWeights, int rollWeight) {
        return base == Base.VOTES_CAST ? optionWeights[FOR] + optionWeights[AGAINST] : rollWeight;
    }

    /** The test, in words a member can check against the totals. */
    public String formula() {
        return switch (type) {
            case SIMPLE_MAJORITY -> "FOR > AGAINST; abstentions are not counted; a tie fails";
            case SPECIAL_MAJORITY -> "FOR × " + denominator + " ≥ " + numerator + " × "
                    + (base == Base.VOTES_CAST ? "(FOR + AGAINST); abstentions are not counted"
                            : "the frozen roll's weight; abstaining or not voting counts against")
                    + "; a tie fails";
        };
    }
}
