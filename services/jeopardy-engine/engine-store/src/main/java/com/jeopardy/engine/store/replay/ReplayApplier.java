package com.jeopardy.engine.store.replay;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineResult;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.store.EventLog;
import com.jeopardy.engine.store.JourneyStore;
import com.jeopardy.engine.store.JourneyStore.JourneyDocument;
import com.jeopardy.engine.store.JourneyStore.VersionConflictException;
import com.jeopardy.engine.store.OutboxStore;
import com.jeopardy.engine.store.StoreCodec;
import com.jeopardy.engine.store.TimerStore;
import com.jeopardy.engine.store.engine.EntityViewStore;
import com.jeopardy.engine.store.engine.FalloutStore;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Dry-runs and applies the replay of one journey (spec 006, FR-002..FR-008). A dry-run only reads. An apply rebuilds
 * inside one transaction with the journey's version check, so a live event stored meanwhile is part of the rebuild
 * (never lost); it replaces the entities, timers, views and fallouts, closes corrected cases, refreshes the "why"
 * effects and queues the corrected ClickHouse rows. It writes no notification, so nothing reaches Teams.
 */
public final class ReplayApplier {

    static final Set<String> ALERTING = Set.of("WARNING", "JEOPARDY", "BREACHED");
    private static final int MAX_ATTEMPTS = 5;
    private static final TransactionOptions TX = TransactionOptions.builder().writeConcern(WriteConcern.MAJORITY)
            .readConcern(ReadConcern.SNAPSHOT).readPreference(ReadPreference.primary()).build();

    private final MongoClient client;
    private final Supplier<CompiledBlueprintRegistry> allVersions;
    private final JourneyStore journeys;
    private final EventLog events;
    private final TimerStore timers;
    private final OutboxStore outbox;
    private final EntityViewStore views;
    private final FalloutStore fallouts;
    private final MongoCollection<Document> cases;
    private final MongoCollection<Document> outboxDocs;
    private final MongoCollection<Document> falloutDocs;
    private final Duration retention;
    /** Test hook: runs inside the apply transaction just before the journey is saved. */
    private java.util.function.Consumer<ClientSession> beforeSave = s -> { };

    /**
     * @param allVersions every published workflow version (to read live journeys pinned to older versions)
     * @param retention   how long stored events are kept; older journeys have incomplete history and are refused
     */
    public ReplayApplier(MongoClient client, MongoDatabase db, Supplier<CompiledBlueprintRegistry> allVersions,
                         FalloutStore fallouts, Duration retention) {
        this.client = client;
        this.allVersions = allVersions;
        this.journeys = new JourneyStore(db);
        this.events = new EventLog(db);
        this.timers = new TimerStore(db);
        this.outbox = new OutboxStore(db);
        this.views = new EntityViewStore(db);
        this.fallouts = fallouts;
        this.cases = db.getCollection("jeopardy_cases");
        this.outboxDocs = db.getCollection(OutboxStore.COLLECTION);
        this.falloutDocs = db.getCollection(FalloutStore.COLLECTION);
        this.retention = retention;
    }

    void beforeSave(java.util.function.Consumer<ClientSession> hook) {
        this.beforeSave = hook;
    }

    /** The diff a replay of this journey would make; changes nothing. */
    public Document dryRun(String journeyKey, JourneyReplayer replayer, long watermarkMs, long nowMs) {
        JourneyDocument live = journeys.load(null, journeyKey, allVersions.get());
        List<CanonicalEvent> stored = events.forJourney(journeyKey);
        String refused = refusal(live, stored, nowMs);
        if (refused != null) {
            return refusedDiff(journeyKey, refused);
        }
        JourneyReplayer.Rebuilt rebuilt = replayer.rebuild(stored, watermarkMs, nowMs);
        return ReplayDiff.compute(journeyKey, live.entities(), rebuilt.entities());
    }

    /** Rebuilds and replaces the journey in one transaction; returns what changed. */
    public Document apply(String journeyKey, JourneyReplayer replayer, long watermarkMs, long nowMs) {
        VersionConflictException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try (ClientSession session = client.startSession()) {
                return session.withTransaction(() -> applyOnce(session, journeyKey, replayer, watermarkMs, nowMs), TX);
            } catch (VersionConflictException e) {
                last = e; // a live event landed meanwhile: rebuild again, it is now in the stored events
            }
        }
        throw new IllegalStateException("journey " + journeyKey + " kept changing during the replay", last);
    }

    private Document applyOnce(ClientSession session, String journeyKey, JourneyReplayer replayer, long watermarkMs, long nowMs) {
        JourneyDocument doc = journeys.load(session, journeyKey, allVersions.get());
        List<CanonicalEvent> stored = events.forJourney(session, journeyKey);
        String refused = refusal(doc, stored, nowMs);
        if (refused != null) {
            return refusedDiff(journeyKey, refused);
        }
        JourneyReplayer.Rebuilt rebuilt = replayer.rebuild(stored, watermarkMs, nowMs);
        Document diff = ReplayDiff.compute(journeyKey, doc.entities(), rebuilt.entities());
        Date now = new Date(nowMs);

        doc.entities().clear();
        doc.entities().putAll(rebuilt.entities());
        beforeSave.accept(session);
        journeys.save(session, doc, now); // version check: a concurrent live write makes the whole attempt retry
        EngineResult all = new EngineResult(rebuilt.mutations(), List.of(), new TreeSet<>(), new TreeSet<>(), true);
        for (Map.Entry<String, JourneySnapshot> e : rebuilt.entities().entrySet()) {
            timers.sync(session, journeyKey, e.getKey(), e.getValue().timers());
            if (e.getValue().state() != null) {
                views.afterEntity(session, journeyKey, e.getKey(), e.getValue().state(), all, now);
            }
        }
        fallouts.apply(session, journeyKey, rebuilt.mutations(), now); // a team set by routing or a person is kept
        int casesClosed = closeCorrectedCases(session, journeyKey, rebuilt.entities(), now);
        events.replaceEffects(session, rebuilt.effectsByEventId());
        queueAnalytics(session, journeyKey, rebuilt, now);
        return diff.append("casesClosed", casesClosed);
    }

    /** Null when the journey can be rebuilt; otherwise why not (spec 006, FR-008). */
    String refusal(JourneyDocument live, List<CanonicalEvent> stored, long nowMs) {
        if (live.isNew()) {
            return "no such journey";
        }
        if (stored.isEmpty()) {
            return "no stored events";
        }
        if (live.createdAt() != null && live.createdAt().getTime() < nowMs - retention.toMillis() + Duration.ofDays(1).toMillis()) {
            return "older than the stored-event retention (" + retention.toDays() + " days): history is incomplete";
        }
        Set<String> withEvents = new HashSet<>();
        stored.forEach(e -> withEvents.add(e.getEntityKey()));
        for (String entityKey : live.entities().keySet()) {
            if (!withEvents.contains(entityKey)) {
                return "entity " + entityKey + " has no stored events";
            }
        }
        return null;
    }

    private static Document refusedDiff(String journeyKey, String why) {
        return new Document("journeyKey", journeyKey).append("changed", false).append("refused", why)
                .append("breachesClosed", 0).append("breachesAdded", 0).append("entities", List.of());
    }

    /** Closes open cases whose milestone is no longer alerting after the rebuild (spec 006, FR-005). */
    private int closeCorrectedCases(ClientSession session, String journeyKey, Map<String, JourneySnapshot> rebuilt, Date now) {
        int closed = 0;
        for (Document c : cases.find(session, Filters.and(Filters.eq("journeyKey", journeyKey), Filters.eq("status", "OPEN")))) {
            JourneySnapshot snap = rebuilt.get(c.getString("entityKey"));
            EntityState s = snap == null ? null : snap.state();
            EntityState.MilestoneState m = s == null || c.getString("milestoneId") == null ? null
                    : s.getMilestones().get(c.getString("milestoneId"));
            boolean stillAlerting = m != null && ALERTING.contains(m.getStatus()) && s.getClosedAtMs() == null;
            if (!stillAlerting) {
                cases.updateOne(session, Filters.eq("_id", c.get("_id")), Updates.combine(Updates.set("status", "CLOSED"),
                        Updates.set("closedAt", now), Updates.set("updatedAt", now), Updates.set("closeReason", "REPLAY_CORRECTED")));
                closed++;
            }
        }
        return closed;
    }

    /**
     * The journey's analytics rows still waiting in the outbox are superseded (the replacement holds the whole rebuilt
     * history), and one ANALYTICS_REPLACE message carries the entity keys and the rebuilt rows (spec 006, FR-007).
     */
    private void queueAnalytics(ClientSession session, String journeyKey, JourneyReplayer.Rebuilt rebuilt, Date now) {
        outboxDocs.updateMany(session, Filters.and(Filters.eq("journeyKey", journeyKey),
                        Filters.eq("type", OutboxStore.TYPE_ANALYTICS), Filters.eq("state", "PENDING")),
                Updates.combine(Updates.set("state", "SENT"), Updates.set("sentAt", now), Updates.set("supersededByReplay", true)));
        List<Document> rows = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>(rebuilt.entities().keySet());
        for (EntityMutation m : rebuilt.mutations()) {
            if (m.isEmitTelemetry() || m.isHasFalloutUpdate()) {
                Document row = StoreCodec.toDocument(m);
                if (m.isHasFalloutUpdate() && m.getFalloutId() != null) {
                    Document f = falloutDocs.find(session, Filters.eq("_id",
                            FalloutStore.id(journeyKey, m.getEntityKey(), m.getFalloutId()))).first();
                    if (f != null && f.getString("team") != null) {
                        row.append("routedTeam", f.getString("team"));
                    }
                }
                rows.add(row);
            }
        }
        outbox.add(session, OutboxStore.TYPE_ANALYTICS_REPLACE, journeyKey,
                new Document("entityKeys", new ArrayList<>(keys)).append("rows", rows), now);
    }
}
