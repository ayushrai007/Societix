package com.societix.helpdesk.api;

import java.util.List;
import java.util.function.Function;

/** One page of tickets. {@code hasMore} tells the client to ask for the next page. */
public record TicketPage<T>(List<T> items, int page, int size, boolean hasMore) {

    public TicketPage {
        items = List.copyOf(items);
    }

    /** Builds a page from a query that fetched up to {@code size + 1} rows. */
    static <S, T> TicketPage<T> of(List<S> rows, int page, int size, Function<S, T> mapper) {
        return new TicketPage<>(rows.stream().limit(size).map(mapper).toList(), page, size, rows.size() > size);
    }
}
