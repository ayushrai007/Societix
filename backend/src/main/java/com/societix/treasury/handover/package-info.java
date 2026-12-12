/**
 * The treasury records a committee handover bundles and changes: vendor contracts with their payout
 * links, bank accounts with their signatories, and payouts still in flight. Every call runs in the
 * caller's transaction under the society bound for row-level security.
 */
@org.springframework.modulith.NamedInterface("handover")
package com.societix.treasury.handover;
