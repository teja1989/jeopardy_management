package com.jeopardy.console.analytics;

import com.jeopardy.console.anomalies.AnomalyDetectors;
import com.jeopardy.console.anomalies.AnomalyRule;
import com.jeopardy.console.anomalies.AnomalyRuleStore;
import com.jeopardy.console.journeys.JourneyScope;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Overview tiles (spec 005, FR-079), live from MongoDB. The big number counts customer orders (journeys); items
 * are the detail. An order is at risk, breached, stuck or in fallout when any of its records is. "At risk" means
 * warning or jeopardy and not yet breached, so the two tiles never overlap. Stuck and not-started use the same code
 * as the anomaly rules, so a tile and its rule always agree. Cached 15 s per filter: every signed-in user polls it.
 */
@Service
public class OverviewKpiService {

    public record Count(long orders, long items) {
    }

    public record RuleCount(String ruleId, String name, String severity, long total) {
    }

    public record Kpis(Instant generatedAt, Count inFlight, Count atRisk, Count breachedOpen, long breachedMilestones,
                       Count stuck, Count notStarted, Count inFallout, long openFallouts, List<RuleCount> rules) {
    }

    static final long CACHE_MS = 15_000;
    static final List<String> OPEN = List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED", "PAUSED");

    private final MongoCollection<Document> views;
    private final MongoCollection<Document> fallouts;
    private final MongoCollection<Document> anomalies;
    private final AnomalyDetectors detectors;
    private final AnomalyRuleStore rules;
    private final Clock clock;
    private final Map<String, Object[]> cache = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public OverviewKpiService(MongoDatabase db, AnomalyRuleStore rules) {
        this(db, rules, Clock.systemUTC());
    }

    OverviewKpiService(MongoDatabase db, AnomalyRuleStore rules, Clock clock) {
        this.views = db.getCollection("entity_views");
        this.fallouts = db.getCollection("fallouts");
        this.anomalies = db.getCollection("anomalies");
        this.detectors = new AnomalyDetectors(db);
        this.rules = rules;
        this.clock = clock;
    }

    public Kpis kpis(Instant from, Instant to, String orderFamily, String orderType, String itemType, String accountType,
                     String channel, String region, JourneyScope scope) {
        String key = String.join("|", String.valueOf(from), String.valueOf(to), String.valueOf(orderFamily),
                String.valueOf(orderType), String.valueOf(itemType), String.valueOf(accountType), String.valueOf(channel),
                String.valueOf(region), String.valueOf(scope));
        long now = clock.millis();
        Object[] hit = cache.get(key);
        if (hit != null && now - (long) hit[0] < CACHE_MS) {
            return (Kpis) hit[1];
        }
        Kpis k = compute(LiveAnalytics.entityFilter(from, to, orderFamily, orderType, itemType, accountType, channel, region,
                null, Map.of(), scope), Instant.ofEpochMilli(now));
        if (cache.size() > 500) {
            cache.clear();
        }
        cache.put(key, new Object[]{now, k});
        return k;
    }

    Kpis compute(Bson base, Instant now) {
        Bson open = Filters.and(base, Filters.eq("closedAt", null), Filters.in("status", OPEN));
        Document item = cond(new Document("$eq", List.of("$entityLevel", "ORDER_ITEM")));
        Document breached = new Document("$or", List.of(new Document("$eq", List.of("$breachedOpen", true)),
                new Document("$eq", List.of("$status", "BREACHED"))));
        Document risk = new Document("$and", List.of(new Document("$in", List.of("$status", List.of("WARNING", "JEOPARDY"))),
                new Document("$ne", List.of("$breachedOpen", true))));
        Document fallout = new Document("$or", List.of(new Document("$eq", List.of("$hasActiveFallout", true)),
                new Document("$eq", List.of("$status", "IN_FALLOUT"))));
        long[] t = new long[8];
        for (Document g : views.aggregate(List.of(Aggregates.match(open),
                Aggregates.group("$journeyKey",
                        Accumulators.sum("items", item),
                        Accumulators.max("risk", cond(risk)), Accumulators.sum("riskItems", both(risk, item)),
                        Accumulators.max("breached", cond(breached)), Accumulators.sum("breachedItems", both(breached, item)),
                        Accumulators.max("fallout", cond(fallout)), Accumulators.sum("falloutItems", both(fallout, item))))).allowDiskUse(true)) {
            t[0]++;
            t[1] += n(g, "items");
            t[2] += n(g, "risk");
            t[3] += n(g, "riskItems");
            t[4] += n(g, "breached");
            t[5] += n(g, "breachedItems");
            t[6] += n(g, "fallout");
            t[7] += n(g, "falloutItems");
        }
        long breachedMilestones = 0;
        for (Document g : views.aggregate(List.of(Aggregates.match(Filters.and(open, Filters.or(Filters.eq("breachedOpen", true),
                        Filters.eq("milestones.status", "BREACHED")))), Aggregates.unwind("$milestones"),
                Aggregates.match(Filters.or(Filters.eq("milestones.slaOutcome", "BREACHED_OPEN"), Filters.eq("milestones.status", "BREACHED"))),
                Aggregates.count("n")))) {
            breachedMilestones = n(g, "n");
        }

        Map<String, AnomalyRule> byKind = new LinkedHashMap<>();
        List<RuleCount> custom = new ArrayList<>();
        for (AnomalyRule r : rules.all()) {
            byKind.putIfAbsent(r.kind(), r);
        }
        Count stuck = new Count(0, 0);
        AnomalyRule stuckRule = byKind.get(AnomalyRule.STUCK_IN_MILESTONE);
        Instant wm = detectors.watermark();
        if (stuckRule != null && stuckRule.enabled() && wm != null) {
            stuck = count(detectors.stuckEntities(stuckRule, wm, base));
        }
        Count notStarted = new Count(0, 0);
        AnomalyRule ns = byKind.get(AnomalyRule.NOT_STARTED);
        if (ns != null && ns.enabled()) {
            List<Document> docs = new ArrayList<>();
            views.find(Filters.and(base, AnomalyDetectors.notStartedFilter(ns, now)))
                    .projection(new Document("journeyKey", 1).append("entityLevel", 1)).limit(10_000).into(docs);
            notStarted = count(docs);
        }
        for (Document a : anomalies.find(Filters.and(Filters.in("status", List.of("OPEN", "ACKNOWLEDGED")),
                Filters.eq("kind", AnomalyRule.CUSTOM_COUNT)))) {
            custom.add(new RuleCount(a.getString("ruleId"), a.getString("name"), a.getString("severity"), n(a, "total")));
        }
        long openFallouts = fallouts.countDocuments(Filters.eq("status", "OPEN"));
        return new Kpis(now, new Count(t[0], t[1]), new Count(t[2], t[3]), new Count(t[4], t[5]), breachedMilestones,
                stuck, notStarted, new Count(t[6], t[7]), openFallouts, custom);
    }

    private static Count count(List<Document> docs) {
        Set<String> orders = new HashSet<>();
        long items = 0;
        for (Document d : docs) {
            orders.add(d.getString("journeyKey") != null ? d.getString("journeyKey") : d.getString("_id"));
            items += "ORDER_ITEM".equals(d.getString("entityLevel")) ? 1 : 0;
        }
        return new Count(orders.size(), items);
    }

    private static Document cond(Document test) {
        return new Document("$cond", List.of(test, 1, 0));
    }

    private static Document both(Document a, Document itemCond) {
        return new Document("$multiply", List.of(cond(a), itemCond));
    }

    private static long n(Document d, String k) {
        Object v = d.get(k);
        return v instanceof Number num ? num.longValue() : 0L;
    }
}
