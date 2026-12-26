package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A list of the committee members who may confirm minutes (SOC-168, decided 2026-12-26): the society's
 * default when {@code minutesId} is null, otherwise one minutes record's own list. Each change is a new
 * list with the next {@code version}; version 0 with no one named means the scope has no list yet. An
 * empty list clears its scope.
 */
public record MinutesConfirmers(
        UUID id,
        UUID minutesId,
        long version,
        List<UUID> membershipIds,
        UUID namedBy,
        Instant namedAt) {

    public MinutesConfirmers {
        membershipIds = List.copyOf(membershipIds);
    }

    /** A scope that has never had a list. */
    public static MinutesConfirmers none(UUID minutesId) {
        return new MinutesConfirmers(null, minutesId, 0, List.of(), null, null);
    }

    public boolean names() {
        return !membershipIds.isEmpty();
    }

    /** Where the members who may confirm a minutes record come from. */
    public enum Source {
        /** The record's own list. */
        MINUTES,
        /** The society's default list, because the record has no list of its own. */
        SOCIETY,
        /** No one is named: any member holding the SECRETARY role confirms, as before. */
        SECRETARY
    }

    /**
     * Who may confirm one minutes record now: the members named (empty for {@link Source#SECRETARY}),
     * where that comes from, and the record's own list, whose version a change of it must name.
     */
    public record Effective(Source source, List<UUID> membershipIds, MinutesConfirmers own) {

        public Effective {
            membershipIds = List.copyOf(membershipIds);
        }

        public static Effective of(MinutesConfirmers own, MinutesConfirmers society) {
            if (own.names()) {
                return new Effective(Source.MINUTES, own.membershipIds(), own);
            }
            if (society.names()) {
                return new Effective(Source.SOCIETY, society.membershipIds(), own);
            }
            return new Effective(Source.SECRETARY, List.of(), own);
        }
    }
}
