package com.jeopardy.console.journeys;

import java.time.Instant;
import java.util.List;

public record QueueSearchResponse(
        List<EntitySummaryDto> items,
        long totalCount,
        int limit,
        int offset,
        long queryMs,
        Instant from,
        Instant to,
        /** 005/FR-083: more than {@code totalCount} matched; the count stops there */
        boolean totalCapped
) {
    public QueueSearchResponse(List<EntitySummaryDto> items, long totalCount, int limit, int offset, long queryMs,
                               Instant from, Instant to) {
        this(items, totalCount, limit, offset, queryMs, from, to, false);
    }

    /** Backward-compatible 4-arg constructor for existing tests/callers. */
    public QueueSearchResponse(List<EntitySummaryDto> items, long totalCount, int limit, int offset) {
        this(items, totalCount, limit, offset, 0L, null, null, false);
    }
}
