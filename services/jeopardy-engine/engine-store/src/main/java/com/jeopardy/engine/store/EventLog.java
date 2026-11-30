package com.jeopardy.engine.store;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.EntityMutation;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * The append-only journey event log ({@code journey_events}): the replay backbone (spec 002, FR-023).
 *
 * <p>{@code _id} is the canonical event id, so inserting an event that was already processed fails on the unique key
 * and is reported as a duplicate: that is the engine's idempotency check. Each event stores the effects it caused,
 * which is what the console's "why" panel shows (constitution VIII).
 */
public final class EventLog {

    public static final String COLLECTION = "journey_events";

    private final MongoCollection<Document> events;

    public EventLog(MongoDatabase db) {
        this.events = db.getCollection(COLLECTION);
    }

    /** @return false when an event with this id is already in the log (redelivery), true when appended. */
    public boolean append(ClientSession session, String journeyKey, CanonicalEvent event,
                          List<EntityMutation> effects, Date receivedAt) {
        if (event.getEventId() == null || event.getEventId().isBlank()) {
            throw new IllegalArgumentException("canonical event without an eventId can't be deduplicated");
        }
        Document doc = new Document("_id", event.getEventId())
                .append("journeyKey", journeyKey)
                .append("entityKey", event.getEntityKey())
                .append("eventTime", new Date(event.getEventTimeMs()))
                .append("receivedAt", receivedAt)
                .append("type", event.getEventType() == null ? "UNKNOWN" : event.getEventType())
                .append("event", StoreCodec.toDocument(event))
                .append("effects", effectsOf(effects));
        try {
            events.insertOne(session, doc);
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    /** Every stored event of a journey in event-time order (ties by id), as replay needs it (spec 006). */
    public List<CanonicalEvent> forJourney(String journeyKey) {
        List<CanonicalEvent> out = new ArrayList<>();
        for (Document d : events.find(Filters.eq("journeyKey", journeyKey))
                .sort(Sorts.ascending("eventTime", "_id"))) {
            out.add(StoreCodec.canonicalEvent(d.get("event", Document.class)));
        }
        return out;
    }

    /** As {@link #forJourney(String)}, read inside a transaction (spec 006: replay apply). */
    public List<CanonicalEvent> forJourney(com.mongodb.client.ClientSession session, String journeyKey) {
        List<CanonicalEvent> out = new ArrayList<>();
        for (Document d : events.find(session, Filters.eq("journeyKey", journeyKey)).sort(Sorts.ascending("eventTime", "_id"))) {
            out.add(StoreCodec.canonicalEvent(d.get("event", Document.class)));
        }
        return out;
    }

    /** Replaces each event's stored effects with those of a replay, so the "why" panel explains the rebuilt state. */
    public void replaceEffects(com.mongodb.client.ClientSession session, Map<String, List<EntityMutation>> effectsByEventId) {
        effectsByEventId.forEach((id, effects) -> events.updateOne(session, Filters.eq("_id", id),
                com.mongodb.client.model.Updates.set("effects", effectsOf(effects))));
    }

    /** The stored effects of one event, for the "why" panel. Empty when the event isn't in the log. */
    public List<Document> effects(String eventId) {
        Document d = events.find(Filters.eq("_id", eventId)).first();
        return d == null ? List.of() : d.getList("effects", Document.class, List.of());
    }

    static List<Document> effectsOf(List<EntityMutation> mutations) {
        List<Document> out = new ArrayList<>();
        for (EntityMutation m : mutations) {
            Document e = new Document("entityKey", m.getEntityKey())
                    .append("change", m.getDeltaEventType());
            putIfNotNull(e, "milestoneId", m.getMilestoneId());
            putIfNotNull(e, "milestoneStatus", m.getMilestoneStatus());
            putIfNotNull(e, "entityStatus", m.getEntityStatus());
            putIfNotNull(e, "falloutId", m.getFalloutId());
            putIfNotNull(e, "falloutStatus", m.getFalloutStatus());
            if (m.isHasJeopardyAlert()) {
                e.append("alert", true).append("paged", !m.isAlertPagingSuppressed());
            }
            out.add(e);
        }
        return out;
    }

    private static void putIfNotNull(Document d, String k, Object v) {
        if (v != null) {
            d.append(k, v);
        }
    }
}
