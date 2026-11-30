package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.BlueprintSpec;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.engine.TimerTable;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One MongoDB document per journey (a customer order with its items and companion orders), holding the state and
 * active timers of every entity in it (spec 002, FR-022).
 *
 * <p>Saves are compare-and-set on {@code version}: a save based on a stale read fails with
 * {@link VersionConflictException} instead of overwriting someone else's change. Query fields ({@code customerId},
 * {@code status}, {@code severity}, {@code orderType}, {@code closedAt}) are projected from the entities on save.
 */
public final class JourneyStore {

    public static final String COLLECTION = "journeys";

    /** A journey as loaded: its key, the version it was read at, and its entities by entity key. */
    public static final class JourneyDocument {
        private final String journeyKey;
        private final long version;
        private final Date createdAt;
        private final Map<String, JourneySnapshot> entities;
        /** 005/FR-082: the order's health as stored with the journey when it was read, and as written by save */
        private String storedOrderHealth;
        private String orderHealth;

        JourneyDocument(String journeyKey, long version, Date createdAt, Map<String, JourneySnapshot> entities) {
            this.journeyKey = journeyKey;
            this.version = version;
            this.createdAt = createdAt;
            this.entities = entities;
        }

        public static JourneyDocument empty(String journeyKey) {
            return new JourneyDocument(journeyKey, 0, null, new LinkedHashMap<>());
        }

        public String journeyKey() {
            return journeyKey;
        }

        /** 0 for a journey that has never been saved. */
        public long version() {
            return version;
        }

        public boolean isNew() {
            return version == 0;
        }

        /** The entity's snapshot, created empty when the journey has not seen this entity yet. */
        public JourneySnapshot entity(String entityKey) {
            return entities.computeIfAbsent(entityKey, k -> new JourneySnapshot());
        }

        public Date createdAt() {
            return createdAt;
        }

        public Map<String, JourneySnapshot> entities() {
            return entities;
        }

        /** The order's health when the journey was read (null for a journey stored before it was kept). */
        public String storedOrderHealth() {
            return storedOrderHealth;
        }

        /** The order's health as written by the last {@link JourneyStore#save}. */
        public String orderHealth() {
            return orderHealth;
        }
    }

    /** The stored journey changed since it was read. Reload and retry. */
    public static final class VersionConflictException extends RuntimeException {
        public VersionConflictException(String journeyKey, long expected) {
            super("journey " + journeyKey + " is no longer at version " + expected, null, false, false);
        }
    }

    /** A stored entity is pinned to a workflow version the registry doesn't know. Never guessed (no fallback). */
    public static final class UnknownWorkflowVersionException extends RuntimeException {
        public UnknownWorkflowVersionException(String entityKey, String blueprintId, int version) {
            super("entity " + entityKey + " is pinned to workflow " + blueprintId + " v" + version
                    + ", which is not in the loaded config publications");
        }
    }

    private final MongoCollection<Document> journeys;

    public JourneyStore(MongoDatabase db) {
        this.journeys = db.getCollection(COLLECTION);
    }

    public JourneyDocument load(ClientSession session, String journeyKey, CompiledBlueprintRegistry registry) {
        Document d = session == null
                ? journeys.find(Filters.eq("_id", journeyKey)).first()
                : journeys.find(session, Filters.eq("_id", journeyKey)).first();
        if (d == null) {
            return JourneyDocument.empty(journeyKey);
        }
        Map<String, JourneySnapshot> entities = new LinkedHashMap<>();
        for (Document e : d.getList("entities", Document.class, List.of())) {
            String entityKey = e.getString("entityKey");
            EntityState state = e.get("state", Document.class) == null ? null
                    : StoreCodec.entityState(e.get("state", Document.class));
            if (state != null && state.getBlueprintId() != null) {
                BlueprintSpec bp = registry.getExactBlueprintVersion(state.getBlueprintId(), state.getBlueprintVersion());
                if (bp == null) {
                    throw new UnknownWorkflowVersionException(entityKey, state.getBlueprintId(), state.getBlueprintVersion());
                }
                state.setPinnedBlueprint(bp);
            }
            TimerTable timers = new TimerTable();
            for (Document t : e.getList("timers", Document.class, List.of())) {
                timers.put(t.get("dueAt", Number.class).longValue(), t.getString("entries"));
            }
            entities.put(entityKey, new JourneySnapshot(state, timers));
        }
        JourneyDocument doc = new JourneyDocument(journeyKey, d.get("version", Number.class).longValue(), d.getDate("createdAt"), entities);
        doc.storedOrderHealth = d.getString("orderHealth");
        return doc;
    }

    /**
     * Writes the journey if it is still at {@code doc.version()}; returns the new version.
     *
     * @throws VersionConflictException when another writer saved first
     */
    public long save(ClientSession session, JourneyDocument doc, Date now) {
        List<Document> entities = new ArrayList<>();
        EntityState anchor = null;
        boolean allClosed = !doc.entities().isEmpty();
        long closedAt = 0;
        for (Map.Entry<String, JourneySnapshot> e : doc.entities().entrySet()) {
            EntityState s = e.getValue().state();
            List<Document> timers = new ArrayList<>();
            e.getValue().timers().view().forEach((ts, entries) ->
                    timers.add(new Document("dueAt", ts).append("entries", entries)));
            entities.add(new Document("entityKey", e.getKey())
                    .append("state", s == null ? null : StoreCodec.toDocument(s))
                    .append("timers", timers));
            if (s != null && (anchor == null || e.getKey().equals(doc.journeyKey()))) {
                anchor = s;
            }
            boolean closed = s != null && s.getClosedAtMs() != null;
            allClosed &= closed;
            if (closed) {
                closedAt = Math.max(closedAt, s.getClosedAtMs());
            }
        }
        long next = doc.version() + 1;
        // 004/FR-049: the whole order's health, kept with the journey so the views are touched only when it changes
        doc.orderHealth = com.jeopardy.engine.store.engine.EntityViewStore.orderHealth(doc.entities().values().stream()
                .map(JourneySnapshot::state).filter(java.util.Objects::nonNull).toList());
        Document body = new Document("version", next)
                .append("orderHealth", doc.orderHealth)
                .append("entities", entities)
                .append("createdAt", doc.createdAt != null ? doc.createdAt : now)
                .append("updatedAt", now);
        if (anchor != null) {
            body.append("customerId", anchor.getCustomerId())
                    .append("orderType", anchor.getOrderType())
                    .append("status", anchor.getEntityStatus())
                    .append("severity", anchor.getJeopardySeverity());
        }
        if (allClosed) {
            body.append("closedAt", new Date(closedAt));
        }
        if (doc.isNew()) {
            try {
                journeys.insertOne(session, body.append("_id", doc.journeyKey()));
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    throw new VersionConflictException(doc.journeyKey(), 0);
                }
                throw e;
            }
        } else {
            UpdateResult r = journeys.replaceOne(session,
                    Filters.and(Filters.eq("_id", doc.journeyKey()), Filters.eq("version", doc.version())), body);
            if (r.getMatchedCount() != 1) {
                throw new VersionConflictException(doc.journeyKey(), doc.version());
            }
        }
        return next;
    }
}
