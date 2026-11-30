package com.jeopardy.console.journeys;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Map;

public record EntitySummaryDto(
        String entityKey,
        Instant createdAt,
        String entityLevel,
        String orderFamily,
        String orderType,
        String itemType,
        String parentEntityKey,
        String customerId,
        String subscriberId,
        String accountType,
        String channel,
        String region,
        String journeyId,
        String blueprintId,
        Integer blueprintVersion,
        String status,
        String jeopardySeverity,
        boolean hasActiveFallout,
        Instant predictedP50At,
        Instant predictedP90At,
        Double breachProbability,
        Map<String, Object> attributes,
        Instant lastEventTime,
        Instant updatedAt,
        Instant closedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        MatchedMilestoneDto matchedMilestone,
        /** 004/FR-049: ON_TRACK, AT_RISK, BREACHED, COMPLETED, NOT_STARTED or SKIPPED; fallouts do not change it */
        String health,
        /** 005/FR-082: the whole customer order's health (its worst record; a step finished late keeps it breached) */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String orderHealth
) {
    /** Backward-compatible 25-arg constructor defaulting {@code matchedMilestone}, {@code health} and {@code orderHealth} to {@code null}. */
    public EntitySummaryDto(
            String entityKey,
            Instant createdAt,
            String entityLevel,
            String orderFamily,
            String orderType,
            String itemType,
            String parentEntityKey,
            String customerId,
            String subscriberId,
            String accountType,
            String channel,
            String region,
            String journeyId,
            String blueprintId,
            Integer blueprintVersion,
            String status,
            String jeopardySeverity,
            boolean hasActiveFallout,
            Instant predictedP50At,
            Instant predictedP90At,
            Double breachProbability,
            Map<String, Object> attributes,
            Instant lastEventTime,
            Instant updatedAt,
            Instant closedAt) {
        this(
                entityKey, createdAt, entityLevel, orderFamily, orderType, itemType,
                parentEntityKey, customerId, subscriberId, accountType, channel, region,
                journeyId, blueprintId, blueprintVersion, status, jeopardySeverity,
                hasActiveFallout, predictedP50At, predictedP90At, breachProbability,
                attributes, lastEventTime, updatedAt, closedAt, null, null, null);
    }

    /** Returns a copy of this summary enriched with the matched milestone from a milestone-filtered search. */
    public EntitySummaryDto withMatchedMilestone(MatchedMilestoneDto matched) {
        return new EntitySummaryDto(
                entityKey, createdAt, entityLevel, orderFamily, orderType, itemType,
                parentEntityKey, customerId, subscriberId, accountType, channel, region,
                journeyId, blueprintId, blueprintVersion, status, jeopardySeverity,
                hasActiveFallout, predictedP50At, predictedP90At, breachProbability,
                attributes, lastEventTime, updatedAt, closedAt, matched, health, orderHealth);
    }
}
