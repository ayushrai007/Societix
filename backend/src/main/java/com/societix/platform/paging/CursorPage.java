package com.societix.platform.paging;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a list: {@code {"items": [...], "nextCursor": "opaque or null"}}. A null
 * {@code nextCursor} means there are no more items.
 */
public record CursorPage<T>(List<T> items, String nextCursor) {

    public CursorPage {
        items = List.copyOf(items);
    }

    /**
     * Builds a page from rows read with {@code limit + 1}: the extra row only says that another page
     * exists, and the cursor points after the last row returned.
     */
    public static <T> CursorPage<T> of(List<T> rowsReadWithOneExtra, int limit, Function<T, String> keyOf) {
        if (rowsReadWithOneExtra.size() <= limit) {
            return new CursorPage<>(rowsReadWithOneExtra, null);
        }
        List<T> items = rowsReadWithOneExtra.subList(0, limit);
        return new CursorPage<>(items, Cursors.encode(keyOf.apply(items.getLast())));
    }

    public <R> CursorPage<R> map(Function<T, R> mapper) {
        return new CursorPage<>(items.stream().map(mapper).toList(), nextCursor);
    }
}
