package com.jeopardy.console.breaches;

import com.jeopardy.engine.store.engine.RoutingTable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Milestones breached and still open, live from MongoDB (spec 005, FR-076, FR-077; 004/FR-046): by milestone, by the
 * team the routing rules give it, and by order type, each with its oldest breach. A view written before 004/FR-046 has
 * no outcome; its BREACHED status means the same.
 */
public class BreachCounts {

    /** One group: what it is, how many milestones, and since when the oldest of them is overdue. */
    public record Group(String key, String label, long count, Instant oldestBreachedAt) {
    }

    public record Counts(long total, List<Group> byMilestone, List<Group> byTeam, List<Group> byOrderType) {
    }

    static final Bson OPEN_BREACH = Filters.or(Filters.eq("milestones.slaOutcome", "BREACHED_OPEN"),
            Filters.eq("milestones.status", "BREACHED"));

    private final MongoCollection<Document> views;
    private final MongoDatabase db;
    private final String defaultTeam;

    public BreachCounts(MongoDatabase db, String defaultTeam) {
        this.db = db;
        this.views = db.getCollection("entity_views");
        this.defaultTeam = defaultTeam;
    }

    public Counts open() {
        // one row per (milestone, order type, error code): small, whatever the number of orders
        List<Bson> pipeline = List.of(
                Aggregates.match(Filters.and(Filters.eq("closedAt", null),
                        Filters.or(Filters.eq("breachedOpen", true), Filters.eq("milestones.status", "BREACHED")))),
                Aggregates.unwind("$milestones"),
                Aggregates.match(OPEN_BREACH),
                Aggregates.group(new Document("t", "$milestones.templateId").append("n", "$milestones.displayName")
                                .append("o", "$orderType").append("e", "$milestones.lastErrorCode"),
                        Accumulators.sum("count", 1),
                        Accumulators.min("oldest", new Document("$ifNull", List.of("$milestones.breachedAt", "$milestones.slaBreachAt")))));
        RoutingTable routing = RoutingTable.load(db, defaultTeam);
        Map<String, Acc> byMs = new LinkedHashMap<>();
        Map<String, Acc> byTeam = new LinkedHashMap<>();
        Map<String, Acc> byType = new LinkedHashMap<>();
        long total = 0;
        for (Document g : views.aggregate(pipeline).allowDiskUse(true)) {
            Document id = g.get("_id", Document.class);
            String template = id.getString("t");
            long n = ((Number) g.get("count")).longValue();
            Date oldest = g.getDate("oldest");
            total += n;
            add(byMs, template == null ? "?" : template, id.getString("n") != null ? id.getString("n") : template, n, oldest);
            String team = routing.route(template, id.getString("e"), null).team();
            add(byTeam, team, team, n, oldest);
            String type = id.getString("o") == null ? "UNKNOWN" : id.getString("o");
            add(byType, type, type, n, oldest);
        }
        return new Counts(total, sorted(byMs), sorted(byTeam), sorted(byType));
    }

    private static final class Acc {
        String label;
        long count;
        Date oldest;
    }

    private static void add(Map<String, Acc> m, String key, String label, long n, Date oldest) {
        Acc a = m.computeIfAbsent(key, k -> new Acc());
        a.label = label;
        a.count += n;
        if (oldest != null && (a.oldest == null || oldest.before(a.oldest))) {
            a.oldest = oldest;
        }
    }

    private static List<Group> sorted(Map<String, Acc> m) {
        List<Group> out = new ArrayList<>();
        m.forEach((k, a) -> out.add(new Group(k, a.label, a.count, a.oldest == null ? null : a.oldest.toInstant())));
        out.sort(Comparator.comparingLong(Group::count).reversed().thenComparing(Group::key));
        return out;
    }
}
