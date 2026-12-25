package com.societix.treasury.internal;

import com.societix.treasury.domain.VendorPayout;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * A stand-in payment aggregator for development and tests. It moves no money: a hand-off only names
 * the payout, and its callbacks are whatever a caller signs with the configured secret. It is enabled
 * only when {@code societix.payouts.test-provider.webhook-secret} is set.
 */
@Component
class TestPayoutProvider implements PayoutProviderGateway {

    private final byte[] secret;

    TestPayoutProvider(@Value("${societix.payouts.test-provider.webhook-secret:}") String secret) {
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String name() {
        return "test";
    }

    @Override
    public boolean enabled() {
        return secret.length >= 16;
    }

    @Override
    public byte[] webhookSecret() {
        return secret.clone();
    }

    @Override
    public String handOff(VendorPayout payout) {
        return "test-" + payout.id();
    }
}
