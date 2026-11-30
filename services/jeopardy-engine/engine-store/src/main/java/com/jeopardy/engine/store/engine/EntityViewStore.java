package com.jeopardy.engine.store.engine;

import com.jeopardy.engine.core.engine.EngineResult;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.Health;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.core.model.RelatedLink;
import com.jeopardy.engine.store.JourneyStore;
import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code entity_views}: one flat document per entity, for the console's queries (spec 005, FR-010). Written in the
 * event's transaction from the entity's state as saved, so it never disagrees with the journey document.
 */
public final class EntityViewStore implements JourneyUnitOfWork.SideEffect {

    public static final String COLLECTION = "entity_views";
    private static final Set<String> ATTENTION = Set.of("WARNING", "JEOPARDY", "BREACHED", "IN_FALLOUT");

    private final MongoCollection<Document> views;

    public EntityViewStore(MongoDatabase db) {
        this.views = db.getCollection(COLLECTION);
    }

    @Override
    public void apply(ClientSession session, String journeyKey, EngineResult result, Date now) {
        // all the work happens per entity, in afterEntity
    }

    /**
     * The journey path (004/FR-051): the order's health comes from the journey just saved (all its records are in it),
     * is written on this record's view, and the order's other views are touched only when it changed.
     */
    @Override
    public void afterEntity(ClientSession session, JourneyStore.JourneyDocument doc, String entityKey, EntityState s,
                            EngineResult result, Date now) {
        write(session, doc.journeyKey(), entityKey, s, result, now, doc.orderHealth());
        if (doc.orderHealth() != null && !doc.orderHealth().equals(doc.storedOrderHealth())) {
            views.updateMany(session, Filters.and(Filters.eq("journeyKey", doc.journeyKey()),
                    Filters.ne("orderHealth", doc.orderHealth())), new Document("$set", new Document("orderHealth", doc.orderHealth())));
        }
    }

    /** Without the journey (replay): reads the order's views to work out its health. */
    @Override
    public void afterEntity(ClientSession session, String journeyKey, String entityKey, EntityState s, EngineResult result,
                            Date now) {
        write(session, journeyKey, entityKey, s, result, now, null);
        stampOrderHealth(views, session, journeyKey);
    }

    private void write(ClientSession session, String journeyKey, String entityKey, EntityState s, EngineResult result,
                       Date now, String orderHealth) {
        String role = null;
        String anchor = null;
        for (EntityMutation m : result.mutations()) {
            if (entityKey.equals(m.getEntityKey())) {
                role = m.getJourneyRole() != null ? m.getJourneyRole() : role;
                anchor = m.getAnchorOrderId() != null ? m.getAnchorOrderId() : anchor;
            }
        }
        if (role == null) {
            // no mutation for this entity this time (for example a timer that changed nothing visible): keep the stored role
            Document existing = views.find(session, Filters.eq("_id", entityKey))
                    .projection(new Document("journeyRole", 1).append("anchorOrderId", 1)).first();
            if (existing != null) {
                role = existing.getString("journeyRole");
                anchor = anchor != null ? anchor : existing.getString("anchorOrderId");
            }
        }
        Document view = toDocument(journeyKey, entityKey, s, role, anchor, now);
        if (orderHealth != null) {
            view.append("orderHealth", orderHealth);
        }
        views.replaceOne(session, Filters.eq("_id", entityKey), view, new ReplaceOptions().upsert(true));
    }

    /** 004/FR-049: one record's health, as stored on its view. */
    public static String entityHealth(EntityState s) {
        List<String> ms = new ArrayList<>();
        boolean late = false;
        for (EntityState.MilestoneState m : s.getMilestones().values()) {
            ms.add(Health.of(m, s.getLastEventTimeMs()));
            late |= "COMPLETED_LATE".equals(slaOutcome(m));
        }
        return Health.ofEntity(s.getEntityStatus(), ms, late);
    }

    /** 004/FR-049, 005/FR-082: the whole order's health from the states of all its records (the order and its items). */
    public static String orderHealth(java.util.Collection<EntityState> states) {
        List<Health.Part> parts = new ArrayList<>();
        for (EntityState s : states) {
            boolean late = s.getMilestones().values().stream().anyMatch(m -> "COMPLETED_LATE".equals(slaOutcome(m)));
            parts.add(new Health.Part(entityHealth(s), s.getClosedAtMs() == null, late));
        }
        return parts.isEmpty() ? null : Health.ofOrder(parts);
    }

    /**
     * 004/FR-049, 005/FR-082: the order's health, from all its records, on every record of the order, so the Orders
     * filters match whole orders exactly as the Overview tiles count them. Only records whose value changed are
     * written. @return how many records changed
     */
    static long stampOrderHealth(MongoCollection<Document> views, ClientSession session, String journeyKey) {
        List<Health.Part> parts = new ArrayList<>();
        Bson ofOrder = Filters.eq("journeyKey", journeyKey);
        Document fields = new Document("health", 1).append("closedAt", 1).append("breachedLate", 1);
        (session == null ? views.find(ofOrder) : views.find(session, ofOrder)).projection(fields).forEach(d ->
                parts.add(new Health.Part(d.getString("health"), d.get("closedAt") == null,
                        Boolean.TRUE.equals(d.getBoolean("breachedLate")))));
        if (parts.isEmpty()) {
            return 0;
        }
        String h = Health.ofOrder(parts);
        Bson stale = Filters.and(ofOrder, Filters.ne("orderHealth", h));
        Bson set = new Document("$set", new Document("orderHealth", h));
        return (session == null ? views.updateMany(stale, set) : views.updateMany(session, stale, set)).getModifiedCount();
    }

    /**
     * Builds missing entity views from the journey documents (journeys written before the read model existed, spec
     * 005). Existing views are left alone. The journey role is not stored on the journey, so rebuilt views have none
     * until the entity's next event. Views stored before 004/FR-049 get their {@code health} added, and so do running
     * orders that missed an SLA but are not yet shown as breached;
     * every record gets its order's {@code orderHealth}. @return how many views were written or changed
     */
    public static long rebuild(MongoDatabase db) {
        MongoCollection<Document> views = db.getCollection(COLLECTION);
        java.util.Set<String> have = new java.util.HashSet<>();
        java.util.Set<String> noHealth = new java.util.HashSet<>();
        views.find().projection(new Document("_id", 1).append("health", 1).append("breachedLate", 1).append("closedAt", 1))
                .forEach(d -> {
            have.add(d.getString("_id"));
            // no health yet, or a running order that finished a step late but is not shown as breached (the rule
            // before a missed SLA kept the order breached)
            if (d.get("health") == null || Boolean.TRUE.equals(d.getBoolean("breachedLate")) && d.get("closedAt") == null
                    && !"BREACHED".equals(d.getString("health"))) {
                noHealth.add(d.getString("_id"));
            }
        });
        long written = 0;
        Date now = new Date();
        java.util.Set<String> journeyKeys = new java.util.LinkedHashSet<>();
        for (Document j : db.getCollection("journeys").find()) {
            journeyKeys.add(j.getString("_id"));
            for (Document e : j.getList("entities", Document.class, List.of())) {
                String entityKey = e.getString("entityKey");
                Document state = e.get("state", Document.class);
                if (entityKey == null || state == null || have.contains(entityKey) && !noHealth.contains(entityKey)) {
                    continue;
                }
                EntityState s = com.jeopardy.engine.store.StoreCodec.entityState(state);
                Document view = toDocument(j.getString("_id"), entityKey, s, null, null, now);
                if (have.contains(entityKey)) {
                    // 004/FR-049: a view stored before health existed: add health, keep everything else (journey role)
                    views.updateOne(Filters.eq("_id", entityKey), new Document("$set",
                            new Document("health", view.get("health")).append("milestones", view.get("milestones"))));
                } else {
                    views.replaceOne(Filters.eq("_id", entityKey), view, new ReplaceOptions().upsert(true));
                }
                written++;
            }
        }
        long stamped = 0;
        for (String jk : journeyKeys) {
            stamped += stampOrderHealth(views, null, jk); // 005/FR-082: the order's health on each of its records
        }
        return written + stamped;
    }

    static Document toDocument(String journeyKey, String entityKey, EntityState s, String role, String anchor, Date now) {
        Document d = new Document("_id", entityKey).append("journeyKey", journeyKey);
        put(d, "entityLevel", s.getEntityLevel());
        put(d, "orderFamily", s.getOrderFamily());
        put(d, "orderType", s.getOrderType());
        put(d, "itemType", s.getItemType());
        put(d, "parentEntityKey", s.getParentEntityKey());
        put(d, "customerId", s.getCustomerId());
        put(d, "subscriberId", s.getSubscriberId());
        put(d, "accountType", s.getAccountType());
        put(d, "channel", s.getChannel());
        put(d, "region", s.getRegion());
        put(d, "journeyId", s.getJourneyId());
        put(d, "journeyRole", role);
        put(d, "anchorOrderId", anchor);
        put(d, "blueprintId", s.getBlueprintId());
        d.append("blueprintVersion", s.getBlueprintVersion());
        put(d, "status", s.getEntityStatus());
        put(d, "severity", s.getJeopardySeverity());
        d.append("hasActiveFallout", s.isHasActiveFallout());
        d.append("attention", s.isHasActiveFallout() || ATTENTION.contains(s.getEntityStatus()));
        put(d, "predictedP50At", date(s.getPredictedP50AtMs()));
        put(d, "predictedP90At", date(s.getPredictedP90AtMs()));
        d.append("breachProbability", s.getBreachProbability());
        d.append("attributes", s.getAttributes() == null ? new Document() : new Document(new java.util.TreeMap<>(s.getAttributes())));
        d.append("createdAt", new Date(s.getCreatedAtMs() > 0 ? s.getCreatedAtMs() : now.getTime()));
        d.append("lastEventTime", new Date(s.getLastEventTimeMs() > 0 ? s.getLastEventTimeMs() : now.getTime()));
        d.append("updatedAt", now);
        put(d, "closedAt", date(s.getClosedAtMs()));

        Set<String> errorCodes = new LinkedHashSet<>();
        List<Document> milestones = new ArrayList<>();
        s.getMilestones().values().stream().sorted(Comparator.comparingInt(EntityState.MilestoneState::getSequenceNo))
                .forEach(ms -> {
                    Document m = new Document("milestoneId", ms.getMilestoneId());
                    put(m, "templateId", ms.getTemplateId());
                    put(m, "displayName", ms.getDisplayName());
                    m.append("sequenceNo", ms.getSequenceNo());
                    put(m, "domain", ms.getDomain());
                    put(m, "status", ms.getStatus());
                    m.append("health", Health.of(ms, s.getLastEventTimeMs())); // 004/FR-049
                    put(m, "startedAt", date(ms.getStartedAtMs()));
                    put(m, "completedAt", date(ms.getCompletedAtMs()));
                    put(m, "pausedAt", date(ms.getPausedAtMs()));
                    m.append("pausedDurationMs", ms.getPausedDurationMs());
                    put(m, "slaWarningAt", date(ms.getSlaWarningAtMs()));
                    put(m, "slaJeopardyAt", date(ms.getSlaJeopardyAtMs()));
                    put(m, "slaBreachAt", date(ms.getSlaBreachAtMs()));
                    // 004/FR-046: the milestone's own SLA outcome, kept after it completes
                    String outcome = slaOutcome(ms);
                    put(m, "slaOutcome", outcome);
                    put(m, "breachedAt", date(ms.getBreachedAtMs() != null ? ms.getBreachedAtMs()
                            : outcome != null ? ms.getSlaBreachAtMs() : null));
                    if ("COMPLETED_LATE".equals(outcome) && ms.getCompletedAtMs() != null && ms.getSlaBreachAtMs() != null) {
                        m.append("lateByMs", Math.max(0L, ms.getCompletedAtMs() - ms.getSlaBreachAtMs()));
                    }
                    put(m, "hardMinMs", ms.getHardMinMs());
                    put(m, "hardMaxMs", ms.getHardMaxMs());
                    m.append("retryCount", ms.getRetryCount());
                    put(m, "lastErrorCode", ms.getLastErrorCode());
                    put(m, "lastEventTime", ms.getLastEventTimeMs() > 0 ? new Date(ms.getLastEventTimeMs()) : null);
                    m.append("durationMs", ms.getDurationMs());
                    if (ms.getLastErrorCode() != null) {
                        errorCodes.add(ms.getLastErrorCode());
                    }
                    milestones.add(m);
                });
        d.append("milestones", milestones);
        boolean breachedLate = milestones.stream().anyMatch(x -> "COMPLETED_LATE".equals(x.getString("slaOutcome")));
        // 004/FR-049: the order's health, ignoring fallouts (shown as their own badge, from hasActiveFallout); a
        // milestone finished late keeps the running order breached
        d.append("health", Health.ofEntity(s.getEntityStatus(),
                milestones.stream().map(x -> x.getString("health")).toList(), breachedLate));
        d.append("breachedOpen", milestones.stream().anyMatch(x -> "BREACHED_OPEN".equals(x.getString("slaOutcome"))));
        d.append("breachedLate", breachedLate);
        s.getFallouts().values().forEach(f -> {
            if (f.getErrorCode() != null) {
                errorCodes.add(f.getErrorCode());
            }
        });
        d.append("errorCodes", new ArrayList<>(errorCodes));
        List<Document> links = new ArrayList<>();
        if (s.getRelatedLinks() != null) {
            for (RelatedLink l : s.getRelatedLinks()) {
                if (l != null && l.getTargetEntityKey() != null) {
                    Document ld = new Document("targetEntityKey", l.getTargetEntityKey());
                    put(ld, "relationshipType", l.getRelationshipType());
                    put(ld, "slaCoupling", l.getSlaCoupling());
                    links.add(ld);
                }
            }
        }
        d.append("links", links);
        return d;
    }

    private static Date date(Long ms) {
        return ms == null || ms <= 0 ? null : new Date(ms);
    }

    /** Validators and sparse queries prefer absent fields to nulls. */
    private static void put(Document d, String key, Object value) {
        if (value != null) {
            d.append(key, value);
        }
    }

    /**
     * BREACHED_OPEN (deadline passed, still running), COMPLETED_LATE (completed after it), or null (no breach). Cancelled
     * and skipped milestones have no outcome. A milestone stored before 004/FR-046 only has the BREACHED status.
     */
    static String slaOutcome(EntityState.MilestoneState ms) {
        boolean breached = ms.isBreached() || "BREACHED".equals(ms.getStatus());
        if (!breached) {
            return null;
        }
        String st = ms.getStatus();
        if ("COMPLETED".equals(st)) {
            return "COMPLETED_LATE";
        }
        if ("CANCELLED".equals(st) || "SKIPPED".equals(st)) {
            return null;
        }
        return "BREACHED_OPEN";
    }
}
