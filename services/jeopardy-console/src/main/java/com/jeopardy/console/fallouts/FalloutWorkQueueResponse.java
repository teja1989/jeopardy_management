package com.jeopardy.console.fallouts;

import java.time.Instant;
import java.util.List;

/**
 * Fallout work queue: individual fallouts an ops agent acts on, with the order context needed to act
 * (what, where, how long, who owns it, is it a repeat, is it part of an incident storm).
 */
public record FalloutWorkQueueResponse(
        List<Item> items,
        long totalCount,
        int limit,
        int offset,
        List<Facet> queues,
        List<Facet> errorCodes,
        List<QueueStats> queueStats,
        Instant generatedAt) {

    public record Item(
            String falloutId,
            String entityKey,
            String entityLevel,
            String orderType,
            String itemType,
            String entityStatus,
            String journeyRole,
            String anchorOrderId,
            String customerId,
            String milestoneId,
            String milestoneName,
            String templateId,
            String errorCode,
            String falloutStatus,
            /** Owning team after routing (manual move, then rule, then the event's queue). */
            String assignedQueue,
            /** Display name when the owner is a configured team, else null. */
            String assignedQueueName,
            /** MANUAL | FROZEN | RULE | EVENT | NONE: how the owner was decided. */
            String assignmentSource,
            /** Queue carried by the event itself (Flowable assignedQueue or the engine default). */
            String eventQueue,
            String resolutionAction,
            String source,
            String message,
            boolean repeat,
            int occurrenceCount,
            String previousFalloutId,
            Instant openedAt,
            Instant resolvedAt,
            Long mttrMs,
            Instant updatedAt,
            String incidentId,
            String incidentTitle,
            String incidentSeverity) {
    }

    /** Count of open fallouts per value (queue or error code), for filter menus. */
    public record Facet(String value, String label, long openCount) {
    }

    /** Per-queue load and resolution speed, computed from PostgreSQL (no ClickHouse dependency). */
    public record QueueStats(
            String assignedQueue,
            String displayName,
            long openCount,
            Instant oldestOpenAt,
            long resolvedCount,
            Double avgMttrMs,
            Double p90MttrMs) {
    }
}
