package com.jeopardy.engine.store.analytics;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.EntityMutation;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Rows of {@code milestone_telemetry} and {@code fallout_events} from an engine mutation (spec 005, FR-062), field for
 * field as Flink's {@code BatchedClickHouseSink} wrote them ({@code 75c52f1}), so the dashboards' tables and
 * materialized views are unchanged. One difference: {@code assigned_queue} is the fallout's routed team when known
 * (004/FR-021), which is what the work queue and MTTR per team use.
 */
public final class AnalyticsRows {

    private AnalyticsRows() {
    }

    /** Null when the mutation carries no milestone telemetry. */
    public static Map<String, Object> milestone(EntityMutation m, long nowMs) {
        if (m == null || !m.isEmitTelemetry() || blank(m.getMilestoneId())) {
            return null;
        }
        long ts = m.getLastEventTimeMs() > 0 ? m.getLastEventTimeMs() : nowMs;
        // 004/FR-047: one row per breach, the row where it was decided (the breach timer, or a completion that came after
        // the deadline), and only for this milestone: never the order's severity, which a sibling milestone may have set
        boolean breached = m.isHasJeopardyAlert() && ("SLA_BREACHED".equals(m.getAlertReasonCode())
                || JourneyEngine.REASON_COMPLETED_AFTER_BREACH.equals(m.getAlertReasonCode()));
        String outcome = !m.isMilestoneBreached() && !"BREACHED".equalsIgnoreCase(m.getMilestoneStatus()) ? "NONE"
                : "COMPLETED".equalsIgnoreCase(m.getMilestoneStatus()) ? "COMPLETED_LATE" : "OPEN";
        long lateBy = "COMPLETED_LATE".equals(outcome) && m.getCompletedAtMs() != null && m.getSlaBreachAtMs() != null
                ? Math.max(0L, m.getCompletedAtMs() - m.getSlaBreachAtMs()) : 0L;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_time", ClickHouseHttp.dateTime64(ts));
        row.put("entity_key", safe(m.getEntityKey()));
        row.put("entity_level", nonBlank(m.getEntityLevel(), "ORDER"));
        row.put("order_family", nonBlank(m.getOrderFamily(), "UNKNOWN"));
        row.put("order_type", nonBlank(m.getOrderType(), "UNKNOWN"));
        row.put("item_type", safe(m.getItemType()));
        row.put("account_type", safe(m.getAccountType()));
        row.put("channel", safe(m.getChannel()));
        row.put("region", safe(m.getRegion()));
        row.put("journey_role", nonBlank(m.getJourneyRole(), "CUSTOMER"));
        row.put("anchor_order_id", safe(m.getAnchorOrderId()));
        row.put("domain", nonBlank(m.getDomain(), "GENERAL"));
        row.put("template_id", nonBlank(m.getTemplateId(), m.getMilestoneId()));
        row.put("milestone_id", safe(m.getMilestoneId()));
        row.put("display_name", nonBlank(m.getDisplayName(), m.getMilestoneId()));
        row.put("status", nonBlank(m.getMilestoneStatus(), "IN_PROGRESS"));
        row.put("jeopardy_severity", nonBlank(m.getJeopardySeverity(), "NONE"));
        row.put("error_code", safe(m.getLastErrorCode()));
        row.put("has_fallout", m.isHasActiveFallout() || m.isHasFalloutUpdate() ? 1 : 0);
        row.put("retry_count", Math.max(0, m.getRetryCount()));
        row.put("duration_ms", Math.max(0L, m.getDurationMs()));
        row.put("sla_hard_max_ms", m.getHardMaxMs() != null ? Math.max(0L, m.getHardMaxMs()) : 0L);
        row.put("is_breached", breached ? 1 : 0);
        row.put("is_completed", "COMPLETED".equalsIgnoreCase(m.getMilestoneStatus()) ? 1 : 0);
        row.put("breach_outcome", outcome);
        row.put("late_by_ms", lateBy);
        row.put("dimensions", m.getAttributes() != null ? m.getAttributes() : Collections.emptyMap());
        return row;
    }

    /** Null when the mutation carries no fallout update. {@code team}: the routed team, when known. */
    public static Map<String, Object> fallout(EntityMutation m, String team, long nowMs) {
        if (m == null || !m.isHasFalloutUpdate() || blank(m.getFalloutId())) {
            return null;
        }
        long ts = m.getLastEventTimeMs() > 0 ? m.getLastEventTimeMs() : nowMs;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("fallout_id", safe(m.getFalloutId()));
        row.put("event_time", ClickHouseHttp.dateTime64(ts));
        row.put("entity_key", safe(m.getEntityKey()));
        row.put("order_family", nonBlank(m.getOrderFamily(), "UNKNOWN"));
        row.put("order_type", nonBlank(m.getOrderType(), "UNKNOWN"));
        row.put("account_type", safe(m.getAccountType()));
        row.put("template_id", safe(m.getTemplateId()));
        row.put("milestone_id", safe(m.getMilestoneId()));
        row.put("error_code", safe(m.getLastErrorCode()));
        row.put("assigned_queue", nonBlank(team, nonBlank(m.getAssignedQueue(), "UNASSIGNED")));
        row.put("journey_role", nonBlank(m.getJourneyRole(), "CUSTOMER"));
        row.put("anchor_order_id", safe(m.getAnchorOrderId()));
        row.put("fallout_status", nonBlank(m.getFalloutStatus(), "OPEN"));
        row.put("mttr_ms", Math.max(0L, m.getFalloutMttrMs()));
        row.put("dimensions", m.getAttributes() != null ? m.getAttributes() : Collections.emptyMap());
        return row;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String nonBlank(String s, String fallback) {
        return blank(s) ? (fallback == null ? "" : fallback) : s;
    }
}
