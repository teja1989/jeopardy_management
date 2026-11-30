package com.jeopardy.console.replay;

import com.jeopardy.console.common.ResourceNotFoundException;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.store.ConfigStore;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The order timeline and the "why" panel (spec 006, FR-012): the entity's stored events in event-time order with
 * the effects each had, and for every milestone the event that started and completed it, its deadlines, where they
 * came from, and in plain words why it is where it is.
 */
@Service
public class ExplainService {

    private final MongoCollection<Document> views;
    private final MongoCollection<Document> events;
    private final ConfigStore configs;

    public ExplainService(MongoDatabase db) {
        this.views = db.getCollection("entity_views");
        this.events = db.getCollection("journey_events");
        this.configs = new ConfigStore(db);
    }

    public Map<String, Object> explain(String entityKey) {
        Document view = views.find(Filters.eq("_id", entityKey)).first();
        if (view == null) {
            throw new ResourceNotFoundException("No tracked order or item " + entityKey);
        }
        List<Map<String, Object>> timeline = new ArrayList<>();
        Map<String, String> startedBy = new LinkedHashMap<>();
        Map<String, String> completedBy = new LinkedHashMap<>();
        for (Document e : events.find(Filters.eq("entityKey", entityKey)).sort(Sorts.ascending("eventTime", "_id")).limit(2000)) {
            Document ev = e.get("event", Document.class);
            List<Document> effects = new ArrayList<>();
            for (Document f : e.getList("effects", Document.class, List.of())) {
                if (!entityKey.equals(f.getString("entityKey"))) {
                    continue;
                }
                effects.add(f);
                String ms = f.getString("milestoneId");
                if (ms != null && "IN_PROGRESS".equals(f.getString("milestoneStatus"))) {
                    startedBy.putIfAbsent(ms, e.getString("_id"));
                }
                if (ms != null && "COMPLETED".equals(f.getString("milestoneStatus"))) {
                    startedBy.putIfAbsent(ms, e.getString("_id"));
                    completedBy.put(ms, e.getString("_id"));
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("eventId", e.getString("_id"));
            row.put("eventTime", e.getDate("eventTime").toInstant());
            row.put("receivedAt", e.getDate("receivedAt") == null ? null : e.getDate("receivedAt").toInstant());
            row.put("type", e.getString("type"));
            row.put("sourceTopic", ev == null ? null : ev.getString("sourceTopic"));
            row.put("effects", effects);
            timeline.add(row);
        }

        CompiledBlueprintRegistry.BlueprintSpec bp = null;
        if (view.getString("blueprintId") != null) {
            try {
                bp = configs.buildRegistry().getExactBlueprintVersion(view.getString("blueprintId"), view.getInteger("blueprintVersion", 1));
            } catch (RuntimeException ignored) {
                // no published config: explain without the workflow details
            }
        }
        Map<String, Object> attrs = view.get("attributes", Document.class) == null ? Map.of() : view.get("attributes", Document.class);
        List<Map<String, Object>> milestones = new ArrayList<>();
        for (Document m : view.getList("milestones", Document.class, List.of())) {
            String id = m.getString("milestoneId");
            CompiledBlueprintRegistry.StepSpec step = null;
            if (bp != null) {
                for (CompiledBlueprintRegistry.StepSpec s : bp.getSteps()) {
                    if (s.getStepId().equals(id)) {
                        step = s;
                    }
                }
            }
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("milestoneId", id);
            w.put("displayName", m.getString("displayName"));
            w.put("status", m.getString("status"));
            w.put("startedAt", inst(m.getDate("startedAt")));
            w.put("completedAt", inst(m.getDate("completedAt")));
            w.put("warningAt", inst(m.getDate("slaWarningAt")));
            w.put("jeopardyAt", inst(m.getDate("slaJeopardyAt")));
            w.put("breachAt", inst(m.getDate("slaBreachAt")));
            w.put("startedBy", startedBy.get(id));
            w.put("completedBy", completedBy.get(id));
            w.put("dependsOn", step == null ? List.of() : step.getDependsOn());
            w.put("slaSource", step == null || step.getEffectiveSla() == null ? null : slaSource(step.getEffectiveSla()));
            w.put("why", why(m, step, view, attrs, startedBy.get(id), completedBy.get(id)));
            milestones.add(w);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entityKey", entityKey);
        out.put("journeyKey", view.getString("journeyKey"));
        out.put("status", view.getString("status"));
        out.put("workflow", view.getString("blueprintId") == null ? null : view.getString("blueprintId") + " v" + view.getInteger("blueprintVersion"));
        out.put("whyNoWorkflow", view.getString("blueprintId") == null
                ? "No published workflow matches order type " + view.getString("orderType") + " and item type " + view.getString("itemType")
                : null);
        out.put("milestones", milestones);
        out.put("timeline", timeline);
        return out;
    }

    static String slaSource(CompiledBlueprintRegistry.SlaSpec sla) {
        String mode = sla.getMode() == null ? "STATIC" : sla.getMode();
        return mode.startsWith("ML") ? "Predicted by model " + sla.getModelId() + " (fallback " + dur(sla.getExpectedMs()) + " expected)"
                : "Static: warning " + dur(sla.getWarningMs()) + " after start";
    }

    static String why(Document m, CompiledBlueprintRegistry.StepSpec step, Document view, Map<String, Object> attrs,
                      String startedBy, String completedBy) {
        String status = m.getString("status");
        Date breachAt = m.getDate("slaBreachAt");
        Date completed = m.getDate("completedAt");
        return switch (status == null ? "PENDING" : status) {
            case "COMPLETED" -> breachAt != null && completed != null && completed.after(breachAt)
                    ? "Completed by " + completedBy + ", " + dur(completed.getTime() - breachAt.getTime()) + " after its breach deadline"
                    : "Completed by " + completedBy + (breachAt != null ? ", within its SLA" : "");
            case "BREACHED" -> "Breached: no completion event by its deadline " + inst(breachAt) + " (started by " + startedBy + ")";
            case "WARNING", "JEOPARDY" -> "Running late: " + status.toLowerCase() + " threshold passed; breach at " + inst(breachAt);
            case "IN_PROGRESS" -> "Started by " + startedBy + "; waiting for its completion event"
                    + (breachAt != null ? " (breach at " + inst(breachAt) + ")" : "");
            case "IN_FALLOUT" -> "Blocked by a fallout; see the work queue";
            case "CANCELLED", "SKIPPED" -> "Not needed (" + status.toLowerCase() + ")";
            default -> pendingWhy(step, view, attrs);
        };
    }

    private static String pendingWhy(CompiledBlueprintRegistry.StepSpec step, Document view, Map<String, Object> attrs) {
        if (step != null && step.isTerminalMilestone() && attrs.get("pending_close_event") != null) {
            return "Close requested by " + attrs.get("pending_close_event") + "; held until the steps it depends on complete ("
                    + String.join(", ", step.getDependsOn()) + ")";
        }
        if (step != null && step.getDependsOn() != null && !step.getDependsOn().isEmpty()) {
            List<String> open = new ArrayList<>();
            for (Document other : view.getList("milestones", Document.class, List.of())) {
                if (step.getDependsOn().contains(other.getString("milestoneId")) && !"COMPLETED".equals(other.getString("status"))) {
                    open.add(other.getString("displayName"));
                }
            }
            if (!open.isEmpty()) {
                return "Waiting for " + String.join(", ", open);
            }
        }
        return "Waiting for its start event";
    }

    private static Object inst(Date d) {
        return d == null ? null : d.toInstant();
    }

    static String dur(long ms) {
        Duration d = Duration.ofMillis(Math.abs(ms));
        if (d.toDays() > 0) {
            return d.toDays() + "d " + d.toHoursPart() + "h";
        }
        if (d.toHours() > 0) {
            return d.toHours() + "h " + d.toMinutesPart() + "m";
        }
        return d.toMinutes() > 0 ? d.toMinutes() + "m" : d.toSeconds() + "s";
    }
}
