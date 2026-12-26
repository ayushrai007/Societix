/**
 * Posting entry points for other modules. The history import (SOC-200) posts imported journals through
 * {@link com.societix.treasury.posting.HistoryPostings}; the ledger's rules (balance, open period,
 * idempotency key, immutability) stay inside treasury.
 */
@org.springframework.modulith.NamedInterface("posting")
package com.societix.treasury.posting;
