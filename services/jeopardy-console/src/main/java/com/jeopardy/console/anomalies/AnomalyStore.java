package com.jeopardy.console.anomalies;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * {@code anomalies}: at most one open anomaly per rule (unique partial index on {@code activeRuleId}), updated while
 * the rule keeps firing and resolved when it clears (spec 005, FR-073). Resolved anomalies expire after 90 days.
 */
@Repository
public class AnomalyStore {

    static final List<String> OPEN = List.of("OPEN", "ACKNOWLEDGED");

    private final MongoCollection<Document> anomalies;

    public AnomalyStore(MongoDatabase db) {
        this.anomalies = db.getCollection("anomalies");
    }

    public Optional<Document> open(String ruleId) {
        return Optional.ofNullable(anomalies.find(Filters.eq("activeRuleId", ruleId)).first());
    }

    /** @return the anomaly as stored, and whether it was newly opened */
    public Document upsert(AnomalyDetectors.Finding f, Instant now) {
        List<Document> subjects = new ArrayList<>();
        f.subjects().forEach(s -> subjects.add(new Document("type", s.type()).append("key", s.key()).append("detail", s.detail())));
        Document current = open(f.rule().ruleId()).orElse(null);
        if (current == null) {
            Document d = new Document("_id", f.rule().ruleId() + ":" + now.toEpochMilli()).append("activeRuleId", f.rule().ruleId())
                    .append("ruleId", f.rule().ruleId()).append("kind", f.rule().kind()).append("name", f.rule().name())
                    .append("severity", f.severity()).append("peakSeverity", f.severity()).append("measure", f.measure())
                    .append("unit", f.rule().unit()).append("total", f.total()).append("subjects", subjects)
                    .append("detail", f.detail()).append("status", "OPEN").append("openedAt", Date.from(now))
                    .append("lastSeenAt", Date.from(now));
            try {
                anomalies.insertOne(d);
                return d.append("_new", true);
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                current = open(f.rule().ruleId()).orElseThrow();
            }
        }
        String peak = "HIGH".equals(current.getString("peakSeverity")) || "HIGH".equals(f.severity()) ? "HIGH" : f.severity();
        anomalies.updateOne(Filters.eq("_id", current.getString("_id")), Updates.combine(
                Updates.set("severity", f.severity()), Updates.set("peakSeverity", peak), Updates.set("measure", f.measure()),
                Updates.set("total", f.total()), Updates.set("subjects", subjects), Updates.set("detail", f.detail()),
                Updates.set("name", f.rule().name()), Updates.set("lastSeenAt", Date.from(now))));
        return anomalies.find(Filters.eq("_id", current.getString("_id"))).first();
    }

    public void markPaged(String id, Instant now) {
        anomalies.updateOne(Filters.eq("_id", id), Updates.set("pagedAt", Date.from(now)));
    }

    /** @return true when an open anomaly was resolved */
    public boolean resolve(String ruleId, Instant now) {
        return anomalies.updateOne(Filters.eq("activeRuleId", ruleId), Updates.combine(Updates.set("status", "RESOLVED"),
                Updates.set("resolvedAt", Date.from(now)), Updates.unset("activeRuleId"))).getModifiedCount() > 0;
    }

    public List<Document> list(boolean openOnly, int limit) {
        List<Document> out = new ArrayList<>();
        anomalies.find(openOnly ? Filters.in("status", OPEN) : new Document()).sort(Sorts.descending("lastSeenAt"))
                .limit(Math.max(1, Math.min(200, limit))).into(out);
        out.sort((a, b) -> Integer.compare(rank(b), rank(a)));
        return out;
    }

    private static int rank(Document d) {
        return ("HIGH".equals(d.getString("severity")) ? 2 : 1) * (OPEN.contains(d.getString("status")) ? 10 : 1);
    }

    public Document get(String id) {
        return anomalies.find(Filters.eq("_id", id)).first();
    }

    public Optional<Document> acknowledge(String id, String actor, Instant now) {
        anomalies.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("status", "OPEN")), Updates.combine(
                Updates.set("status", "ACKNOWLEDGED"), Updates.set("acknowledgedBy", actor), Updates.set("acknowledgedAt", Date.from(now))));
        return Optional.ofNullable(anomalies.find(Filters.eq("_id", id)).first());
    }
}
