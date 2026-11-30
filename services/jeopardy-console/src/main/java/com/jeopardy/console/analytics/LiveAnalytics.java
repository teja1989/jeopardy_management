package com.jeopardy.console.analytics;

import com.jeopardy.console.journeys.JourneyScope;
import com.jeopardy.console.journeys.WorkflowCatalog;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The live (current state) side of analytics on MongoDB (spec 005, FR-063): what the old API read from Postgres
 * ({@code tracked_entities}, {@code entity_fallouts}). History, durations and trends stay on ClickHouse.
 */
@Component
public class LiveAnalytics {

    static final List<String> OPEN = List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED");
    /** At risk = warning or jeopardy and not breached (spec 005, FR-079): breached is counted on its own, never twice. */
    static final List<String> RISK_STATUS = List.of("WARNING", "JEOPARDY");
    static final List<String> RISK_SEVERITY = List.of("WARNING", "JEOPARDY", "CRITICAL");

    static boolean breached(Document d) {
        return "BREACHED".equals(d.getString("status")) || Boolean.TRUE.equals(d.getBoolean("breachedOpen"));
    }

    static boolean atRisk(Document d) {
        return !breached(d) && (RISK_STATUS.contains(d.getString("status")) || RISK_SEVERITY.contains(d.getString("severity")));
    }

    /** groupBy name (old SQL column) to the entity_views field. */
    static final Map<String, String> FIELDS = Map.of("order_family", "orderFamily", "order_type", "orderType",
            "item_type", "itemType", "account_type", "accountType", "channel", "channel", "region", "region",
            "status", "status", "entity_level", "entityLevel");

    private final MongoCollection<Document> views;
    private final MongoCollection<Document> fallouts;
    private final WorkflowCatalog workflows;

    public LiveAnalytics(MongoDatabase db, WorkflowCatalog workflows) {
        this.views = db.getCollection("entity_views");
        this.fallouts = db.getCollection("fallouts");
        this.workflows = workflows;
    }

    /** Common entity filters: created in [from, to], dimension equality, journey role, status (or ATTENTION). */
    static Bson entityFilter(Instant from, Instant to, String orderFamily, String orderType, String itemType,
                             String accountType, String channel, String region, String status, Map<String, String> dims,
                             JourneyScope scope) {
        List<Bson> and = new ArrayList<>();
        if (from != null) {
            and.add(Filters.gte("createdAt", Date.from(from)));
        }
        if (to != null) {
            and.add(Filters.lte("createdAt", Date.from(to)));
        }
        eq(and, "orderFamily", orderFamily);
        eq(and, "orderType", orderType);
        eq(and, "itemType", itemType);
        eq(and, "accountType", accountType);
        eq(and, "channel", channel);
        eq(and, "region", region);
        if (scope != null && scope != JourneyScope.ALL) {
            and.add(Filters.eq("journeyRole", scope.filterValue()));
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status.trim())) {
            String st = status.trim().toUpperCase(Locale.ROOT);
            and.add("ATTENTION".equals(st) ? Filters.eq("attention", true) : Filters.eq("status", st));
        }
        if (dims != null) {
            dims.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                    and.add(Filters.eq("attributes." + k, v));
                }
            });
        }
        return and.isEmpty() ? new Document() : Filters.and(and);
    }

    /** Live counts per (order family, order type, account type): the old {@code buildPostgresLiveOpenQuery}. */
    public List<AnalyticsQueryBuilder.LiveSliceRow> liveOpenSlices(Instant from, Instant to, String orderFamily, String orderType,
                                                                   String itemType, String accountType, String channel,
                                                                   String region, String status, Map<String, String> dims,
                                                                   JourneyScope scope) {
        String st = status == null ? null : status.trim().toUpperCase(Locale.ROOT);
        boolean terminal = "COMPLETED".equals(st) || "CANCELLED".equals(st);
        Bson filter = entityFilter(from, to, orderFamily, orderType, itemType, accountType, channel, region,
                terminal ? st : (st != null && !st.isBlank() && !"ALL".equals(st) ? st : null), dims, scope);
        if (!terminal) {
            filter = Filters.and(filter, Filters.in("status", OPEN));
        }
        Map<List<String>, long[]> agg = new LinkedHashMap<>();
        for (Document d : views.find(filter).projection(Projections.include("orderFamily", "orderType", "accountType",
                "status", "severity", "hasActiveFallout", "breachedOpen"))) {
            List<String> key = List.of(s(d, "orderFamily"), s(d, "orderType"), s(d, "accountType"));
            long[] c = agg.computeIfAbsent(key, k -> new long[4]);
            String status1 = d.getString("status");
            c[0] += terminal ? (OPEN.contains(status1) ? 1 : 0) : 1;
            c[1] += atRisk(d) ? 1 : 0;
            c[2] += "IN_FALLOUT".equals(status1) || Boolean.TRUE.equals(d.getBoolean("hasActiveFallout")) ? 1 : 0;
            c[3] += breached(d) ? 1 : 0;
        }
        List<AnalyticsQueryBuilder.LiveSliceRow> out = new ArrayList<>();
        agg.forEach((k, c) -> out.add(new AnalyticsQueryBuilder.LiveSliceRow(k.get(0), k.get(1), k.get(2), c[0], c[1], c[2], c[3])));
        out.sort(Comparator.comparingLong(AnalyticsQueryBuilder.LiveSliceRow::liveOpenCount).reversed());
        return out;
    }

    /** Open fallouts per (team, error code). */
    public List<AnalyticsQueryBuilder.LiveFalloutQueueRow> liveFalloutQueues(String team, String errorCode) {
        List<Bson> and = new ArrayList<>(List.of(Filters.eq("status", "OPEN")));
        eq(and, "team", team);
        eq(and, "errorCode", errorCode);
        List<AnalyticsQueryBuilder.LiveFalloutQueueRow> out = new ArrayList<>();
        for (Document d : fallouts.aggregate(List.of(Aggregates.match(Filters.and(and)),
                Aggregates.group(new Document("team", "$team").append("code", new Document("$ifNull", List.of("$errorCode", "UNKNOWN"))),
                        Accumulators.sum("n", 1), Accumulators.min("oldest", "$openedAt")),
                Aggregates.sort(Sorts.descending("n"))))) {
            Document id = d.get("_id", Document.class);
            out.add(new AnalyticsQueryBuilder.LiveFalloutQueueRow(id.getString("team"), id.getString("code"),
                    d.get("n", Number.class).longValue(), d.getDate("oldest") == null ? null : d.getDate("oldest").toInstant()));
        }
        return out;
    }

    /**
     * Recovery after fallouts (the DevOps view), as the old SQL classified it: OPEN while the fallout is open;
     * STALLED when the engine flagged it or nothing moved 15 minutes after resolution; RECOVERED when the order moved
     * on or finished; else AWAITING_PROGRESS. Repeats: the same entity, milestone and error code more than once.
     */
    public DevOpsBottlenecksResponse.FalloutRecoverySummary falloutRecovery(Instant now) {
        Date since = Date.from(now.minusSeconds(30L * 86400));
        List<Document> rows = fallouts.find(Filters.or(Filters.eq("status", "OPEN"), Filters.gte("openedAt", since)))
                .sort(Sorts.ascending("openedAt", "falloutId")).into(new ArrayList<>());
        Map<String, Document> entityByKey = new HashMap<>();
        List<String> keys = rows.stream().map(r -> r.getString("entityKey")).distinct().toList();
        if (!keys.isEmpty()) {
            views.find(Filters.in("_id", keys)).projection(Projections.include("status", "lastEventTime", "attributes"))
                    .forEach(v -> entityByKey.put(v.getString("_id"), v));
        }
        Map<String, Integer> seq = new HashMap<>();
        Map<String, String> prev = new HashMap<>();
        List<DevOpsBottlenecksResponse.FalloutRecoveryItem> items = new ArrayList<>();
        for (Document f : rows) {
            String group = f.getString("entityKey") + "|" + (f.getString("milestoneId") != null ? f.getString("milestoneId")
                    : f.getString("templateId")) + "|" + (f.getString("errorCode") == null ? "UNKNOWN" : f.getString("errorCode"));
            int n = seq.merge(group, 1, Integer::sum);
            String previous = prev.put(group, f.getString("falloutId"));
            Document e = entityByKey.getOrDefault(f.getString("entityKey"), new Document());
            Document attrs = e.get("attributes", Document.class) == null ? new Document() : e.get("attributes", Document.class);
            String recovery = attrs.getString("fallout_recovery_state");
            Date resolved = f.getDate("resolvedAt");
            Date last = e.getDate("lastEventTime");
            String entityStatus = e.getString("status") == null ? "UNKNOWN" : e.getString("status");
            String state;
            if ("OPEN".equals(f.getString("status"))) {
                state = "OPEN";
            } else if ("STALLED".equals(recovery)) {
                state = "STALLED";
            } else if ("RECOVERED".equals(recovery) || "COMPLETED".equals(entityStatus) || "CANCELLED".equals(entityStatus)
                    || (resolved != null && last != null && last.getTime() > resolved.getTime() + 5_000)) {
                state = "RECOVERED";
            } else if (resolved != null && resolved.toInstant().isBefore(now.minusSeconds(15 * 60))) {
                state = "STALLED";
            } else {
                state = "AWAITING_PROGRESS";
            }
            int occurrence = Math.max(f.get("occurrenceCount") instanceof Number num ? num.intValue() : 1, n);
            Number mttr = f.get("mttrMs", Number.class);
            items.add(new DevOpsBottlenecksResponse.FalloutRecoveryItem(f.getString("falloutId"), f.getString("entityKey"),
                    f.getString("errorCode") == null ? "UNCLASSIFIED" : f.getString("errorCode"), f.getString("team"), null,
                    resolved == null ? null : resolved.toInstant(), mttr == null ? null : mttr.longValue(), entityStatus, state,
                    occurrence, n > 1 || f.getInteger("reopenCount", 0) > 0, previous));
        }
        Map<String, Integer> stateRank = Map.of("STALLED", 0, "OPEN", 1, "AWAITING_PROGRESS", 2);
        items.sort(Comparator.comparingInt((DevOpsBottlenecksResponse.FalloutRecoveryItem i) ->
                        i.repeatFallout() || i.occurrenceCount() > 1 ? 0 : 1)
                .thenComparingInt(i -> stateRank.getOrDefault(i.recoveryState(), 3))
                .thenComparing(i -> i.resolvedAt() == null ? Instant.EPOCH : i.resolvedAt(), Comparator.reverseOrder()));
        long open = items.stream().filter(r -> "OPEN".equals(r.recoveryState())).count();
        long awaiting = items.stream().filter(r -> "AWAITING_PROGRESS".equals(r.recoveryState())).count();
        long stalled = items.stream().filter(r -> "STALLED".equals(r.recoveryState())).count();
        long recovered = items.stream().filter(r -> "RECOVERED".equals(r.recoveryState())).count();
        long repeats = items.stream().filter(r -> r.repeatFallout() || r.occurrenceCount() > 1).count();
        List<DevOpsBottlenecksResponse.FalloutRecoveryItem> recent = items.stream()
                .filter(r -> r.repeatFallout() || r.occurrenceCount() > 1 || !"OPEN".equals(r.recoveryState())).limit(15).toList();
        return new DevOpsBottlenecksResponse.FalloutRecoverySummary(open, awaiting, stalled, recovered, repeats, recent);
    }

    /** One row of the slice explorer's live side. */
    public record SliceAgg(String sliceKey, long totalOrders, long liveOpen, long completed, long atRisk, long fallout, long breached) {
    }

    /** Live counts grouped by a native field or {@code dim.<attribute>}. */
    public List<SliceAgg> sliceAggregates(String groupBy, Bson filter, int limit) {
        String field = FIELDS.get(groupBy);
        String path = field != null ? field : "attributes." + groupBy.substring(4);
        Map<String, long[]> agg = new LinkedHashMap<>();
        for (Document d : views.find(filter).projection(Projections.include(field != null ? field : "attributes", "status",
                "severity", "hasActiveFallout", "breachedOpen"))) {
            Object v = field != null ? d.get(field) : (d.get("attributes", Document.class) == null ? null
                    : d.get("attributes", Document.class).get(groupBy.substring(4)));
            String key = v == null || String.valueOf(v).isBlank() ? "UNSPECIFIED" : String.valueOf(v);
            long[] c = agg.computeIfAbsent(key, k -> new long[6]);
            String st = d.getString("status");
            c[0]++;
            c[1] += OPEN.contains(st) ? 1 : 0;
            c[2] += "COMPLETED".equals(st) ? 1 : 0;
            c[3] += atRisk(d) ? 1 : 0;
            c[4] += "IN_FALLOUT".equals(st) || Boolean.TRUE.equals(d.getBoolean("hasActiveFallout")) ? 1 : 0;
            c[5] += breached(d) ? 1 : 0;
        }
        return agg.entrySet().stream()
                .map(e -> new SliceAgg(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3],
                        e.getValue()[4], e.getValue()[5]))
                .sorted(Comparator.comparingLong(SliceAgg::totalOrders).reversed().thenComparing(Comparator.comparingLong(SliceAgg::fallout).reversed()))
                .limit(limit).toList();
    }

    /** Distinct values of a native field over the last 30 days. */
    public List<String> distinct(String column, int limit) {
        String field = FIELDS.get(column);
        if (field == null) {
            return List.of();
        }
        return views.distinct(field, Filters.gte("createdAt", Date.from(Instant.now().minusSeconds(30L * 86400))), String.class)
                .into(new ArrayList<>()).stream().filter(v -> v != null && !v.isBlank()).sorted().limit(limit).toList();
    }

    /** Milestones seen in the last 30 days, most active first, with the template's name and domain. */
    public List<AnalyticsFacetsResponse.MilestoneFacet> milestoneFacets(int limit) {
        Map<String, long[]> counts = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        Map<String, String> domains = new HashMap<>();
        for (Document d : views.aggregate(List.of(
                Aggregates.match(Filters.gte("createdAt", Date.from(Instant.now().minusSeconds(30L * 86400)))),
                Aggregates.unwind("$milestones"),
                Aggregates.group("$milestones.templateId", Accumulators.sum("total", 1),
                        Accumulators.sum("active", new Document("$cond", List.of(new Document("$in", List.of("$milestones.status",
                                List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED", "PAUSED"))), 1, 0))),
                        Accumulators.first("name", "$milestones.displayName"), Accumulators.first("domain", "$milestones.domain"))))) {
            String t = d.getString("_id");
            if (t == null) {
                continue;
            }
            counts.put(t, new long[] {d.get("active", Number.class).longValue(), d.get("total", Number.class).longValue()});
            names.put(t, d.getString("name"));
            domains.put(t, d.getString("domain"));
        }
        return counts.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[0]).reversed()
                        .thenComparing(e -> -e.getValue()[1]).thenComparing(Map.Entry::getKey))
                .limit(limit)
                .map(e -> new AnalyticsFacetsResponse.MilestoneFacet(e.getKey(), names.getOrDefault(e.getKey(), e.getKey()),
                        domains.get(e.getKey()) == null ? "ORDER" : domains.get(e.getKey()), e.getValue()[0], e.getValue()[1]))
                .toList();
    }

    /** Most frequent attribute keys in the 300 newest entities. */
    public List<String> topAttributeKeys(int limit) {
        Map<String, Integer> counts = new TreeMap<>();
        for (Document d : views.find().sort(Sorts.descending("createdAt")).limit(300)
                .projection(Projections.include("attributes"))) {
            Document a = d.get("attributes", Document.class);
            if (a != null) {
                a.keySet().forEach(k -> counts.merge(k, 1, Integer::sum));
            }
        }
        return counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).limit(limit).map(Map.Entry::getKey).toList();
    }

    /** Most frequent values of these attribute keys in the 400 newest entities. */
    public Map<String, List<String>> sampleValues(List<String> keys, int maxPerKey) {
        Map<String, Map<String, Integer>> counts = new LinkedHashMap<>();
        for (Document d : views.find().sort(Sorts.descending("createdAt")).limit(400).projection(Projections.include("attributes"))) {
            Document a = d.get("attributes", Document.class);
            if (a == null) {
                continue;
            }
            for (String k : keys) {
                Object v = a.get(k);
                if (v != null && !String.valueOf(v).isBlank()) {
                    counts.computeIfAbsent(k, x -> new TreeMap<>()).merge(String.valueOf(v), 1, Integer::sum);
                }
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        counts.forEach((k, m) -> out.put(k, m.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).limit(maxPerKey).map(Map.Entry::getKey).toList()));
        return out;
    }

    private static void eq(List<Bson> and, String field, String value) {
        if (value != null && !value.isBlank() && !"ALL".equalsIgnoreCase(value.trim())) {
            and.add(Filters.eq(field, value.trim()));
        }
    }

    private static String s(Document d, String k) {
        return d.getString(k) == null ? "" : d.getString(k);
    }

    WorkflowCatalog workflows() {
        return workflows;
    }
}
