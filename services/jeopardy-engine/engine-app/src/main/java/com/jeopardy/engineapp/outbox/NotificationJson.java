package com.jeopardy.engineapp.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.core.model.EntityMutation;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The notification payloads on {@code jeopardy.notifications.v1} (spec 004, FR-032). Field for field the JSON Flink
 * sent to {@code jeopardy.ui.updates} and {@code jeopardy.alerts.out} ({@code KafkaJsonSerializationSchemas} at
 * {@code 75c52f1}), so the console's existing reader works unchanged. Paging alerts are told apart by
 * {@code opsAlert = true}: a live update about an alerting milestone also has {@code eventType = JEOPARDY_ALERT}
 * (its delta type), exactly as Flink sent it.
 */
public final class NotificationJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NotificationJson() {
    }

    /** The live-update delta (~300 bytes) for every mutation. */
    public static String uiUpdate(EntityMutation m, long nowMs) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventType", nonBlank(m.getDeltaEventType(), "ENTITY_UPDATED"));
        p.put("customerId", m.getCustomerId());
        p.put("entityKey", m.getEntityKey());
        p.put("journeyId", m.getJourneyId());
        p.put("orderFamily", m.getOrderFamily());
        p.put("orderType", m.getOrderType());
        p.put("status", m.getEntityStatus());
        p.put("jeopardySeverity", nonBlank(m.getJeopardySeverity(), "NONE"));
        p.put("severity", nonBlank(m.getJeopardySeverity(), "NONE"));
        p.put("hasActiveFallout", m.isHasActiveFallout());
        p.put("milestoneId", m.getMilestoneId());
        p.put("templateId", m.getTemplateId());
        p.put("displayName", m.getDisplayName());
        p.put("milestoneStatus", m.getMilestoneStatus());
        p.put("falloutId", m.getFalloutId());
        p.put("falloutStatus", m.getFalloutStatus());
        p.put("timestamp", Instant.ofEpochMilli(timestamp(m, nowMs)).toString());
        return write(p);
    }

    /** The operational alert, only for mutations that should page ({@link EntityMutation#shouldPage()}). */
    public static String alert(EntityMutation m, long nowMs) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventType", "JEOPARDY_ALERT");
        p.put("opsAlert", true);
        p.put("caseId", m.getCaseId());
        p.put("customerId", m.getCustomerId());
        p.put("entityKey", m.getEntityKey());
        p.put("journeyId", m.getJourneyId());
        p.put("orderFamily", m.getOrderFamily());
        p.put("orderType", m.getOrderType());
        p.put("status", m.getEntityStatus());
        p.put("jeopardySeverity", nonBlank(m.getJeopardySeverity(), "JEOPARDY"));
        p.put("severity", nonBlank(m.getJeopardySeverity(), "JEOPARDY"));
        p.put("milestoneId", m.getMilestoneId());
        p.put("templateId", m.getTemplateId());
        p.put("displayName", m.getDisplayName());
        p.put("milestoneStatus", m.getMilestoneStatus());
        p.put("hasActiveFallout", m.isHasActiveFallout());
        p.put("falloutId", m.getFalloutId());
        p.put("assignedQueue", m.getAssignedQueue());
        p.put("alertReasonCode", m.getAlertReasonCode());
        p.put("alertMessage", m.getAlertMessage());
        p.put("breachProbability", m.getBreachProbability());
        p.put("timestamp", Instant.ofEpochMilli(timestamp(m, nowMs)).toString());
        return write(p);
    }

    private static long timestamp(EntityMutation m, long nowMs) {
        return m.getLastEventTimeMs() > 0 ? m.getLastEventTimeMs() : nowMs;
    }

    private static String write(Map<String, Object> p) {
        try {
            return MAPPER.writeValueAsString(p);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
