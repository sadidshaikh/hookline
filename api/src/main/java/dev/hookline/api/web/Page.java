package dev.hookline.api.web;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * One page of a list. {@code nextCursor} is {@code null} on the last page.
 *
 * <p>Pagination is keyset-based: rows are ordered by their UUIDv7 id (which is time-ordered), and the cursor is
 * the last id of the page. The next query asks for {@code id > cursor}, which uses the primary key index and stays
 * fast however deep the client pages, unlike {@code OFFSET}, which re-reads every skipped row.
 */
public record Page<T>(List<T> data, String nextCursor) {

    /**
     * Builds a page from a query that fetched {@code limit + 1} rows: the extra row only says "there is more".
     */
    public static <R, T> Page<T> of(List<R> rowsPlusOne, int limit, Function<R, UUID> idOf, Function<R, T> toView) {
        boolean more = rowsPlusOne.size() > limit;
        List<R> rows = more ? rowsPlusOne.subList(0, limit) : rowsPlusOne;
        String next = more ? Cursor.encode(idOf.apply(rows.getLast())) : null;
        return new Page<>(rows.stream().map(toView).toList(), next);
    }
}
