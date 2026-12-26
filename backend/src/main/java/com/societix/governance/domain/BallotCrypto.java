package com.societix.governance.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The hashes of secret, verifiable e-voting (SOC-162), all SHA-256 with fixed-width big-endian fields so
 * any client or auditor can recompute them. docs/api/e-voting.md gives the same byte layouts
 * and says who the vote is secret from: a commitment hides nothing from the server, which receives the
 * option and the nonce with it.
 *
 * <ul>
 *   <li><b>Commitment</b> = SHA-256("societix:ballot:v1" 0x00 || resolution id (16) || option (int32) ||
 *       nonce (32)). The voter's device draws the nonce and keeps it with the commitment as its receipt.
 *       The database checks the same formula ({@code governance_ballot_commitment}).</li>
 *   <li><b>Leaf</b> = SHA-256(0x00 || commitment || option (int32) || weight (int32)).</li>
 *   <li><b>Node</b> = SHA-256(0x01 || left || right). Leaves are in ascending unsigned byte order of their
 *       commitments; a level with an odd count carries its last node up unchanged. The root of no ballots
 *       is SHA-256 of nothing.</li>
 *   <li><b>Tally digest</b> = SHA-256("societix:tally:v1" 0x00 || resolution id || Merkle root || roll
 *       weight || ballot count || ballot weight || participation count || participation weight || option
 *       count || for each option its weight and ballot count), all int32. Its first 16 bytes are the
 *       {@code operation_id} of the {@code RESOLUTION_TALLIED} audit entry, so the chain pins the tally.</li>
 * </ul>
 */
public final class BallotCrypto {

    public static final int NONCE_BYTES = 32;
    public static final int HASH_BYTES = 32;

    private static final byte[] BALLOT_TAG = "societix:ballot:v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TALLY_TAG = "societix:tally:v1\0".getBytes(StandardCharsets.US_ASCII);

    private BallotCrypto() {}

    /** Which side of the path a sibling hash sits on. */
    public enum Side { LEFT, RIGHT }

    /** One step of a Merkle inclusion proof: hash the running value with {@code hash} on {@code side}. */
    public record ProofStep(Side side, byte[] hash) {}

    /** A ballot as the tally reads it. */
    public record Ballot(byte[] commitment, int option, int weight, byte[] nonce) {}

    public static byte[] commitment(UUID resolutionId, int option, byte[] nonce) {
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("A nonce has " + NONCE_BYTES + " bytes");
        }
        return sha256(BALLOT_TAG, uuid(resolutionId), int32(option), nonce);
    }

    public static boolean opens(byte[] commitment, UUID resolutionId, int option, byte[] nonce) {
        return MessageDigest.isEqual(commitment, commitment(resolutionId, option, nonce));
    }

    public static byte[] leaf(byte[] commitment, int option, int weight) {
        return sha256(new byte[] {0}, commitment, int32(option), int32(weight));
    }

    public static byte[] node(byte[] left, byte[] right) {
        return sha256(new byte[] {1}, left, right);
    }

    /** Ballots in the order the tree uses: ascending unsigned bytes of the commitment. */
    public static List<Ballot> sorted(List<Ballot> ballots) {
        List<Ballot> sorted = new ArrayList<>(ballots);
        sorted.sort((a, b) -> Arrays.compareUnsigned(a.commitment(), b.commitment()));
        return sorted;
    }

    public static List<byte[]> leaves(List<Ballot> sortedBallots) {
        return sortedBallots.stream().map(b -> leaf(b.commitment(), b.option(), b.weight())).toList();
    }

    public static byte[] merkleRoot(List<byte[]> leaves) {
        if (leaves.isEmpty()) {
            return sha256();
        }
        List<byte[]> level = leaves;
        while (level.size() > 1) {
            level = up(level);
        }
        return level.getFirst();
    }

    /** The inclusion proof of the leaf at {@code index}. */
    public static List<ProofStep> proof(List<byte[]> leaves, int index) {
        if (index < 0 || index >= leaves.size()) {
            throw new IllegalArgumentException("No leaf at " + index);
        }
        List<ProofStep> steps = new ArrayList<>();
        List<byte[]> level = leaves;
        int position = index;
        while (level.size() > 1) {
            int sibling = position ^ 1;
            if (sibling < level.size()) {
                steps.add(new ProofStep(sibling < position ? Side.LEFT : Side.RIGHT, level.get(sibling)));
            }
            level = up(level);
            position /= 2;
        }
        return steps;
    }

    public static boolean verifyProof(byte[] leaf, List<ProofStep> proof, byte[] root) {
        byte[] value = leaf;
        for (ProofStep step : proof) {
            value = step.side() == Side.LEFT ? node(step.hash(), value) : node(value, step.hash());
        }
        return MessageDigest.isEqual(value, root);
    }

    public static byte[] tallyDigest(UUID resolutionId, byte[] merkleRoot, int rollWeight, int ballotCount,
                                     int ballotWeight, int participationCount, int participationWeight,
                                     int[] optionWeights, int[] optionBallots) {
        if (optionWeights.length != optionBallots.length) {
            throw new IllegalArgumentException("One weight and one ballot count per option");
        }
        ByteBuffer totals = ByteBuffer.allocate(4 * (6 + 2 * optionWeights.length));
        totals.putInt(rollWeight).putInt(ballotCount).putInt(ballotWeight).putInt(participationCount)
                .putInt(participationWeight).putInt(optionWeights.length);
        for (int index = 0; index < optionWeights.length; index++) {
            totals.putInt(optionWeights[index]).putInt(optionBallots[index]);
        }
        return sha256(TALLY_TAG, uuid(resolutionId), merkleRoot, totals.array());
    }

    /** The audit entry's operation id: the digest's first 16 bytes, read as a UUID. */
    public static UUID auditOperationId(byte[] tallyDigest) {
        ByteBuffer buffer = ByteBuffer.wrap(tallyDigest, 0, 16);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static List<byte[]> up(List<byte[]> level) {
        List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
        for (int index = 0; index < level.size(); index += 2) {
            next.add(index + 1 < level.size() ? node(level.get(index), level.get(index + 1)) : level.get(index));
        }
        return next;
    }

    private static byte[] uuid(UUID value) {
        return ByteBuffer.allocate(16).putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits())
                .array();
    }

    private static byte[] int32(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    private static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                digest.update(part);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
