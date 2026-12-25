package com.societix.migration.source;

/** An account group read from a Tally export, kept so ledgers can be mapped by their group. */
public record SourceGroup(String name, String parentGroup, String sourceKey) {
}
