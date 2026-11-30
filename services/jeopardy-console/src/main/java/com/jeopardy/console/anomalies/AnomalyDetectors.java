package com.jeopardy.console.anomalies;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Evaluates one rule against MongoDB (spec 005, FR-070..FR-072). Entity rules judge time against the engine's
 * event-time watermark, as the engine's own SLA timers do, so a backlog that is still being processed raises nothing.
 */
@Component
public class AnomalyDetectors {

    /** Milestone states that are still running (a fallout is worked in its queue, not "silent"). */
    static final List<String> ACTIVE_MILESTONE = List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "BREACHED");
    static final int MAX_SUBJECTS = 50;
    static final int MAX_SCAN = 10_000;
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9_\\-]{1,64}$");

    public record Subject(String type, String key, String detail) {
    }

    /** What a rule found now. {@code severity} null means clear. */
    public record Finding(AnomalyRule rule, String severity, double measure, long total, List<Subject> subjects, String detail) {
    }

    private final MongoCollection<Document> views;
    private final MongoCollection<Document> watermarks;
    private final MongoCollection<Document> deadLetters;
    private final MongoCollection<Document> outbox;
    private final MongoCollection<Document> lanes;
    private final MongoCollection<Document> laneStats;
    private final com.jeopardy.console.breaches.BreachCounts breaches;
    private final com.jeopardy.engine.store.engine.ActivityStore activity;
    private final com.jeopardy.engine.store.lanes.FlowStatsStore flow;
    private final com.jeopardy.engine.store.ConfigStore configs;
    private volatile Steps steps = new Steps(null, Map.of());

    public AnomalyDetectors(MongoDatabase db) {
        this.activity = new com.jeopardy.engine.store.engine.ActivityStore(db);
        this.flow = new com.jeopardy.engine.store.lanes.FlowStatsStore(db);
        this.configs = new com.jeopardy.engine.store.ConfigStore(db);
        this.views = db.getCollection("entity_views");
        this.watermarks = db.getCollection("watermarks");
        this.deadLetters = db.getCollection("dead_letters");
        this.outbox = db.getCollection("outbox");
        this.lanes = db.getCollection("topic_lanes");
        this.laneStats = db.getCollection("lane_stats");
        this.breaches = new com.jeopardy.console.breaches.BreachCounts(db, "UNASSIGNED");
    }

    public Finding evaluate(AnomalyRule rule, Instant now) {
        return switch (rule.kind()) {
            case AnomalyRule.STUCK_IN_MILESTONE -> stuck(rule, now);
            case AnomalyRule.NOT_STARTED -> notStarted(rule, now);
            case AnomalyRule.NO_WORKFLOW -> noWorkflow(rule, now);
            case AnomalyRule.ENGINE_LAG -> engineLag(rule, now);
            case AnomalyRule.DEAD_LETTERS -> deadLetters(rule, now);
            case AnomalyRule.OUTBOX_BACKLOG -> outboxBacklog(rule, now);
            case AnomalyRule.SOURCE_SILENT -> sourceSilent(rule, now);
            case AnomalyRule.CUSTOM_COUNT -> custom(rule, now);
            case AnomalyRule.BREACHED_OPEN -> breachedOpen(rule);
            case AnomalyRule.STEP_TRIGGER_SILENT -> stepTriggerSilent(rule, now);
            case AnomalyRule.UNTRACKED_SHIFT -> untrackedShift(rule, now);
            case AnomalyRule.STALLED_BETWEEN_STEPS -> stalledBetweenSteps(rule);
            default -> new Finding(rule, null, 0, 0, List.of(), "unknown rule kind");
        };
    }

    /** The engine's global event-time watermark; null before the engine has run. */
    public Instant watermark() {
        Document g = watermarks.find(Filters.regex("_id", "^global\\|")).sort(Sorts.ascending("watermark")).first();
        return g == null || g.getDate("watermark") == null ? null : g.getDate("watermark").toInstant();
    }

    static String severity(AnomalyRule r, double measure) {
        if (r.highAt() != null && measure >= r.highAt()) {
            return "HIGH";
        }
        if (r.warnAt() != null && measure >= r.warnAt()) {
            return "WARN";
        }
        return null;
    }

    private Finding of(AnomalyRule r, double measure, long total, List<Subject> subjects, String detail) {
        return new Finding(r, severity(r, measure), measure, total, subjects, detail);
    }

    // ------------------------------------------------------------------ entities

    private Finding stuck(AnomalyRule r, Instant now) {
        Instant wm = watermark();
        if (wm == null) {
            return of(r, 0, 0, List.of(), "engine not running yet");
        }
        List<Document> stuck = stuckEntities(r, wm, null);
        List<Subject> subjects = new ArrayList<>();
        for (Document v : stuck) {
            if (subjects.size() < MAX_SUBJECTS) {
                subjects.add(new Subject("ENTITY", v.getString("_id"), v.getString("stuckDetail")));
            }
        }
        return of(r, stuck.size(), stuck.size(), subjects, stuck.size() + " stuck past their milestone's SLA");
    }

    /**
     * Entities overdue in a milestone (past its breach deadline by the rule's grace, judged on the event-time
     * watermark) with no event since the breach, counting events of tasks no workflow tracks (entity_activity). Shared by the anomaly rule and the Overview tiles (005/FR-079), so
     * both always agree. {@code extra} narrows it (the Overview's filters); bounded by {@link #MAX_SCAN}.
     */
    public List<Document> stuckEntities(AnomalyRule r, Instant wm, Bson extra) {
        double grace = r.param("graceFactor", 0.5);
        List<Document> out = new ArrayList<>();
        Bson base = Filters.and(Filters.eq("closedAt", null),
                Filters.elemMatch("milestones", Filters.and(Filters.in("status", ACTIVE_MILESTONE),
                        Filters.lt("slaBreachAt", Date.from(wm)))));
        List<Document> candidates = views.find(extra == null ? base : Filters.and(base, extra))
                .projection(Projections.include("_id", "journeyKey", "entityLevel", "orderType", "lastEventTime", "milestones"))
                .limit(MAX_SCAN).into(new ArrayList<>());
        // 003/FR-018: tasks no workflow tracks stop at the processor but still count as activity
        Map<String, Date> untracked = activity.lastActivity(candidates.stream().map(d -> d.getString("_id")).toList());
        for (Document v : candidates) {
            Date lastEvent = latest(v.getDate("lastEventTime"), untracked.get(v.getString("_id")));
            @SuppressWarnings("unchecked")
            List<Document> ms = (List<Document>) v.get("milestones", List.class);
            for (Document m : ms == null ? List.<Document>of() : ms) {
                Date breach = m.getDate("slaBreachAt");
                Date started = m.getDate("startedAt");
                if (breach == null || started == null || !ACTIVE_MILESTONE.contains(m.getString("status"))) {
                    continue;
                }
                long slaMs = Math.max(0, breach.getTime() - started.getTime());
                Instant silentAfter = breach.toInstant().plusMillis((long) (slaMs * grace));
                boolean quietSinceBreach = lastEvent == null || !lastEvent.after(breach);
                if (wm.isAfter(silentAfter) && quietSinceBreach) {
                    v.put("stuckDetail", (m.getString("displayName") != null ? m.getString("displayName") : m.getString("milestoneId"))
                            + " overdue since " + breach.toInstant() + ", no event since");
                    out.add(v);
                    break;
                }
            }
        }
        return out;
    }

    private static Date latest(Date a, Date b) {
        return a == null ? b : b == null ? a : (a.after(b) ? a : b);
    }

    /** Entities with no milestone started the rule's minutes after arrival (shared with the Overview, 005/FR-079). */
    public static Bson notStartedFilter(AnomalyRule r, Instant now) {
        Instant cutoff = now.minus(Duration.ofMinutes((long) r.param("afterMinutes", 30)));
        Instant lookback = now.minus(Duration.ofHours((long) r.param("lookbackHours", 24)));
        return Filters.and(Filters.eq("closedAt", null), Filters.ne("blueprintId", null),
                Filters.gte("createdAt", Date.from(lookback)), Filters.lt("createdAt", Date.from(cutoff)),
                Filters.not(Filters.elemMatch("milestones", Filters.exists("startedAt"))));
    }

    /** 005/FR-077: the measure is the largest count for one milestone, so one bad step is not hidden by many quiet ones. */
    private Finding breachedOpen(AnomalyRule r) {
        com.jeopardy.console.breaches.BreachCounts.Counts c = breaches.open();
        List<Subject> subjects = new ArrayList<>();
        for (com.jeopardy.console.breaches.BreachCounts.Group g : c.byMilestone()) {
            if (subjects.size() < MAX_SUBJECTS) {
                subjects.add(new Subject("MILESTONE", g.key(), g.label() + ": " + g.count() + " breached and still open"
                        + (g.oldestBreachedAt() != null ? ", oldest since " + g.oldestBreachedAt() : "")));
            }
        }
        long worst = c.byMilestone().isEmpty() ? 0 : c.byMilestone().get(0).count();
        String detail = c.total() + " milestones breached and still open"
                + (c.byMilestone().isEmpty() ? "" : "; most at " + c.byMilestone().get(0).label() + " (" + worst + ")");
        return of(r, worst, c.total(), subjects, detail);
    }

    private Finding notStarted(AnomalyRule r, Instant now) {
        Bson q = notStartedFilter(r, now);
        return entityCount(r, q, "no milestone started " + (long) r.param("afterMinutes", 30) + " min after arrival");
    }

    private Finding noWorkflow(AnomalyRule r, Instant now) {
        Instant cutoff = now.minus(Duration.ofMinutes((long) r.param("afterMinutes", 30)));
        Bson q = Filters.and(Filters.eq("blueprintId", null), Filters.lt("createdAt", Date.from(cutoff)), Filters.eq("closedAt", null));
        return entityCount(r, q, "tracked without a matching workflow");
    }

    private Finding custom(AnomalyRule r, Instant now) {
        return entityCount(r, customFilter(r.filter(), now), "match the rule's filter");
    }

    private Finding entityCount(AnomalyRule r, Bson q, String what) {
        long total = views.countDocuments(q);
        List<Subject> subjects = new ArrayList<>();
        if (total > 0) {
            views.find(q).projection(Projections.include("_id", "orderType", "createdAt")).sort(Sorts.ascending("createdAt"))
                    .limit(MAX_SUBJECTS).forEach(v -> subjects.add(new Subject("ENTITY", v.getString("_id"),
                            v.getString("orderType") + ", first seen " + v.getDate("createdAt").toInstant())));
        }
        return of(r, total, total, subjects, total + " " + what);
    }

    /** Structured filter only: each key maps to one field; values are literals, never operators. */
    static Bson customFilter(Map<String, Object> f, Instant now) {
        List<Bson> and = new ArrayList<>();
        and.add(Filters.eq("closedAt", null));
        eq(and, "orderType", f.get("orderType"));
        eq(and, "itemType", f.get("itemType"));
        eq(and, "entityLevel", f.get("entityLevel"));
        eq(and, "status", f.get("status"));
        eq(and, "severity", f.get("severity"));
        eq(and, "errorCodes", f.get("errorCode"));
        if (f.get("hasActiveFallout") instanceof Boolean b) {
            and.add(Filters.eq("hasActiveFallout", b));
        }
        List<Bson> ms = new ArrayList<>();
        eq(ms, "templateId", f.get("milestoneTemplateId"));
        eq(ms, "status", f.get("milestoneStatus"));
        Object outcome = f.get("slaOutcome");
        if (outcome != null && !String.valueOf(outcome).isBlank()) {
            String o = String.valueOf(outcome).trim().toUpperCase(java.util.Locale.ROOT);
            if (!o.equals("BREACHED_OPEN") && !o.equals("COMPLETED_LATE")) {
                throw new IllegalArgumentException("slaOutcome must be BREACHED_OPEN or COMPLETED_LATE");
            }
            ms.add(Filters.eq("slaOutcome", o));
        }
        if (!ms.isEmpty()) {
            and.add(Filters.elemMatch("milestones", Filters.and(ms)));
        }
        Object key = f.get("attributeKey");
        if (key != null) {
            String k = String.valueOf(key);
            if (!SAFE_KEY.matcher(k).matches()) {
                throw new IllegalArgumentException("attributeKey must be letters, digits, _ or -");
            }
            and.add(f.get("attributeValue") == null ? Filters.exists("attributes." + k)
                    : Filters.eq("attributes." + k, String.valueOf(f.get("attributeValue"))));
        }
        if (f.get("olderThanMinutes") instanceof Number n) {
            and.add(Filters.lt("createdAt", Date.from(now.minus(Duration.ofMinutes(n.longValue())))));
        }
        return Filters.and(and);
    }

    private static void eq(List<Bson> and, String field, Object v) {
        if (v != null && !String.valueOf(v).isBlank()) {
            and.add(Filters.eq(field, String.valueOf(v)));
        }
    }

    // ------------------------------------------------------------------ pipeline

    private Finding engineLag(AnomalyRule r, Instant now) {
        Instant wm = watermark();
        if (wm == null) {
            return of(r, 0, 0, List.of(), "engine not running yet");
        }
        double minutes = Math.max(0, Duration.between(wm, now).toSeconds() / 60.0);
        return of(r, Math.round(minutes * 10) / 10.0, 0, List.of(new Subject("PIPELINE", "jeopardy-engine",
                "event-time watermark " + wm)), "journey engine " + Math.round(minutes) + " min behind");
    }

    private Finding deadLetters(AnomalyRule r, Instant now) {
        Date since = Date.from(now.minus(Duration.ofMinutes((long) r.param("windowMinutes", 15))));
        Bson q = Filters.gte("createdAt", since);
        long total = deadLetters.countDocuments(q);
        List<Subject> subjects = new ArrayList<>();
        deadLetters.find(q).sort(Sorts.descending("createdAt")).limit(10).projection(Projections.include("_id", "laneId", "reason"))
                .forEach(d -> subjects.add(new Subject("DEAD_LETTER", d.getString("_id"),
                        (d.getString("laneId") == null ? "" : d.getString("laneId") + ": ") + trim(d.getString("reason")))));
        return of(r, total, total, subjects, total + " new dead letters in " + (long) r.param("windowMinutes", 15) + " min");
    }

    private Finding outboxBacklog(AnomalyRule r, Instant now) {
        Date before = Date.from(now.minus(Duration.ofMinutes((long) r.param("olderThanMinutes", 10))));
        Bson q = Filters.and(Filters.in("state", "PENDING", "CLAIMED"), Filters.lt("createdAt", before));
        long total = outbox.countDocuments(q);
        List<Subject> subjects = new ArrayList<>();
        for (Document g : outbox.aggregate(List.of(new Document("$match", q),
                new Document("$group", new Document("_id", "$type").append("n", new Document("$sum", 1)))))) {
            subjects.add(new Subject("OUTBOX", String.valueOf(g.get("_id")), g.get("n") + " waiting"));
        }
        return of(r, total, total, subjects, total + " outbox rows unsent for over " + (long) r.param("olderThanMinutes", 10) + " min");
    }

    private Finding sourceSilent(AnomalyRule r, Instant now) {
        double worst = 0;
        List<Subject> subjects = new ArrayList<>();
        for (Document lane : lanes.find(Filters.and(Filters.eq("mode", "LIVE"), Filters.eq("enabled", true)))) {
            Document st = laneStats.find(Filters.eq("_id", lane.getString("_id"))).first();
            Date last = st != null && st.getDate("updatedAt") != null ? st.getDate("updatedAt") : lane.getDate("updatedAt");
            if (last == null) {
                continue;
            }
            double quiet = Duration.between(last.toInstant(), now).toSeconds() / 60.0;
            worst = Math.max(worst, quiet);
            if (severity(r, quiet) != null) {
                subjects.add(new Subject("LANE", lane.getString("_id"), lane.getString("topic") + ": nothing for "
                        + Math.round(quiet) + " min"));
            }
        }
        return of(r, Math.round(worst), subjects.size(), subjects, subjects.size() + " live source lanes silent");
    }

    // ------------------------------------------------------------------ tracking breaks (005/FR-085..FR-087)

    /** Milestone states in which an entity is still doing or waiting on that step (not between steps). */
    static final List<String> IN_A_STEP = List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "BREACHED", "IN_FALLOUT", "PAUSED");

    /**
     * 005/FR-087: open orders and items with a step completed and one still to do, none running, no open fallout, and
     * no event at all (tracked or not, 003/FR-018) for {@code afterMinutes} of event time. Nothing else sees them: the
     * stuck rule needs a running step, the not-started rule no step done. The measure is the largest number waiting
     * after one step, so one broken hand-off stands out.
     */
    private Finding stalledBetweenSteps(AnomalyRule r) {
        Instant wm = watermark();
        if (wm == null) {
            return of(r, 0, 0, List.of(), "engine not running yet");
        }
        long after = (long) r.param("afterMinutes", 240);
        Date cutoff = Date.from(wm.minus(Duration.ofMinutes(after)));
        Bson q = Filters.and(Filters.eq("status", "IN_PROGRESS"), Filters.lt("lastEventTime", cutoff),
                Filters.eq("closedAt", null), Filters.ne("hasActiveFallout", true),
                Filters.not(Filters.elemMatch("milestones", Filters.in("status", IN_A_STEP))),
                Filters.elemMatch("milestones", Filters.eq("status", "COMPLETED")),
                Filters.elemMatch("milestones", Filters.eq("status", "PENDING")));
        List<Document> candidates = views.find(q)
                .projection(Projections.include("_id", "orderType", "lastEventTime", "milestones"))
                .sort(Sorts.ascending("lastEventTime")).limit(MAX_SCAN).into(new ArrayList<>());
        Map<String, Date> untracked = activity.lastActivity(candidates.stream().map(d -> d.getString("_id")).toList());
        Map<String, List<Document>> byStep = new java.util.LinkedHashMap<>();
        Map<String, String> labels = new java.util.HashMap<>();
        for (Document v : candidates) {
            Date last = latest(v.getDate("lastEventTime"), untracked.get(v.getString("_id")));
            if (last != null && !last.before(cutoff)) {
                continue; // busy on tasks no workflow tracks
            }
            Document done = lastCompleted(v);
            String key = done == null ? "?" : String.valueOf(done.getString("templateId"));
            labels.putIfAbsent(key, done == null ? "a step" : label(done));
            v.put("quietSince", last);
            byStep.computeIfAbsent(key, k -> new ArrayList<>()).add(v);
        }
        List<Map.Entry<String, List<Document>>> groups = new ArrayList<>(byStep.entrySet());
        groups.sort((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()));
        long total = groups.stream().mapToLong(g -> g.getValue().size()).sum();
        List<Subject> subjects = new ArrayList<>();
        for (Map.Entry<String, List<Document>> g : groups) {
            if (subjects.size() < MAX_SUBJECTS) {
                Date oldest = g.getValue().get(0).getDate("quietSince");
                subjects.add(new Subject("MILESTONE", g.getKey(), "After " + labels.get(g.getKey()) + ": "
                        + g.getValue().size() + " waiting for the next step" + (oldest == null ? "" : ", quiet since " + oldest.toInstant())));
            }
        }
        for (Map.Entry<String, List<Document>> g : groups) {
            for (Document v : g.getValue()) {
                if (subjects.size() < MAX_SUBJECTS) {
                    subjects.add(new Subject("ENTITY", v.getString("_id"), "after " + labels.get(g.getKey()) + ", no event since "
                            + (v.getDate("quietSince") == null ? "it started" : v.getDate("quietSince").toInstant())));
                }
            }
        }
        long worst = groups.isEmpty() ? 0 : groups.get(0).getValue().size();
        String detail = total + " waiting between steps with no event for " + after + " min"
                + (groups.isEmpty() ? "" : "; most after " + labels.get(groups.get(0).getKey()) + " (" + worst + ")");
        return of(r, worst, total, subjects, detail);
    }

    private static Document lastCompleted(Document v) {
        @SuppressWarnings("unchecked")
        List<Document> ms = (List<Document>) v.get("milestones", List.class);
        Document best = null;
        for (Document m : ms == null ? List.<Document>of() : ms) {
            if ("COMPLETED".equals(m.getString("status")) && (best == null
                    || (m.getDate("completedAt") != null && (best.getDate("completedAt") == null
                    || m.getDate("completedAt").after(best.getDate("completedAt")))))) {
                best = m;
            }
        }
        return best;
    }

    private static String label(Document m) {
        return m.getString("displayName") != null ? m.getString("displayName") : m.getString("templateId");
    }

    /** The hours compared: the last {@code windowHours} complete clock hours, and the same hours on earlier days. */
    record Windows(List<Instant> window, List<List<Instant>> days) {
        List<Instant> all() {
            List<Instant> out = new ArrayList<>(window);
            days.forEach(out::addAll);
            return out;
        }

        static Windows of(AnomalyRule r, Instant now) {
            int hours = (int) Math.max(1, Math.min(24, r.param("windowHours", 3)));
            int baselineDays = (int) Math.max(1, Math.min(14, r.param("baselineDays", 7)));
            Instant end = com.jeopardy.engine.store.lanes.FlowStatsStore.hourOf(now);
            List<Instant> window = new ArrayList<>();
            for (int h = 1; h <= hours; h++) {
                window.add(end.minus(Duration.ofHours(h)));
            }
            List<List<Instant>> days = new ArrayList<>();
            for (int d = 1; d <= baselineDays; d++) {
                Duration back = Duration.ofDays(d);
                days.add(window.stream().map(t -> t.minus(back)).toList());
            }
            return new Windows(window, days);
        }
    }

    /** Per key: the window's total, and the average over the earlier days that have any data of this kind. */
    record Compared(Map<String, long[]> window, Map<String, double[]> usual, int daysWithData) {
    }

    private static Compared compare(List<com.jeopardy.engine.store.lanes.FlowStatsStore.Row> rows, Windows w,
                                    java.util.function.Function<com.jeopardy.engine.store.lanes.FlowStatsStore.Row, long[]> values) {
        java.util.Set<Instant> inWindow = new java.util.HashSet<>(w.window());
        Map<Instant, Integer> dayOf = new java.util.HashMap<>();
        for (int d = 0; d < w.days().size(); d++) {
            for (Instant h : w.days().get(d)) {
                dayOf.put(h, d);
            }
        }
        Map<String, long[]> window = new java.util.HashMap<>();
        Map<String, long[]> earlier = new java.util.HashMap<>();
        java.util.Set<Integer> days = new java.util.HashSet<>();
        for (com.jeopardy.engine.store.lanes.FlowStatsStore.Row row : rows) {
            long[] v = values.apply(row);
            Map<String, long[]> target;
            if (inWindow.contains(row.hour())) {
                target = window;
            } else if (dayOf.containsKey(row.hour())) {
                target = earlier;
                days.add(dayOf.get(row.hour()));
            } else {
                continue;
            }
            long[] acc = target.computeIfAbsent(row.key(), k -> new long[v.length]);
            for (int i = 0; i < v.length; i++) {
                acc[i] += v[i];
            }
        }
        Map<String, double[]> usual = new java.util.HashMap<>();
        earlier.forEach((k, v) -> {
            double[] avg = new double[v.length];
            for (int i = 0; i < v.length; i++) {
                avg[i] = (double) v[i] / days.size();
            }
            usual.put(k, avg);
        });
        return new Compared(window, usual, days.size());
    }

    private Finding learning(AnomalyRule r, int have) {
        int need = (int) r.param("minBaselineDays", 3);
        return of(r, 0, 0, List.of(), "still learning what is usual: " + have + " of " + need + " days of history");
    }

    /**
     * 005/FR-085: for every start and complete trigger of the steps in the current published workflows, events
     * matching it in the last hours against the same hours on earlier days (003/FR-051). The measure is the largest
     * drop in percent among steps usually seen at least {@code minExpected} times in the window: 100 means not seen
     * at all. It catches a task renamed or a payload changed at the source, which no other rule sees: the step simply
     * never starts, and on an ENFORCE lane its events are now untracked and stop at the processor.
     */
    private Finding stepTriggerSilent(AnomalyRule r, Instant now) {
        Map<String, String> current = currentSteps();
        if (current.isEmpty()) {
            return of(r, 0, 0, List.of(), "no published workflow");
        }
        Windows w = Windows.of(r, now);
        Compared c = compare(flow.rows(com.jeopardy.engine.store.lanes.FlowStatsStore.STEP, w.all()), w,
                row -> new long[]{row.n()});
        if (c.daysWithData() < (int) r.param("minBaselineDays", 3)) {
            return learning(r, c.daysWithData());
        }
        double minExpected = r.param("minExpected", 20);
        double worst = 0;
        int watched = 0;
        List<Subject> subjects = new ArrayList<>();
        List<String> keys = new ArrayList<>(current.keySet());
        java.util.Collections.sort(keys);
        for (String key : keys) {
            double usual = c.usual().containsKey(key) ? c.usual().get(key)[0] : 0;
            if (usual < minExpected) {
                continue; // too rare to judge in this window, or new
            }
            watched++;
            long seen = c.window().containsKey(key) ? c.window().get(key)[0] : 0;
            double drop = Math.round(Math.max(0, 1 - seen / usual) * 1000) / 10.0;
            worst = Math.max(worst, drop);
            if (severity(r, drop) != null && subjects.size() < MAX_SUBJECTS) {
                subjects.add(new Subject("STEP", key, current.get(key) + ": " + seen + " in the last " + w.window().size()
                        + " h, usually " + Math.round(usual) + ". Check the OMS task name and this step's trigger"));
            }
        }
        String detail = subjects.isEmpty() ? watched + " steps seen as usual"
                : subjects.size() + " of " + watched + " steps seen much less than usual";
        return of(r, worst, subjects.size(), subjects, detail);
    }

    /**
     * 005/FR-086: per live lane, the share of signal events no workflow tracks in the last hours against the same
     * hours on earlier days. The measure is the largest change in percentage points, either way, among lanes with at
     * least {@code minEvents} signal events in both. Up: the OMS added or renamed tasks; down: a new step is tracked.
     */
    private Finding untrackedShift(AnomalyRule r, Instant now) {
        Windows w = Windows.of(r, now);
        Compared c = compare(flow.rows(com.jeopardy.engine.store.lanes.FlowStatsStore.LANE, w.all()), w,
                row -> new long[]{row.needed(), row.untracked()});
        if (c.daysWithData() < (int) r.param("minBaselineDays", 3)) {
            return learning(r, c.daysWithData());
        }
        double minEvents = r.param("minEvents", 200);
        double worst = 0;
        List<Subject> subjects = new ArrayList<>();
        List<String> lanesSeen = new ArrayList<>(c.window().keySet());
        java.util.Collections.sort(lanesSeen);
        for (String lane : lanesSeen) {
            long[] now3 = c.window().get(lane);
            double[] usual = c.usual().get(lane);
            double nowTotal = now3[0] + now3[1];
            double usualTotal = usual == null ? 0 : usual[0] + usual[1];
            if (nowTotal < minEvents || usualTotal < minEvents) {
                continue;
            }
            double nowShare = now3[1] / nowTotal * 100;
            double usualShare = usual[1] / usualTotal * 100;
            double shift = Math.round(Math.abs(nowShare - usualShare) * 10) / 10.0;
            worst = Math.max(worst, shift);
            if (severity(r, shift) != null && subjects.size() < MAX_SUBJECTS) {
                subjects.add(new Subject("LANE", lane, "untracked " + Math.round(nowShare) + "% of signal events in the last "
                        + w.window().size() + " h, usually " + Math.round(usualShare) + "%"
                        + (nowShare > usualShare ? ". New or renamed OMS tasks? See lanes report" : "")));
            }
        }
        return of(r, worst, subjects.size(), subjects, subjects.isEmpty() ? "untracked share as usual on every lane"
                : subjects.size() + " lanes with a changed untracked share");
    }

    /** The steps of the newest publication (what is configured now), as key to "name (start|complete)". */
    Map<String, String> currentSteps() {
        com.jeopardy.engine.store.ConfigStore.Publication p = configs.latest().orElse(null);
        if (p == null || p.bundleJson() == null) {
            return Map.of();
        }
        String id = p.bundleVersion() + "@" + (p.publishedAt() == null ? 0 : p.publishedAt().getTime());
        Steps cached = steps;
        if (id.equals(cached.id())) {
            return cached.names();
        }
        Map<String, String> names = new java.util.LinkedHashMap<>();
        com.jeopardy.engine.core.engine.CompiledBlueprintRegistry reg =
                com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.parse(p.bundleJson());
        for (com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.TemplateSpec t : reg.getTemplates()) {
            String name = t.getDefaultDisplayName() != null ? t.getDefaultDisplayName() : t.getTemplateId();
            if (t.getStartTriggers() != null && !t.getStartTriggers().isEmpty()) {
                names.put(com.jeopardy.engine.core.engine.Relevance.key(t.getTemplateId(), "START"), name + " (start)");
            }
            if (t.getCompleteTriggers() != null && !t.getCompleteTriggers().isEmpty()) {
                names.put(com.jeopardy.engine.core.engine.Relevance.key(t.getTemplateId(), "COMPLETE"), name + " (complete)");
            }
        }
        steps = new Steps(id, Map.copyOf(names));
        return names;
    }

    private record Steps(String id, Map<String, String> names) {
    }

    private static String trim(String s) {
        return s == null ? "" : s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
