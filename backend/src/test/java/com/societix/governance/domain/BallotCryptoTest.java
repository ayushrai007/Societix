package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** SOC-162: the commitment, the Merkle tree and the tally digest that clients and auditors recompute. */
class BallotCryptoTest {

    private static final SecureRandom RANDOM = new SecureRandom();

    @Test
    void theCommitmentIsTheDocumentedHashAndBindsTheOption() throws Exception {
        UUID resolution = UUID.randomUUID();
        byte[] nonce = nonce();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update("societix:ballot:v1".getBytes(StandardCharsets.US_ASCII));
        digest.update((byte) 0);
        digest.update(ByteBuffer.allocate(16).putLong(resolution.getMostSignificantBits())
                .putLong(resolution.getLeastSignificantBits()).array());
        digest.update(ByteBuffer.allocate(4).putInt(2).array());
        digest.update(nonce);
        byte[] commitment = BallotCrypto.commitment(resolution, 2, nonce);

        assertThat(commitment).isEqualTo(digest.digest());
        assertThat(BallotCrypto.opens(commitment, resolution, 2, nonce)).isTrue();
        assertThat(BallotCrypto.opens(commitment, resolution, 1, nonce)).as("another option").isFalse();
        assertThat(BallotCrypto.opens(commitment, UUID.randomUUID(), 2, nonce)).as("another resolution").isFalse();
        assertThat(BallotCrypto.opens(commitment, resolution, 2, nonce())).as("another nonce").isFalse();
        assertThatThrownBy(() -> BallotCrypto.commitment(resolution, 0, new byte[16]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyLeafHasAProofThatVerifiesAgainstTheRootForAnyTreeSize() {
        for (int size = 1; size <= 9; size++) {
            List<byte[]> leaves = new ArrayList<>();
            for (int index = 0; index < size; index++) {
                leaves.add(BallotCrypto.leaf(nonce(), index % 3, 1));
            }
            byte[] root = BallotCrypto.merkleRoot(leaves);
            for (int index = 0; index < size; index++) {
                List<BallotCrypto.ProofStep> proof = BallotCrypto.proof(leaves, index);
                assertThat(BallotCrypto.verifyProof(leaves.get(index), proof, root)).as("leaf %d of %d", index, size).isTrue();
                assertThat(BallotCrypto.verifyProof(BallotCrypto.leaf(nonce(), 0, 1), proof, root)).isFalse();
            }
        }
    }

    @Test
    void theRootChangesWhenAnyBallotChangesAndIgnoresTheOrderBallotsArrivedIn() {
        UUID resolution = UUID.randomUUID();
        List<BallotCrypto.Ballot> ballots = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            byte[] nonce = nonce();
            ballots.add(new BallotCrypto.Ballot(BallotCrypto.commitment(resolution, index % 2, nonce), index % 2, 1, nonce));
        }
        byte[] root = BallotCrypto.merkleRoot(BallotCrypto.leaves(BallotCrypto.sorted(ballots)));
        List<BallotCrypto.Ballot> reversed = new ArrayList<>(ballots.reversed());
        assertThat(BallotCrypto.merkleRoot(BallotCrypto.leaves(BallotCrypto.sorted(reversed)))).isEqualTo(root);

        List<BallotCrypto.Ballot> heavier = new ArrayList<>(ballots);
        BallotCrypto.Ballot first = heavier.getFirst();
        heavier.set(0, new BallotCrypto.Ballot(first.commitment(), first.option(), 2, first.nonce()));
        assertThat(BallotCrypto.merkleRoot(BallotCrypto.leaves(BallotCrypto.sorted(heavier)))).isNotEqualTo(root);
        assertThat(BallotCrypto.merkleRoot(List.of())).hasSize(32);
    }

    @Test
    void theTallyDigestCoversEveryTotalAndGivesTheAuditOperationId() {
        UUID resolution = UUID.randomUUID();
        byte[] root = BallotCrypto.merkleRoot(List.of(BallotCrypto.leaf(nonce(), 0, 1)));
        byte[] digest = BallotCrypto.tallyDigest(resolution, root, 4, 1, 1, 1, 1, new int[] {1, 0}, new int[] {1, 0});
        assertThat(BallotCrypto.tallyDigest(resolution, root, 4, 1, 1, 1, 1, new int[] {0, 1}, new int[] {0, 1}))
                .isNotEqualTo(digest);
        assertThat(BallotCrypto.tallyDigest(resolution, root, 5, 1, 1, 1, 1, new int[] {1, 0}, new int[] {1, 0}))
                .isNotEqualTo(digest);
        UUID operation = BallotCrypto.auditOperationId(digest);
        ByteBuffer prefix = ByteBuffer.wrap(digest, 0, 16);
        assertThat(operation).isEqualTo(new UUID(prefix.getLong(), prefix.getLong()));
    }

    private static byte[] nonce() {
        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        return nonce;
    }
}
