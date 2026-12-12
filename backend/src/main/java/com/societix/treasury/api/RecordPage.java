package com.societix.treasury.api;

import com.societix.treasury.domain.TreasuryRecordException;
import java.util.List;
import java.util.function.Function;

/** One page of a treasury record list. {@code hasMore} tells the client to ask for the next page. */
public record RecordPage<T>(List<T> items, int page, int size, boolean hasMore) {

    public RecordPage {
        items = List.copyOf(items);
    }

    static final int MAX_SIZE = 100;

    /** Rejects a negative page or a size outside 1..{@value #MAX_SIZE}, so no list is unbounded. */
    static void requireValid(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw TreasuryRecordException.invalid("Page must be 0 or more and size between 1 and " + MAX_SIZE);
        }
    }

    /** Builds a page from a query that fetched up to {@code size + 1} rows. */
    static <S, T> RecordPage<T> of(List<S> rows, int page, int size, Function<S, T> mapper) {
        boolean hasMore = rows.size() > size;
        return new RecordPage<>(rows.stream().limit(size).map(mapper).toList(), page, size, hasMore);
    }
}
