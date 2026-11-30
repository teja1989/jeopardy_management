package com.jeopardy.console.journeys;

import java.time.Instant;
import java.util.List;

/**
 * Time-bucketed order volume & health histogram powering the interactive
 * Calendar Timeline bar chart in Order Tracker (MongoDB, no ClickHouse).
 */
public record TimelineHistogramResponse(
        Instant from,
        Instant to,
        String granularity, // "hour" | "day"
        long queryMs,
        long totalOrders,
        List<Bucket> buckets
) {
    public record Bucket(
            Instant bucketStart,
            Instant bucketEnd,
            long totalCount,
            long completedCount,
            long attentionCount,
            long falloutCount
    ) {}
}
