package com.jeopardy.engine.store.engine;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.EntityMutation;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code jeopardy_cases}: one case per alerted milestone (or entity), open until the milestone completes or the
 * entity closes (spec 004, FR-023). Written in the journey's transaction.
 */
public final class CaseStore {

    public static final String COLLECTION = "jeopardy_cases";
    private static final Map<String, Integer> RANK = Map.of("NONE", 0, "WARNING", 1, "JEOPARDY", 2, "BREACHED", 3);
    private static final Set<String> MILESTONE_DONE = Set.of("COMPLETED", "CANCELLED");

    private final MongoCollection<Document> cases;

    public CaseStore(MongoDatabase db) {
        this.cases = db.getCollection(COLLECTION);
    }

    public void apply(ClientSession session, String journeyKey, List<EntityMutation> mutations, Date now) {
        for (EntityMutation m : mutations) {
            if (m.isHasJeopardyAlert() && m.getCaseId() != null) {
                open(session, journeyKey, m, now);
            }
            if (m.getMilestoneId() != null && MILESTONE_DONE.contains(m.getMilestoneStatus())) {
                // a breach decided by a late completion (004/FR-046) is recorded for audit and closed at once
                boolean late = JourneyEngine.REASON_COMPLETED_AFTER_BREACH.equals(m.getAlertReasonCode());
                close(session, Filters.and(Filters.eq("_id", "CASE-" + m.getEntityKey() + "-" + m.getMilestoneId()),
                        Filters.eq("status", "OPEN")), now, late ? JourneyEngine.REASON_COMPLETED_AFTER_BREACH : "MILESTONE_DONE");
            }
            if (m.getClosedAtMs() != null) {
                close(session, Filters.and(Filters.eq("journeyKey", journeyKey), Filters.eq("entityKey", m.getEntityKey()),
                        Filters.eq("status", "OPEN")), now, "ENTITY_CLOSED");
            }
        }
    }

    private void open(ClientSession session, String journeyKey, EntityMutation m, Date now) {
        String severity = JourneyEngine.REASON_COMPLETED_AFTER_BREACH.equals(m.getAlertReasonCode()) ? "BREACHED"
                : RANK.containsKey(m.getMilestoneStatus()) ? m.getMilestoneStatus()
                : (m.getJeopardySeverity() == null ? "JEOPARDY" : m.getJeopardySeverity());
        Document existing = cases.find(session, Filters.eq("_id", m.getCaseId())).first();
        if (existing != null && rank(existing.getString("severity")) > rank(severity)) {
            severity = existing.getString("severity"); // severity only escalates
        }
        cases.updateOne(session, Filters.eq("_id", m.getCaseId()), Updates.combine(
                Updates.setOnInsert("openedAt", now),
                Updates.set("journeyKey", journeyKey),
                Updates.set("entityKey", m.getEntityKey()),
                Updates.set("milestoneId", m.getMilestoneId()),
                Updates.set("templateId", m.getTemplateId()),
                Updates.set("status", "OPEN"),
                Updates.set("severity", severity),
                Updates.set("reason", m.getAlertReasonCode()),
                Updates.set("message", m.getAlertMessage()),
                Updates.set("paged", m.shouldPage()),
                Updates.set("customerId", m.getCustomerId()),
                Updates.set("orderType", m.getOrderType()),
                Updates.set("updatedAt", now),
                Updates.unset("closedAt")), new UpdateOptions().upsert(true));
    }

    private void close(ClientSession session, org.bson.conversions.Bson filter, Date now, String reason) {
        cases.updateMany(session, filter, Updates.combine(Updates.set("status", "CLOSED"), Updates.set("closedAt", now),
                Updates.set("closeReason", reason), Updates.set("updatedAt", now)));
    }

    private static int rank(String severity) {
        return RANK.getOrDefault(severity, 0);
    }
}
