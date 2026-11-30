package com.jeopardy.console.journeys;

import java.time.Instant;

/**
 * Compact summary of the matching milestone attached to queue search results
 * when {@code GET /api/v1/tracker/queue} is filtered by {@code milestone}.
 */
public record MatchedMilestoneDto(
        String milestoneId,
        String templateId,
        String displayName,
        String status,
        Instant slaBreachAt,
        String lastErrorCode,
        /** BREACHED_OPEN, COMPLETED_LATE or null (004/FR-046) */
        String slaOutcome,
        /** how long after its breach deadline it completed, when completed late */
        Long lateByMs,
        /** 004/FR-049 */
        String health
) {}
