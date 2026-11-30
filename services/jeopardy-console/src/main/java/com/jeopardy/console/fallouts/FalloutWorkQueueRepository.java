package com.jeopardy.console.fallouts;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import com.jeopardy.console.common.IndexedSearch;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The fallout work queue on MongoDB (spec 005, FR-020): {@code fallouts} written by the engine, enriched with the
 * entity's view and the team's display name. Same public methods as the Postgres repository it replaces.
 */
@Repository
public class FalloutWorkQueueRepository {

    private final MongoCollection<Document> fallouts;
    private final MongoCollection<Document> views;
    private final MongoCollection<Document> teams;

    public FalloutWorkQueueRepository(MongoDatabase db) {
        this.fallouts = db.getCollection("fallouts");
        this.views = db.getCollection("entity_views");
        this.teams = db.getCollection("teams");
    }

    public record Query(FalloutWorkQueueService.StatusGroup statusGroup, String queue, String errorCode, String journeyRole,
                        String orderType, String search, boolean oldestFirst, int limit, int offset) {
    }

    public List<FalloutWorkQueueResponse.Item> findItems(Query q) {
        List<Document> rows = fallouts.find(filter(q, true)).sort(q.oldestFirst()
                        ? Sorts.ascending("openedAt", "falloutId") : Sorts.orderBy(Sorts.descending("openedAt"), Sorts.ascending("falloutId")))
                .skip(q.offset()).limit(q.limit()).into(new ArrayList<>());
        Map<String, Document> viewByKey = new HashMap<>();
        List<String> keys = rows.stream().map(r -> r.getString("entityKey")).distinct().toList();
        if (!keys.isEmpty()) {
            views.find(Filters.in("_id", keys)).projection(Projections.include("entityLevel", "itemType", "status",
                    "anchorOrderId", "journeyRole", "orderType", "customerId", "milestones")).forEach(v -> viewByKey.put(v.getString("_id"), v));
        }
        Map<String, String> names = teamNames();
        List<FalloutWorkQueueResponse.Item> out = new ArrayList<>();
        for (Document f : rows) {
            Document v = viewByKey.getOrDefault(f.getString("entityKey"), new Document());
            String milestoneName = v.getList("milestones", Document.class, List.of()).stream()
                    .filter(m -> m.getString("milestoneId") != null && m.getString("milestoneId").equals(f.getString("milestoneId")))
                    .map(m -> m.getString("displayName")).findFirst().orElse(null);
            int occurrence = f.get("occurrenceCount") instanceof Number n ? n.intValue() : 1;
            Number mttr = f.get("mttrMs", Number.class);
            String status = f.getString("engineStatus") != null ? f.getString("engineStatus") : f.getString("status");
            out.add(new FalloutWorkQueueResponse.Item(f.getString("falloutId"), f.getString("entityKey"),
                    v.getString("entityLevel"), first(f.getString("orderType"), v.getString("orderType")), v.getString("itemType"),
                    v.getString("status"), first(f.getString("journeyRole"), v.getString("journeyRole")),
                    v.getString("anchorOrderId"), first(f.getString("customerId"), v.getString("customerId")),
                    f.getString("milestoneId"), milestoneName, f.getString("templateId"), f.getString("errorCode"), status,
                    f.getString("team"), names.get(f.getString("team")), source(f), f.getString("assignedQueue"), null,
                    f.getString("source"), null, occurrence > 1 || f.getInteger("reopenCount", 0) > 0, Math.max(1, occurrence),
                    null, instant(f.getDate("openedAt")), instant(f.getDate("resolvedAt")),
                    mttr == null ? null : mttr.longValue(), instant(f.getDate("updatedAt")), null, null, null));
        }
        return out;
    }

    /** The UI's assignment sources: MANUAL (moved in the console), RULE, EVENT (the adapter's queue) or NONE (default team). */
    public static String source(Document f) {
        if (f.getString("movedBy") != null) {
            return "MANUAL";
        }
        String routedBy = f.getString("routedBy");
        if (routedBy == null) {
            return "NONE";
        }
        return switch (routedBy) {
            case "RULE", "TEMPLATE_RULE" -> "RULE";
            case "ASSIGNED_QUEUE" -> "EVENT";
            default -> "NONE";
        };
    }

    /** Capped at {@link IndexedSearch#COUNT_CAP} + 1 (005/FR-083). */
    public long count(Query q) {
        return IndexedSearch.count(fallouts, filter(q, true));
    }

    /** Open-fallout counts per team ("assigned_group") or error code ("error_code"), ignoring that filter. */
    public List<FalloutWorkQueueResponse.Facet> openFacet(Query q, String column) {
        boolean byTeam = "assigned_group".equals(column);
        if (!byTeam && !"error_code".equals(column)) {
            throw new IllegalArgumentException("Unsupported facet column " + column);
        }
        Query open = new Query(FalloutWorkQueueService.StatusGroup.OPEN, byTeam ? null : q.queue(),
                byTeam ? q.errorCode() : null, q.journeyRole(), q.orderType(), q.search(), q.oldestFirst(), q.limit(), q.offset());
        Map<String, String> names = byTeam ? teamNames() : Map.of();
        List<FalloutWorkQueueResponse.Facet> out = new ArrayList<>();
        for (Document d : fallouts.aggregate(List.of(Aggregates.match(filter(open, true)),
                Aggregates.group(new Document("$ifNull", List.of(byTeam ? "$team" : "$errorCode", "UNASSIGNED")),
                        Accumulators.sum("n", 1)),
                Aggregates.sort(Sorts.orderBy(Sorts.descending("n"), Sorts.ascending("_id"))), Aggregates.limit(50)))) {
            String v = d.getString("_id");
            out.add(new FalloutWorkQueueResponse.Facet(v, names.get(v), d.get("n", Number.class).longValue()));
        }
        return out;
    }

    /** Per team: open load, oldest open, and MTTR of fallouts resolved since {@code since}; every active team listed. */
    public List<FalloutWorkQueueResponse.QueueStats> queueStats(Instant since) {
        Map<String, long[]> openByTeam = new LinkedHashMap<>();
        Map<String, Date> oldest = new HashMap<>();
        for (Document d : fallouts.aggregate(List.of(Aggregates.match(Filters.eq("status", "OPEN")),
                Aggregates.group("$team", Accumulators.sum("n", 1), Accumulators.min("oldest", "$openedAt"))))) {
            openByTeam.put(d.getString("_id"), new long[] {d.get("n", Number.class).longValue()});
            oldest.put(d.getString("_id"), d.getDate("oldest"));
        }
        Map<String, List<Long>> mttrByTeam = new HashMap<>();
        for (Document d : fallouts.find(Filters.and(Filters.eq("status", "RESOLVED"), Filters.gte("resolvedAt", Date.from(since))))
                .projection(Projections.include("team", "mttrMs"))) {
            Number m = d.get("mttrMs", Number.class);
            mttrByTeam.computeIfAbsent(d.getString("team"), t -> new ArrayList<>()).add(m == null ? 0L : m.longValue());
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (Document t : teams.find()) {
            if (!Boolean.FALSE.equals(t.get("active"))) {
                names.put(String.valueOf(t.get("_id")), t.getString("displayName"));
            }
        }
        java.util.Set<String> all = new java.util.LinkedHashSet<>();
        all.addAll(openByTeam.keySet());
        all.addAll(mttrByTeam.keySet());
        all.addAll(names.keySet());
        Map<String, String> allNames = teamNames();
        List<FalloutWorkQueueResponse.QueueStats> out = new ArrayList<>();
        for (String team : all) {
            if (team == null) {
                continue;
            }
            List<Long> resolved = mttrByTeam.getOrDefault(team, List.of());
            List<Long> positive = resolved.stream().filter(x -> x > 0).sorted().toList();
            Double avg = positive.isEmpty() ? null : positive.stream().mapToLong(Long::longValue).average().orElse(0);
            Double p90 = positive.isEmpty() ? null : percentile(positive, 0.9);
            out.add(new FalloutWorkQueueResponse.QueueStats(team, allNames.get(team),
                    openByTeam.containsKey(team) ? openByTeam.get(team)[0] : 0L, instant(oldest.get(team)), resolved.size(), avg, p90));
        }
        out.sort((a, b) -> a.openCount() != b.openCount() ? Long.compare(b.openCount(), a.openCount())
                : a.assignedQueue().compareTo(b.assignedQueue()));
        return out;
    }

    /** Linear interpolation, as Postgres {@code percentile_cont}. */
    static double percentile(List<Long> sorted, double p) {
        double pos = p * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (pos - lo);
    }

    static Bson filter(Query q, boolean withStatus) {
        List<Bson> and = new ArrayList<>();
        if (withStatus) {
            switch (q.statusGroup()) {
                case OPEN -> and.add(Filters.eq("status", "OPEN"));
                case RESOLVED -> and.add(Filters.in("status", "RESOLVED", "CANCELLED"));
                default -> { }
            }
        }
        if (q.queue() != null) {
            and.add(Filters.eq("team", q.queue()));
        }
        if (q.errorCode() != null) {
            and.add(Filters.eq("errorCode", q.errorCode()));
        }
        if (q.journeyRole() != null) {
            and.add("CUSTOMER".equals(q.journeyRole())
                    ? Filters.or(Filters.eq("journeyRole", "CUSTOMER"), Filters.exists("journeyRole", false))
                    : Filters.eq("journeyRole", q.journeyRole()));
        }
        if (q.orderType() != null) {
            and.add(Filters.eq("orderType", q.orderType()));
        }
        if (q.search() != null) {
            // 005/FR-083: on indexes only. _id is journeyKey|entityKey|falloutId, so an order or item number is an _id
            // prefix; a fallout id, customer or error code is a prefix of its own indexed field
            String term = q.search();
            String up = term.toUpperCase(java.util.Locale.ROOT);
            List<Bson> any = new ArrayList<>();
            any.add(IndexedSearch.prefix("_id", up));
            any.add(IndexedSearch.prefix("falloutId", term));
            any.add(IndexedSearch.prefix("customerId", term));
            any.add(IndexedSearch.prefix("errorCode", up));
            if (!up.equals(term)) {
                any.add(IndexedSearch.prefix("falloutId", up));
                any.add(IndexedSearch.prefix("customerId", up));
            }
            and.add(Filters.or(any));
        }
        return and.isEmpty() ? new Document() : Filters.and(and);
    }

    private Map<String, String> teamNames() {
        Map<String, String> names = new HashMap<>();
        teams.find().projection(Projections.include("displayName")).forEach(t -> names.put(String.valueOf(t.get("_id")),
                t.getString("displayName")));
        return names;
    }

    private static String first(String a, String b) {
        return a != null ? a : b;
    }

    private static Instant instant(Date d) {
        return d == null ? null : d.toInstant();
    }
}
