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
 * The Overview tiles (spec 005, FR-079, FR-082), live from MongoDB. The big number counts customer orders (journeys);
 * items are the detail. Every open order is in exactly one health (004/FR-049): On track, At risk or Breached, the
 * worst of its records, so the three tiles add up to In flight. An order that missed an SLA anywhere (a step or
 * item finished late) stays Breached while it runs: it is in progress with its SLA breached. Orders with nothing started yet are counted apart.
 * A fallout is not a health: "Fallouts open" counts orders with an open fallout whatever their health. Completed and
 * SLA attainment are over the orders placed in the period that have finished. Stuck uses the same code as the anomaly
 * rule, so a tile and its rule always agree. Cached 15 s per filter: every signed-in user polls it.
 */
@Service
public class OverviewKpiService {

    public record Count(long orders, long items) {
    }

    public record RuleCount(String ruleId, String name, String severity, long total) {
    }

    /**
     * @param slaAttainmentPct of the completed orders, the share with no milestone past its deadline; null when none
     *                         completed
     */
    public record Kpis(Instant generatedAt, Count inFlight, Count onTrack, Count atRisk, Count breached,
                       long breachedMilestones, Count stuck, Count notStarted, Count completed, long completedOnTime,
                       Double slaAttainmentPct, Count inFallout, List<RuleCount> rules) {
    }

    static final long CACHE_MS = 15_000;
    public static final List<String> OPEN_STATUSES = List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED", "PAUSED");
    static final List<String> OPEN = OPEN_STATUSES;

    private final MongoCollection<Document> views;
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
        Document isOpen = new Document("$and", List.of(new Document("$eq", java.util.Arrays.asList(new Document("$ifNull", java.util.Arrays.asList("$closedAt", null)), null)),
                new Document("$in", List.of("$status", OPEN))));
        Document item = cond(new Document("$eq", List.of("$entityLevel", "ORDER_ITEM")));
        Document rank = rank(health());
        // an order that missed an SLA anywhere (an item or step finished late) stays breached while it runs
        Document missed = new Document("$eq", List.of("$breachedLate", true));
        Document openRank = new Document("$cond", List.of(isOpen, rank, new Document("$cond", List.of(missed, 3, -1))));
        Document fallout = new Document("$and", List.of(isOpen, new Document("$or", List.of(
                new Document("$eq", List.of("$hasActiveFallout", true)), new Document("$eq", List.of("$status", "IN_FALLOUT"))))));
        Document late = new Document("$or", List.of(new Document("$eq", List.of("$breachedLate", true)),
                new Document("$eq", List.of("$breachedOpen", true))));
        // t: 0 in flight, 1 on track, 2 at risk, 3 breached, 4 not started, 5 completed, 6 completed on time, 7 fallout
        long[] orders = new long[8];
        long[] items = new long[8];
        for (Document g : views.aggregate(List.of(Aggregates.match(base),
                Aggregates.group("$journeyKey",
                        Accumulators.max("rank", openRank),
                        Accumulators.sum("open", cond(isOpen)),
                        Accumulators.sum("done", cond(new Document("$eq", List.of("$status", "COMPLETED")))),
                        Accumulators.max("late", cond(late)),
                        Accumulators.max("fallout", cond(fallout)),
                        Accumulators.sum("falloutItems", both(fallout, item)),
                        Accumulators.sum("openItems", both(isOpen, item)),
                        Accumulators.sum("doneItems", both(new Document("$eq", List.of("$status", "COMPLETED")), item))))).allowDiskUse(true)) {
            if (n(g, "open") > 0) {
                int r = (int) n(g, "rank");
                int slot = r == 3 ? 3 : r == 2 ? 2 : r == 1 ? 1 : 4;
                orders[slot]++;
                if (slot != 4) {
                    orders[0]++;
                }
                // a tile's items are the open items of the orders in that tile, so "orders · items" always agree
                items[slot] += n(g, "openItems");
                if (slot != 4) {
                    items[0] += n(g, "openItems");
                }
                if (n(g, "fallout") > 0) {
                    orders[7]++;
                    items[7] += n(g, "falloutItems");
                }
            } else if (n(g, "done") > 0) {
                orders[5]++;
                items[5] += n(g, "doneItems");
                if (n(g, "late") == 0) {
                    orders[6]++;
                }
            }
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
        for (Document a : anomalies.find(Filters.and(Filters.in("status", List.of("OPEN", "ACKNOWLEDGED")),
                Filters.eq("kind", AnomalyRule.CUSTOM_COUNT)))) {
            custom.add(new RuleCount(a.getString("ruleId"), a.getString("name"), a.getString("severity"), n(a, "total")));
        }
        Double attainment = orders[5] == 0 ? null : Math.round(1000.0 * orders[6] / orders[5]) / 10.0;
        return new Kpis(now, c(orders, items, 0), c(orders, items, 1), c(orders, items, 2), c(orders, items, 3),
                breachedMilestones, stuck, c(orders, items, 4), c(orders, items, 5), orders[6], attainment,
                c(orders, items, 7), custom);
    }

    private static Count c(long[] orders, long[] items, int i) {
        return new Count(orders[i], items[i]);
    }

    /**
     * 004/FR-049: the record's stored health; for a view stored before it existed, the same rule from its status
     * (fallout ignored).
     */
    static Document health() {
        Document fallback = new Document("$switch", new Document("branches", List.of(
                branch(new Document("$eq", List.of("$status", "COMPLETED")), "COMPLETED"),
                branch(new Document("$or", List.of(new Document("$eq", List.of("$breachedOpen", true)),
                        new Document("$eq", List.of("$breachedLate", true)),
                        new Document("$eq", List.of("$status", "BREACHED")))), "BREACHED"),
                branch(new Document("$in", List.of("$status", List.of("WARNING", "JEOPARDY"))), "AT_RISK"),
                branch(new Document("$eq", List.of("$status", "CANCELLED")), "SKIPPED")))
                .append("default", "ON_TRACK"));
        return new Document("$ifNull", List.of("$health", fallback));
    }

    /** BREACHED 3, AT_RISK 2, ON_TRACK 1, anything else (not started) 0: an order is its worst record. */
    static Document rank(Document health) {
        return new Document("$switch", new Document("branches", List.of(
                branch(new Document("$eq", List.of(health, "BREACHED")), 3),
                branch(new Document("$eq", List.of(health, "AT_RISK")), 2),
                branch(new Document("$eq", List.of(health, "ON_TRACK")), 1))).append("default", 0));
    }

    private static Document branch(Document test, Object then) {
        return new Document("case", test).append("then", then);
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
