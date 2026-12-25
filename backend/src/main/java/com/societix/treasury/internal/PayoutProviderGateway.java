package com.societix.treasury.internal;

import com.societix.treasury.domain.VendorPayout;

/**
 * A payment aggregator adapter (ADR-0003). It starts the transfer for a submitted payout and owns the
 * secret that signs the aggregator's callbacks. Only the test provider exists until a real aggregator
 * is chosen.
 */
interface PayoutProviderGateway {

    /** Lower-case name used in the callback path, such as {@code test}. */
    String name();

    /** False when the provider is not configured; it then takes no payouts and no callbacks. */
    boolean enabled();

    /** The secret for HMAC-SHA256 callback signatures. */
    byte[] webhookSecret();

    /**
     * Starts the transfer. The payout ID is the merchant reference, so a repeat for the same payout must
     * not start a second transfer. Returns the provider's own payout ID.
     */
    String handOff(VendorPayout payout);
}
