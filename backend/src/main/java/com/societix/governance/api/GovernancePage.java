package com.societix.governance.api;

import java.util.List;
import java.util.function.Function;

/** One page of a governance list. {@code hasMore} tells the client to ask for the next page. */
public record GovernancePage<T>(List<T> items, int page, int size, boolean hasMore) {

    public GovernancePage {
        items = List.copyOf(items);
    }

    /** Builds a page from a query that fetched up to {@code size + 1} rows. */
    static <S, T> GovernancePage<T> of(List<S> rows, int page, int size, Function<S, T> mapper) {
        return new GovernancePage<>(rows.stream().limit(size).map(mapper).toList(), page, size, rows.size() > size);
    }
}
