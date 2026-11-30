package com.jeopardy.console.fallouts.routing;

import java.time.Instant;
import java.util.List;

/** Request/response shapes for admin-configurable fallout routing (teams, milestone rules, manual moves). */
public final class FalloutRoutingDtos {

    private FalloutRoutingDtos() {
    }

    public record Team(
            String teamId,
            String displayName,
            String description,
            boolean active,
            long openCount,
            long ruleCount,
            String updatedBy,
            Instant updatedAt) {
    }

    public record TeamRequest(String teamId, String displayName, String description, Boolean active) {
    }

    public record Rule(
            long ruleId,
            String templateId,
            String milestoneName,
            String errorCode,
            String teamId,
            String teamName,
            long openCount,
            String updatedBy,
            Instant updatedAt) {
    }

    public record RuleRequest(String templateId, String errorCode, String teamId) {
    }

    /** A milestone that has open fallouts but no routing rule: they still follow the event's queue. */
    public record UncoveredMilestone(String templateId, String milestoneName, long openCount, List<String> currentQueues) {
    }

    /** A milestone template and the journey step names that use it (what agents see on orders). */
    public record Milestone(String templateId, String milestoneName, List<String> journeySteps) {
    }

    public record Overview(
            List<Team> teams,
            List<Rule> rules,
            List<UncoveredMilestone> uncovered,
            List<Milestone> milestones,
            List<String> knownErrorCodes) {
    }

    /** Result of a rule change: how many open fallouts changed team because of it. */
    public record RuleChangeResult(Rule rule, int movedOpenFallouts) {
    }

    public record MoveRequest(String teamId, String reason) {
    }

    public record ClearRequest(String reason) {
    }

    public record Assignment(
            String falloutId,
            String teamId,
            String teamName,
            String source,
            String eventQueue,
            List<AssignmentEvent> history) {
    }

    public record AssignmentEvent(
            String fromTeam,
            String toTeam,
            String source,
            Long ruleId,
            String reason,
            String actor,
            Instant occurredAt) {
    }
}
