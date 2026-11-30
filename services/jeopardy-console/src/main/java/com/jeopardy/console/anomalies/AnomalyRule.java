package com.jeopardy.console.anomalies;

import org.bson.Document;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One anomaly rule (spec 005, FR-070..FR-072). A rule measures one number (a count, or minutes) and is WARN at
 * {@code warnAt} and HIGH at {@code highAt}; a null threshold never fires. Built-in kinds have fixed logic with
 * editable parameters; {@code CUSTOM_COUNT} counts tracked orders or items matching a structured filter.
 */
public record AnomalyRule(String ruleId, String kind, String name, boolean enabled, Double warnAt, Double highAt,
                          Map<String, Object> params, Map<String, Object> filter, boolean builtIn,
                          String updatedBy, java.util.Date updatedAt) {

    public static final String STUCK_IN_MILESTONE = "STUCK_IN_MILESTONE";
    public static final String NOT_STARTED = "NOT_STARTED";
    public static final String NO_WORKFLOW = "NO_WORKFLOW";
    public static final String ENGINE_LAG = "ENGINE_LAG";
    public static final String DEAD_LETTERS = "DEAD_LETTERS";
    public static final String OUTBOX_BACKLOG = "OUTBOX_BACKLOG";
    public static final String SOURCE_SILENT = "SOURCE_SILENT";
    public static final String CUSTOM_COUNT = "CUSTOM_COUNT";
    /** 005/FR-077: milestones breached and still open, for the milestone with the most. */
    public static final String BREACHED_OPEN = "BREACHED_OPEN";
    /** 005/FR-085: a step's start or complete trigger stopped matching (the OMS renamed a task, a payload changed). */
    public static final String STEP_TRIGGER_SILENT = "STEP_TRIGGER_SILENT";
    /** 005/FR-086: a lane's share of events no workflow tracks moved sharply. */
    public static final String UNTRACKED_SHIFT = "UNTRACKED_SHIFT";
    /** 005/FR-087: open orders with a step done, the next not started, and no event for hours. */
    public static final String STALLED_BETWEEN_STEPS = "STALLED_BETWEEN_STEPS";

    public static final Set<String> KINDS = Set.of(STUCK_IN_MILESTONE, NOT_STARTED, NO_WORKFLOW, ENGINE_LAG, DEAD_LETTERS,
            OUTBOX_BACKLOG, SOURCE_SILENT, CUSTOM_COUNT, BREACHED_OPEN, STEP_TRIGGER_SILENT, UNTRACKED_SHIFT,
            STALLED_BETWEEN_STEPS);

    /** Filter keys a custom rule may use: each maps to one indexed or bounded field of entity_views. */
    public static final Set<String> FILTER_KEYS = Set.of("orderType", "itemType", "entityLevel", "status", "severity",
            "milestoneTemplateId", "milestoneStatus", "slaOutcome", "errorCode", "attributeKey", "attributeValue", "hasActiveFallout",
            "olderThanMinutes");

    /**
     * Checks about the platform rather than orders (spec 005, FR-078): shown to admins on System health, never on the
     * users' Overview. "No workflow matched" is here because only an admin can fix it (a configuration gap).
     */
    public static final Set<String> SYSTEM_KINDS = Set.of(NO_WORKFLOW, ENGINE_LAG, DEAD_LETTERS, OUTBOX_BACKLOG, SOURCE_SILENT,
            STEP_TRIGGER_SILENT, UNTRACKED_SHIFT);

    public static boolean isSystemKind(String kind) {
        return SYSTEM_KINDS.contains(kind);
    }

    /** What the rule's number means, for display. */
    public String unit() {
        return switch (kind) {
            case ENGINE_LAG, SOURCE_SILENT -> "minutes";
            case STEP_TRIGGER_SILENT -> "percent";
            case UNTRACKED_SHIFT -> "points";
            default -> "count";
        };
    }

    public double param(String key, double dflt) {
        Object v = params == null ? null : params.get(key);
        return v instanceof Number n ? n.doubleValue() : dflt;
    }

    /** The rules every console starts with (ADMIN can edit or disable them, not delete them). */
    public static List<AnomalyRule> defaults() {
        return List.of(
                builtIn("stuck-in-milestone", STUCK_IN_MILESTONE, "Orders stuck in a milestone", 1d, 10d,
                        Map.of("graceFactor", 0.5)),
                builtIn("stalled-between-steps", STALLED_BETWEEN_STEPS, "Orders stalled between steps", 5d, 25d,
                        Map.of("afterMinutes", 240)),
                builtIn("breached-open", BREACHED_OPEN, "Milestones breached and still open", 10d, 20d, Map.of()),
                builtIn("not-started", NOT_STARTED, "Orders with no milestone started", 1d, 25d,
                        Map.of("afterMinutes", 30, "lookbackHours", 24)),
                builtIn("no-workflow", NO_WORKFLOW, "Orders not tracked by any workflow", 1d, 25d,
                        Map.of("afterMinutes", 30)),
                builtIn("engine-lag", ENGINE_LAG, "Journey engine behind", 5d, 15d, Map.of()),
                builtIn("dead-letters", DEAD_LETTERS, "New dead letters", 1d, 50d, Map.of("windowMinutes", 15)),
                builtIn("outbox-backlog", OUTBOX_BACKLOG, "Alerts and analytics not delivered", 1d, 500d,
                        Map.of("olderThanMinutes", 10)),
                builtIn("source-silent", SOURCE_SILENT, "Source topic silent", 60d, null, Map.of()),
                builtIn("step-trigger-silent", STEP_TRIGGER_SILENT, "Workflow step no longer seen", 80d, 100d,
                        Map.of("windowHours", 3, "baselineDays", 7, "minBaselineDays", 3, "minExpected", 20)),
                builtIn("untracked-shift", UNTRACKED_SHIFT, "Untracked events changed sharply", 15d, null,
                        Map.of("windowHours", 3, "baselineDays", 7, "minBaselineDays", 3, "minEvents", 200)));
    }

    private static AnomalyRule builtIn(String id, String kind, String name, Double warn, Double high, Map<String, Object> params) {
        return new AnomalyRule(id, kind, name, true, warn, high, params, Map.of(), true, "system", null);
    }

    public Document toDocument() {
        return new Document("_id", ruleId).append("kind", kind).append("name", name).append("enabled", enabled)
                .append("warnAt", warnAt).append("highAt", highAt).append("params", new Document(params == null ? Map.of() : params))
                .append("filter", new Document(filter == null ? Map.of() : filter)).append("builtIn", builtIn)
                .append("updatedBy", updatedBy).append("updatedAt", updatedAt);
    }

    public static AnomalyRule from(Document d) {
        return new AnomalyRule(d.getString("_id"), d.getString("kind"), d.getString("name"), d.getBoolean("enabled", true),
                num(d.get("warnAt")), num(d.get("highAt")), map(d.get("params")), map(d.get("filter")),
                d.getBoolean("builtIn", false), d.getString("updatedBy"), d.getDate("updatedAt"));
    }

    private static Double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    private static Map<String, Object> map(Object o) {
        return o instanceof Document d ? new LinkedHashMap<>(d) : new LinkedHashMap<>();
    }
}
