package com.jeopardy.console.journeys;

import java.time.Instant;

public record MilestoneDto(
        String entityKey,
        String milestoneId,
        Instant createdAt,
        String templateId,
        String displayName,
        int sequenceNo,
        String status,
        Instant startedAt,
        Instant completedAt,
        Instant pausedAt,
        long pausedDurationMs,
        Instant slaWarningAt,
        Instant slaJeopardyAt,
        Instant slaBreachAt,
        Instant predictedP50At,
        Instant predictedP90At,
        Long hardMinMs,
        Long hardMaxMs,
        int retryCount,
        String lastErrorCode,
        Instant lastEventTime,
        Instant updatedAt,
        /** BREACHED_OPEN, COMPLETED_LATE or null (004/FR-046) */
        String slaOutcome,
        /** how long after its breach deadline it completed, when completed late */
        Long lateByMs,
        /** 004/FR-049: ON_TRACK, AT_RISK, BREACHED, COMPLETED, NOT_STARTED or SKIPPED */
        String health
) {}
