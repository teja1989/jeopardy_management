package com.jeopardy.console.anomalies;

import com.jeopardy.console.common.ResourceNotFoundException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code anomaly_rules}: built-in rules are inserted once and never overwritten, so ADMIN edits survive restarts.
 * Every change is kept in {@code anomaly_rule_history} (who, when, before and after).
 */
@Repository
public class AnomalyRuleStore {

    private static final Pattern ID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,63}$");

    private final MongoCollection<Document> rules;
    private final MongoCollection<Document> history;

    public AnomalyRuleStore(MongoDatabase db) {
        this.rules = db.getCollection("anomaly_rules");
        this.history = db.getCollection("anomaly_rule_history");
    }

    public void seedDefaults() {
        for (AnomalyRule r : AnomalyRule.defaults()) {
            Document d = r.toDocument().append("updatedAt", new Date());
            rules.updateOne(Filters.eq("_id", r.ruleId()), new Document("$setOnInsert", d),
                    new com.mongodb.client.model.UpdateOptions().upsert(true));
        }
    }

    public List<AnomalyRule> all() {
        // Built-in rules in their defined order (orders first, then the pipeline), then custom rules by id
        List<String> order = AnomalyRule.defaults().stream().map(AnomalyRule::ruleId).toList();
        List<AnomalyRule> out = new ArrayList<>();
        rules.find().sort(Sorts.ascending("_id")).forEach(d -> out.add(AnomalyRule.from(d)));
        out.sort(java.util.Comparator.comparingInt((AnomalyRule r) -> {
            int i = order.indexOf(r.ruleId());
            return i < 0 ? Integer.MAX_VALUE : i;
        }));
        return out;
    }

    /** Validated save. Built-in rules keep their kind and id; custom rules must be CUSTOM_COUNT with a known filter. */
    public AnomalyRule save(AnomalyRule req, String actor) {
        if (req.ruleId() == null || !ID.matcher(req.ruleId()).matches()) {
            throw new IllegalArgumentException("ruleId must be 2-64 lowercase letters, digits or dashes");
        }
        Document existing = rules.find(Filters.eq("_id", req.ruleId())).first();
        boolean builtIn = existing != null && existing.getBoolean("builtIn", false);
        String kind = builtIn ? existing.getString("kind") : AnomalyRule.CUSTOM_COUNT;
        if (!builtIn && req.kind() != null && !AnomalyRule.CUSTOM_COUNT.equals(req.kind())) {
            throw new IllegalArgumentException("new rules count orders or items (kind CUSTOM_COUNT)");
        }
        if (req.warnAt() == null && req.highAt() == null) {
            throw new IllegalArgumentException("set a WARN or HIGH threshold");
        }
        if (req.warnAt() != null && req.highAt() != null && req.highAt() < req.warnAt()) {
            throw new IllegalArgumentException("HIGH must not be below WARN");
        }
        if ((req.warnAt() != null && req.warnAt() < 0) || (req.highAt() != null && req.highAt() < 0)) {
            throw new IllegalArgumentException("thresholds must not be negative");
        }
        Map<String, Object> filter = req.filter() == null ? Map.of() : req.filter();
        for (String k : filter.keySet()) {
            if (!AnomalyRule.FILTER_KEYS.contains(k)) {
                throw new IllegalArgumentException("unknown filter field '" + k + "'; allowed: " + AnomalyRule.FILTER_KEYS);
            }
            Object v = filter.get(k);
            if (!(v == null || v instanceof String || v instanceof Number || v instanceof Boolean)
                    || (v instanceof String str && str.length() > 128)) {
                throw new IllegalArgumentException("filter '" + k + "' must be a short text, number or true/false");
            }
        }
        if (!builtIn && filter.isEmpty()) {
            throw new IllegalArgumentException("a custom rule needs at least one filter");
        }
        // build the query now, so a bad value is refused here and not on every scan
        AnomalyDetectors.customFilter(filter, java.time.Instant.now());
        Map<String, Object> params = req.params() == null ? Map.of() : req.params();
        for (Object v : params.values()) {
            if (!(v instanceof Number n) || n.doubleValue() < 0 || n.doubleValue() > 100_000) {
                throw new IllegalArgumentException("parameters must be numbers between 0 and 100000");
            }
        }
        String name = req.name() == null || req.name().isBlank() ? req.ruleId() : req.name().trim();
        if (name.length() > 120) {
            throw new IllegalArgumentException("name is too long");
        }
        AnomalyRule saved = new AnomalyRule(req.ruleId(), kind, name, req.enabled(), req.warnAt(), req.highAt(),
                builtIn && params.isEmpty() ? AnomalyRule.from(existing).params() : params,
                builtIn ? Map.of() : filter, builtIn, actor, new Date());
        rules.replaceOne(Filters.eq("_id", saved.ruleId()), saved.toDocument(), new ReplaceOptions().upsert(true));
        history.insertOne(new Document("ruleId", saved.ruleId()).append("changedBy", actor).append("changedAt", new Date())
                .append("before", existing).append("after", saved.toDocument()));
        return saved;
    }

    public void delete(String ruleId, String actor) {
        Document existing = rules.find(Filters.eq("_id", ruleId)).first();
        if (existing == null) {
            throw new ResourceNotFoundException("Rule not found: " + ruleId);
        }
        if (existing.getBoolean("builtIn", false)) {
            throw new IllegalArgumentException("built-in rules can be disabled, not deleted");
        }
        rules.deleteOne(Filters.eq("_id", ruleId));
        history.insertOne(new Document("ruleId", ruleId).append("changedBy", actor).append("changedAt", new Date())
                .append("before", existing).append("after", null));
    }
}
