package com.jeopardy.console.journeys;

import com.jeopardy.engine.core.model.JourneyKeys;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The tracker's reads on MongoDB (spec 005, FR-010..FR-014). Same public methods as the Postgres repository it
 * replaces, so {@link TrackerService} and {@link JourneyService} are unchanged. Entities come from
 * {@code entity_views} (written by the engine), fallouts from {@code fallouts}, cases from {@code jeopardy_cases}
 * and the event history from {@code journey_events}.
 */
@Repository
public class TrackerRepository {

    private static final Pattern ID_PREFIX_PATTERN = Pattern.compile("^[A-Za-z]{2,10}-[A-Za-z0-9:_-]+$");
    private static final Pattern TEMPLATE_CODE_CHARS = Pattern.compile("^[A-Za-z0-9_.:-]+$");
    private static final Pattern UPPERCASE_CODE_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_.:-]*_[A-Z0-9_.:-]+$");
    private static final List<String> ATTENTION = List.of("WARNING", "JEOPARDY", "BREACHED", "IN_FALLOUT");
    private static final Map<String, Integer> MILESTONE_RANK = Map.of("IN_FALLOUT", 0, "BREACHED", 1, "JEOPARDY", 2,
            "WARNING", 3, "PAUSED", 4, "IN_PROGRESS", 5, "PENDING", 6, "COMPLETED", 7);

    private final MongoCollection<Document> views;
    private final MongoCollection<Document> fallouts;
    private final MongoCollection<Document> cases;
    private final MongoCollection<Document> events;

    public TrackerRepository(MongoDatabase db) {
        this.db = db;
        EtaEstimator.init(db);
        this.views = db.getCollection("entity_views");
        this.fallouts = db.getCollection("fallouts");
        this.cases = db.getCollection("jeopardy_cases");
        this.events = db.getCollection("journey_events");
    }

    private final MongoDatabase db;

    /**
     * The Overview tiles' own filters (spec 005, FR-079), so a tile opens exactly the orders it counts: AT_RISK is
     * warning or jeopardy and not breached; STUCK is what the stuck-in-milestone rule finds right now.
     */
    private Bson statusFilter(String st) {
        switch (st) {
            case "ATTENTION":
                return Filters.eq("attention", true);
            // 004/FR-049, 005/FR-082: whole orders, by the order's health stamped on each of its records, so a tile
            // opens exactly the orders it counts; a view not yet given orderHealth falls back to its own record
            case "ON_TRACK":
                return orderHealth("ON_TRACK", Filters.or(Filters.eq("health", "ON_TRACK"), Filters.and(Filters.exists("health", false),
                        Filters.in("status", List.of("IN_PROGRESS", "IN_FALLOUT", "PAUSED")), Filters.ne("breachedOpen", true),
                        Filters.ne("breachedLate", true))));
            case "AT_RISK":
                return orderHealth("AT_RISK", Filters.or(Filters.eq("health", "AT_RISK"), Filters.and(Filters.exists("health", false),
                        Filters.in("status", List.of("WARNING", "JEOPARDY")), Filters.ne("breachedOpen", true),
                        Filters.ne("breachedLate", true))));
            case "OPEN": // in flight: not yet completed or cancelled
                return Filters.and(Filters.eq("closedAt", null),
                        Filters.in("status", com.jeopardy.console.analytics.OverviewKpiService.OPEN_STATUSES));
            case "NOT_STARTED":
                return orderHealth("NOT_STARTED", Filters.and(Filters.eq("health", "NOT_STARTED"), Filters.eq("closedAt", null)));
            case "BREACHED":
                return orderHealth("BREACHED", Filters.or(Filters.eq("health", "BREACHED"), Filters.and(Filters.exists("health", false),
                        Filters.or(Filters.eq("status", "BREACHED"), Filters.eq("breachedOpen", true),
                                Filters.and(Filters.eq("breachedLate", true), Filters.ne("status", "COMPLETED"),
                                        Filters.ne("status", "CANCELLED"))))));
            case "STUCK": {
                com.jeopardy.console.anomalies.AnomalyDetectors detectors = new com.jeopardy.console.anomalies.AnomalyDetectors(db);
                java.time.Instant wm = detectors.watermark();
                com.jeopardy.console.anomalies.AnomalyRule rule = new com.jeopardy.console.anomalies.AnomalyRuleStore(db).all().stream()
                        .filter(r -> com.jeopardy.console.anomalies.AnomalyRule.STUCK_IN_MILESTONE.equals(r.kind())).findFirst().orElse(null);
                List<String> keys = wm == null || rule == null ? List.of()
                        : detectors.stuckEntities(rule, wm, null).stream().map(d -> d.getString("_id")).toList();
                return Filters.in("_id", keys);
            }
            default:
                return Filters.eq("status", st);
        }
    }

    private static Bson orderHealth(String health, Bson legacy) {
        return Filters.or(Filters.eq("orderHealth", health), Filters.and(Filters.exists("orderHealth", false), legacy));
    }

    /** All the filters of the tracker queue (US2.1). */
    public QueueSearchResponse searchQueue(String q, String status, String orderFamily, String orderType, String itemType,
                                           String accountType, String channel, String region, Boolean hasActiveFallout,
                                           String errorCode, String assignedQueue, String customerId,
                                           Map<String, String> dimensions, Instant from, Instant to, String sortBy,
                                           int limit, int offset, String milestone, MilestoneStatusFilter milestoneStatus,
                                           JourneyScope journeyScope) {
        long startNs = System.nanoTime();
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = com.jeopardy.console.common.IndexedSearch.offset(offset);
        MilestoneStatusFilter ms = milestoneStatus != null ? milestoneStatus : MilestoneStatusFilter.ANY;
        JourneyScope scope = journeyScope != null ? journeyScope : JourneyScope.ALL;
        String trimmedMilestone = milestone != null && !milestone.isBlank() ? milestone.trim() : null;

        List<Bson> and = new ArrayList<>();
        if (from != null) {
            and.add(Filters.gte("createdAt", Date.from(from)));
        }
        if (to != null) {
            and.add(Filters.lte("createdAt", Date.from(to)));
        }
        if (q != null && !q.isBlank()) {
            and.add(searchFilter(q.trim()));
        }
        if (status != null && !status.isBlank()) {
            String st = status.trim().toUpperCase(Locale.ROOT);
            and.add(statusFilter(st));
        }
        eq(and, "orderFamily", orderFamily);
        eq(and, "orderType", orderType);
        eq(and, "itemType", itemType);
        eq(and, "accountType", accountType);
        eq(and, "channel", channel);
        eq(and, "region", region);
        if (hasActiveFallout != null) {
            and.add(Filters.eq("hasActiveFallout", hasActiveFallout));
        }
        if (scope != JourneyScope.ALL) {
            and.add(Filters.eq("journeyRole", scope.filterValue()));
        }
        if (errorCode != null && !errorCode.isBlank()) {
            and.add(Filters.eq("errorCodes", errorCode.trim()));
        }
        if (assignedQueue != null && !assignedQueue.isBlank()) {
            List<String> keys = fallouts.distinct("entityKey", Filters.eq("team", assignedQueue.trim()), String.class)
                    .into(new ArrayList<>());
            and.add(Filters.in("_id", keys));
        }
        eq(and, "customerId", customerId);
        if (dimensions != null) {
            dimensions.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                    and.add(Filters.eq("attributes." + k.trim(), v.trim()));
                }
            });
        }
        Bson milestoneMatch = milestoneMatch(trimmedMilestone, ms);
        if (milestoneMatch != null) {
            and.add(Filters.elemMatch("milestones", milestoneMatch));
        }
        Bson filter = and.isEmpty() ? new Document() : Filters.and(and);
        Bson sort = switch (sortBy != null ? sortBy.trim().toLowerCase(Locale.ROOT) : "attention") {
            case "newest" -> Sorts.descending("createdAt", "lastEventTime");
            case "oldest" -> Sorts.ascending("createdAt", "lastEventTime");
            default -> Sorts.orderBy(Sorts.descending("hasActiveFallout"), Sorts.descending("lastEventTime"));
        };
        List<EntitySummaryDto> items = new ArrayList<>();
        for (Document d : views.find(filter).sort(sort).skip(safeOffset).limit(safeLimit)) {
            EntitySummaryDto e = entity(d);
            if (milestoneMatch != null) {
                MatchedMilestoneDto matched = bestMatch(d, trimmedMilestone, ms);
                if (matched != null) {
                    e = e.withMatchedMilestone(matched);
                }
            }
            items.add(e);
        }
        long total = com.jeopardy.console.common.IndexedSearch.count(views, filter); // 005/FR-083: stops at 10,000
        long queryMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        return new QueueSearchResponse(items, com.jeopardy.console.common.IndexedSearch.shown(total), safeLimit, safeOffset,
                queryMs, from, to, com.jeopardy.console.common.IndexedSearch.capped(total));
    }

    public QueueSearchResponse searchQueue(String q, String status, String orderFamily, String orderType, String itemType,
                                           String accountType, String channel, String region, Boolean hasActiveFallout,
                                           String errorCode, String assignedQueue, String customerId,
                                           Map<String, String> dimensions, Instant from, Instant to, String sortBy,
                                           int limit, int offset) {
        return searchQueue(q, status, orderFamily, orderType, itemType, accountType, channel, region, hasActiveFallout,
                errorCode, assignedQueue, customerId, dimensions, from, to, sortBy, limit, offset, null,
                MilestoneStatusFilter.ANY, JourneyScope.ALL);
    }

    public QueueSearchResponse searchQueue(String q, String status, String orderFamily, String orderType, String itemType,
                                           String accountType, String channel, String region, Boolean hasActiveFallout,
                                           String errorCode, String assignedQueue, Map<String, String> dimensions,
                                           Instant from, Instant to, String sortBy, int limit, int offset) {
        return searchQueue(q, status, orderFamily, orderType, itemType, accountType, channel, region, hasActiveFallout,
                errorCode, assignedQueue, null, dimensions, from, to, sortBy, limit, offset);
    }

    public QueueSearchResponse searchQueue(String q, String status, String orderFamily, String orderType, String itemType,
                                           String accountType, String channel, String region, Boolean hasActiveFallout,
                                           Instant from, Instant to, String sortBy, int limit, int offset) {
        return searchQueue(q, status, orderFamily, orderType, itemType, accountType, channel, region, hasActiveFallout,
                null, null, Map.of(), from, to, sortBy, limit, offset);
    }

    public QueueSearchResponse searchQueue(String q, String status, String orderFamily, String orderType,
                                           String accountType, Boolean hasActiveFallout, int limit, int offset) {
        return searchQueue(q, status, orderFamily, orderType, null, accountType, null, null, hasActiveFallout, null, null,
                "attention", limit, offset);
    }

    /**
     * 005/FR-083: the search box, on indexes only. An identifier (order, item, customer, subscriber, journey) matches by
     * prefix; a word matches the order and item types that contain it (resolved to their exact values first). Order
     * numbers are stored upper case; a journey id "JRN-ORD-1" is the order "ORD-1".
     */
    public Bson searchFilter(String term) {
        String up = term.toUpperCase(Locale.ROOT);
        String order = up.startsWith("JRN-") ? up.substring(4) : up;
        List<Bson> any = new ArrayList<>();
        any.add(com.jeopardy.console.common.IndexedSearch.prefix("_id", order));
        if (looksLikeIdPrefix(term)) {
            any.add(com.jeopardy.console.common.IndexedSearch.prefix("customerId", term));
            if (!up.equals(term)) {
                any.add(com.jeopardy.console.common.IndexedSearch.prefix("customerId", up));
            }
            any.add(com.jeopardy.console.common.IndexedSearch.prefix("subscriberId", term));
        } else {
            List<String> orderTypes = com.jeopardy.console.common.IndexedSearch.valuesContaining(views, "orderType", term);
            List<String> itemTypes = com.jeopardy.console.common.IndexedSearch.valuesContaining(views, "itemType", term);
            if (!orderTypes.isEmpty()) {
                any.add(Filters.in("orderType", orderTypes));
            }
            if (!itemTypes.isEmpty()) {
                any.add(Filters.in("itemType", itemTypes));
            }
        }
        return any.size() == 1 ? any.get(0) : Filters.or(any);
    }

    static boolean looksLikeIdPrefix(String query) {
        return query != null && !query.trim().isEmpty() && ID_PREFIX_PATTERN.matcher(query.trim()).matches();
    }

    static boolean looksLikeTemplateId(String milestone) {
        if (milestone == null) {
            return false;
        }
        String t = milestone.trim();
        if (t.isEmpty() || !TEMPLATE_CODE_CHARS.matcher(t).matches()) {
            return false;
        }
        String upper = t.toUpperCase(Locale.ROOT);
        return upper.startsWith("TMPL_") || upper.startsWith("TPL_") || UPPERCASE_CODE_PATTERN.matcher(t).matches();
    }

    private static Bson milestoneMatch(String milestone, MilestoneStatusFilter ms) {
        List<Bson> m = new ArrayList<>();
        if (milestone != null) {
            if (looksLikeTemplateId(milestone)) {
                m.add(Filters.eq("templateId", milestone));
            } else {
                m.add(Filters.or(Filters.eq("templateId", milestone), Filters.regex("displayName",
                        Pattern.compile("^" + Pattern.quote(milestone), Pattern.CASE_INSENSITIVE))));
            }
        }
        List<String> statuses = statuses(ms);
        if (ms.slaOutcome() != null) {
            // a view written before 004/FR-046 has no outcome; its BREACHED status still means breached and open
            m.add(ms == MilestoneStatusFilter.BREACHED_OPEN
                    ? Filters.or(Filters.eq("slaOutcome", "BREACHED_OPEN"), Filters.eq("status", "BREACHED"))
                    : Filters.eq("slaOutcome", "COMPLETED_LATE"));
        } else if (statuses != null) {
            m.add(Filters.in("status", statuses));
        }
        return m.isEmpty() ? null : Filters.and(m);
    }

    /** The milestone statuses a filter matches; null for ANY. */
    static List<String> statuses(MilestoneStatusFilter ms) {
        return switch (ms) {
            case ANY -> null;
            case ACTIVE -> List.of("IN_PROGRESS", "WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED", "PAUSED");
            case ATTENTION -> List.of("WARNING", "JEOPARDY", "IN_FALLOUT", "BREACHED");
            case BREACHED_OPEN, COMPLETED_LATE -> null;
            default -> List.of(ms.name());
        };
    }

    private static MatchedMilestoneDto bestMatch(Document view, String milestone, MilestoneStatusFilter ms) {
        List<String> statuses = statuses(ms);
        return view.getList("milestones", Document.class, List.of()).stream()
                .filter(m -> milestone == null || milestone.equals(m.getString("templateId"))
                        || (!looksLikeTemplateId(milestone) && m.getString("displayName") != null
                        && m.getString("displayName").toLowerCase(Locale.ROOT).startsWith(milestone.toLowerCase(Locale.ROOT))))
                .filter(m -> statuses == null || statuses.contains(m.getString("status")))
                .filter(m -> ms.slaOutcome() == null || ms.slaOutcome().equals(m.getString("slaOutcome"))
                        || (ms == MilestoneStatusFilter.BREACHED_OPEN && "BREACHED".equals(m.getString("status"))))
                .min(Comparator.comparingInt((Document m) -> MILESTONE_RANK.getOrDefault(m.getString("status"), 8)))
                .map(m -> new MatchedMilestoneDto(m.getString("milestoneId"), m.getString("templateId"),
                        m.getString("displayName"), m.getString("status"), instant(m.getDate("slaBreachAt")),
                        m.getString("lastErrorCode"), m.getString("slaOutcome"),
                        m.get("lateByMs") instanceof Number n ? n.longValue() : null, HealthView.milestone(m)))
                .orElse(null);
    }

    public TimelineHistogramResponse queryTimelineHistogram(String orderFamily, String orderType, String itemType,
                                                            String accountType, String channel, String region,
                                                            Instant from, Instant to) {
        return queryTimelineHistogram(orderFamily, orderType, itemType, accountType, channel, region, from, to,
                JourneyScope.ALL);
    }

    public TimelineHistogramResponse queryTimelineHistogram(String orderFamily, String orderType, String itemType,
                                                            String accountType, String channel, String region,
                                                            Instant from, Instant to, JourneyScope scope) {
        long startNs = System.nanoTime();
        Instant safeTo = to != null ? to : Instant.now();
        Instant safeFrom = from != null ? from : safeTo.minusSeconds(7L * 24L * 3600L);
        long spanHours = Math.max(1L, (safeTo.getEpochSecond() - safeFrom.getEpochSecond()) / 3600L);
        String granularity = spanHours <= 72L ? "hour" : "day";
        long bucketSeconds = "hour".equals(granularity) ? 3600L : 86400L;

        List<Bson> and = new ArrayList<>();
        and.add(Filters.gte("createdAt", Date.from(safeFrom)));
        and.add(Filters.lte("createdAt", Date.from(safeTo)));
        eq(and, "orderFamily", orderFamily);
        eq(and, "orderType", orderType);
        eq(and, "itemType", itemType);
        eq(and, "accountType", accountType);
        eq(and, "channel", channel);
        eq(and, "region", region);
        if (scope != null && scope != JourneyScope.ALL) {
            and.add(Filters.eq("journeyRole", scope.filterValue()));
        }
        Document bucketExpr = new Document("$dateTrunc", new Document("date", "$createdAt").append("unit", granularity));
        List<TimelineHistogramResponse.Bucket> buckets = new ArrayList<>();
        for (Document d : views.aggregate(List.of(
                Aggregates.match(Filters.and(and)),
                Aggregates.group(bucketExpr,
                        Accumulators.sum("total", 1),
                        Accumulators.sum("completed", cond(new Document("$eq", List.of("$status", "COMPLETED")))),
                        Accumulators.sum("attention", cond(new Document("$in", List.of("$status",
                                List.of("WARNING", "JEOPARDY", "BREACHED")))))),
                // fallout: status IN_FALLOUT or an active fallout
                Aggregates.sort(Sorts.ascending("_id"))))) {
            Instant start = d.getDate("_id").toInstant();
            buckets.add(new TimelineHistogramResponse.Bucket(start, start.plusSeconds(bucketSeconds),
                    d.get("total", Number.class).longValue(), d.get("completed", Number.class).longValue(),
                    d.get("attention", Number.class).longValue(), 0L));
        }
        // fallout counts in a second pass (a $group can't OR two fields cheaply without $cond nesting)
        Map<Instant, Long> falloutByBucket = new LinkedHashMap<>();
        for (Document d : views.aggregate(List.of(
                Aggregates.match(Filters.and(Filters.and(and), Filters.or(Filters.eq("status", "IN_FALLOUT"),
                        Filters.eq("hasActiveFallout", true)))),
                Aggregates.group(bucketExpr, Accumulators.sum("n", 1))))) {
            falloutByBucket.put(d.getDate("_id").toInstant(), d.get("n", Number.class).longValue());
        }
        List<TimelineHistogramResponse.Bucket> withFallouts = buckets.stream()
                .map(b -> new TimelineHistogramResponse.Bucket(b.bucketStart(), b.bucketEnd(), b.totalCount(),
                        b.completedCount(), b.attentionCount(), falloutByBucket.getOrDefault(b.bucketStart(), 0L)))
                .toList();
        long total = withFallouts.stream().mapToLong(TimelineHistogramResponse.Bucket::totalCount).sum();
        long queryMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        return new TimelineHistogramResponse(safeFrom, safeTo, granularity, queryMs, total, withFallouts);
    }

    private static Document cond(Document test) {
        return new Document("$cond", List.of(test, 1, 0));
    }

    public List<EntitySummaryDto> findEntitiesByCustomerId(String customerId) {
        return list(Filters.eq("customerId", customerId), Sorts.descending("createdAt"));
    }

    public Optional<EntitySummaryDto> findEntityByKey(String entityKey) {
        Document d = views.find(Filters.eq("_id", entityKey)).first();
        return Optional.ofNullable(d).map(TrackerRepository::entity);
    }

    public List<EntitySummaryDto> findEntitiesByKeys(Collection<String> entityKeys) {
        if (entityKeys == null || entityKeys.isEmpty()) {
            return List.of();
        }
        return list(Filters.in("_id", entityKeys), Sorts.ascending("_id"));
    }

    /** The order and its items: the whole journey of the order ID (plus entities naming it as parent). */
    public List<EntitySummaryDto> findEntitiesByOrderId(String orderId) {
        String root = root(orderId);
        List<EntitySummaryDto> out = list(Filters.or(Filters.eq("journeyKey", root), Filters.eq("parentEntityKey", orderId),
                Filters.eq("journeyId", orderId)), Sorts.ascending("_id"));
        List<EntitySummaryDto> sorted = new ArrayList<>(out);
        sorted.sort(Comparator.comparing((EntitySummaryDto e) -> e.entityKey().equals(orderId) ? 0 : 1)
                .thenComparing(EntitySummaryDto::entityKey));
        return sorted;
    }

    public List<MilestoneDto> findMilestonesByEntityKeys(Collection<String> entityKeys) {
        if (entityKeys == null || entityKeys.isEmpty()) {
            return List.of();
        }
        List<MilestoneDto> out = new ArrayList<>();
        for (Document d : views.find(Filters.in("_id", entityKeys)).projection(Projections.include("milestones", "updatedAt",
                "createdAt")).sort(Sorts.ascending("_id"))) {
            out.addAll(milestones(d));
        }
        return out;
    }

    public List<MilestoneDto> findMilestonesByEntityKey(String entityKey) {
        Document d = views.find(Filters.eq("_id", entityKey)).first();
        return d == null ? List.of() : milestones(d);
    }

    public List<EntityRelationshipDto> findRelationshipsByEntityKeys(Collection<String> entityKeys) {
        if (entityKeys == null || entityKeys.isEmpty()) {
            return List.of();
        }
        return relationships(Filters.or(Filters.in("_id", entityKeys), Filters.in("links.targetEntityKey", entityKeys)));
    }

    public List<EntityRelationshipDto> findRelationshipsByEntityKey(String entityKey) {
        return findRelationshipsByEntityKeys(List.of(entityKey));
    }

    private List<EntityRelationshipDto> relationships(Bson filter) {
        List<EntityRelationshipDto> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Document d : views.find(filter).projection(Projections.include("links", "journeyId", "createdAt"))) {
            for (Document l : d.getList("links", Document.class, List.of())) {
                String key = d.getString("_id") + "|" + l.getString("targetEntityKey") + "|" + l.getString("relationshipType");
                if (seen.add(key)) {
                    out.add(new EntityRelationshipDto(d.getString("_id"), l.getString("targetEntityKey"),
                            l.getString("relationshipType"), l.getString("slaCoupling"), d.getString("journeyId"),
                            instant(d.getDate("createdAt"))));
                }
            }
        }
        return out;
    }

    public List<FalloutDto> findFalloutsByEntityKeys(Collection<String> entityKeys) {
        if (entityKeys == null || entityKeys.isEmpty()) {
            return List.of();
        }
        List<FalloutDto> out = new ArrayList<>();
        for (Document f : fallouts.find(Filters.in("entityKey", entityKeys)).sort(Sorts.descending("openedAt"))) {
            out.add(fallout(f));
        }
        return out;
    }

    public List<FalloutDto> findFalloutsByEntityKey(String entityKey) {
        return findFalloutsByEntityKeys(List.of(entityKey));
    }

    public List<JeopardyCaseDto> findJeopardyCasesByEntityKey(String entityKey) {
        List<JeopardyCaseDto> out = new ArrayList<>();
        for (Document c : cases.find(Filters.and(Filters.eq("journeyKey", root(entityKey)),
                Filters.eq("entityKey", entityKey))).sort(Sorts.descending("openedAt"))) {
            Map<String, Object> meta = new LinkedHashMap<>();
            if (c.getString("message") != null) {
                meta.put("message", c.getString("message"));
            }
            meta.put("paged", Boolean.TRUE.equals(c.getBoolean("paged")));
            out.add(new JeopardyCaseDto(c.getString("_id"), instant(c.getDate("openedAt")), c.getString("entityKey"),
                    c.getString("milestoneId"), c.getString("templateId"), c.getString("severity"), c.getString("reason"),
                    c.getString("status"), null, instant(c.getDate("openedAt")), instant(c.getDate("closedAt")), meta));
        }
        return out;
    }

    /**
     * The entity's canonical events from {@code journey_events} (newest first). They replace the raw ClickHouse
     * payloads of the old timeline: compact, already redacted, and stored with the journey (FR-012).
     */
    public List<RawEventDto> findRawEventsByEntityKey(String entityKey, boolean includeNoise, int rawLimit) {
        int safeLimit = Math.max(1, Math.min(rawLimit, 1000));
        List<RawEventDto> out = new ArrayList<>();
        for (Document e : events.find(Filters.and(Filters.eq("journeyKey", root(entityKey)),
                Filters.eq("entityKey", entityKey))).sort(Sorts.descending("eventTime")).limit(safeLimit)) {
            Document ev = e.get("event", Document.class) == null ? new Document() : e.get("event", Document.class);
            out.add(new RawEventDto(e.getString("_id"), instant(e.getDate("eventTime")), instant(e.getDate("receivedAt")),
                    ev.getString("sourceTopic"), ev.getString("domain"), entityKey, e.getString("journeyKey"),
                    ev.getString("customerId"), ev.getString("processInstanceId"), ev.getString("parentProcessInstanceId"),
                    e.getString("type"), false, ev.getString("errorCode"), ev.toJson()));
        }
        return out;
    }

    // ------------------------------------------------------------------ mapping

    private List<EntitySummaryDto> list(Bson filter, Bson sort) {
        List<EntitySummaryDto> out = new ArrayList<>();
        for (Document d : views.find(filter).sort(sort)) {
            out.add(entity(d));
        }
        return out;
    }

    /**
     * Estimated completion from the remaining steps (005/FR-080), or none when it cannot be worked out (no workflow).
     * Never the engine's stored prediction: that is only the ETA of the step that started last.
     */
    private static Instant eta(Document d, int which) {
        Instant[] e = EtaEstimator.forView(d);
        return e == null ? null : e[which];
    }

    static EntitySummaryDto entity(Document d) {
        Document attrs = d.get("attributes", Document.class);
        Map<String, Object> attributes = attrs == null ? Map.of() : new LinkedHashMap<>(attrs);
        Number bp = d.get("blueprintVersion", Number.class);
        Number prob = d.get("breachProbability", Number.class);
        return new EntitySummaryDto(d.getString("_id"), instant(d.getDate("createdAt")), d.getString("entityLevel"),
                d.getString("orderFamily"), d.getString("orderType"), d.getString("itemType"),
                d.getString("parentEntityKey"), d.getString("customerId"), d.getString("subscriberId"),
                d.getString("accountType"), d.getString("channel"), d.getString("region"), d.getString("journeyId"),
                d.getString("blueprintId"), bp == null ? null : bp.intValue(), d.getString("status"),
                d.getString("severity"), Boolean.TRUE.equals(d.getBoolean("hasActiveFallout")),
                eta(d, 0), eta(d, 1),
                prob == null ? null : prob.doubleValue(), attributes, instant(d.getDate("lastEventTime")),
                instant(d.getDate("updatedAt")), instant(d.getDate("closedAt")), null, HealthView.entity(d),
                d.getString("orderHealth"));
    }

    private static List<MilestoneDto> milestones(Document view) {
        List<MilestoneDto> out = new ArrayList<>();
        for (Document m : view.getList("milestones", Document.class, List.of())) {
            Number hardMin = m.get("hardMinMs", Number.class);
            Number hardMax = m.get("hardMaxMs", Number.class);
            out.add(new MilestoneDto(view.getString("_id"), m.getString("milestoneId"), instant(view.getDate("createdAt")),
                    m.getString("templateId"), m.getString("displayName"), m.getInteger("sequenceNo", 0),
                    m.getString("status"), instant(m.getDate("startedAt")), instant(m.getDate("completedAt")),
                    instant(m.getDate("pausedAt")), m.get("pausedDurationMs", 0L) instanceof Number n ? n.longValue() : 0L,
                    instant(m.getDate("slaWarningAt")), instant(m.getDate("slaJeopardyAt")), instant(m.getDate("slaBreachAt")),
                    null, null, hardMin == null ? null : hardMin.longValue(), hardMax == null ? null : hardMax.longValue(),
                    m.getInteger("retryCount", 0), m.getString("lastErrorCode"), instant(m.getDate("lastEventTime")),
                    instant(view.getDate("updatedAt")),
                    // a view written before 004/FR-046 has no outcome: its BREACHED status still means breached and open
                    m.getString("slaOutcome") != null ? m.getString("slaOutcome") : "BREACHED".equals(m.getString("status")) ? "BREACHED_OPEN" : null,
                    m.get("lateByMs") instanceof Number late ? late.longValue() : null, HealthView.milestone(m)));
        }
        return out;
    }

    static FalloutDto fallout(Document f) {
        Number mttr = f.get("mttrMs", Number.class);
        Map<String, Object> details = new LinkedHashMap<>();
        for (String k : List.of("routedBy", "source", "occurrenceCount", "reopenCount", "engineStatus", "placedBy")) { // placedBy: 004/FR-048
            if (f.get(k) != null) {
                details.put(k, f.get(k));
            }
        }
        return new FalloutDto(f.getString("falloutId"), instant(f.getDate("createdAt")), f.getString("entityKey"), null,
                f.getString("milestoneId"), f.getString("templateId"), f.getString("processInstanceId"),
                f.getString("parentProcessInstanceId"), f.getString("failedActivityId"), f.getString("errorCode"),
                f.getString("engineStatus") != null ? f.getString("engineStatus") : f.getString("status"),
                f.getString("team"), null, instant(f.getDate("openedAt")), instant(f.getDate("resolvedAt")),
                mttr == null ? null : mttr.longValue(), details, instant(f.getDate("updatedAt")));
    }

    private static void eq(List<Bson> and, String field, String value) {
        if (value != null && !value.isBlank()) {
            and.add(Filters.eq(field, value.trim()));
        }
    }

    /** The journey key of any member key (the part before the first ':'). */
    static String root(String key) {
        String r = JourneyKeys.ofEntityKey(key);
        return r == null ? key : r;
    }

    static Instant instant(Date d) {
        return d == null ? null : d.toInstant();
    }
}
