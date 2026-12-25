package com.societix.migration.imports;

/**
 * What a source ledger maps to. Every target names the ledger account that the commit posts to; a unit
 * or a bill head is recorded alongside it for the member-dues work (SOC-101), which has no bill head
 * table yet, so a bill head is a placeholder text.
 */
public enum MappingTarget {
    ACCOUNT,
    UNIT,
    BILL_HEAD
}
