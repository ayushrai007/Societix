/**
 * The society's fund balances for other modules (SOC-163). Governance reads a fund's live balance here when
 * a resolution proposes spending from it; the balance is read from the posted ledger in the caller's
 * transaction every time, never cached, and the ledger itself stays inside treasury.
 */
@org.springframework.modulith.NamedInterface("funds")
package com.societix.treasury.funds;
