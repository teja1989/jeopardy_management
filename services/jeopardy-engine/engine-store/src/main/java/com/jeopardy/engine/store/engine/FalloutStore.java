package com.jeopardy.engine.store.engine;

import com.jeopardy.engine.core.model.EntityMutation;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@code fallouts}: one routed work item per fallout of an entity (spec 004, FR-020..FR-022), written in the journey's
 * transaction.
 *
 * <p>Ownership contract with the console (spec 005): the engine sets the fields below on every update and the team
 * only on insert; the console owns {@code team} after insert, plus assignee and notes, and never writes the engine's
 * fields.
 */
public final class FalloutStore {

    public static final String COLLECTION = "fallouts";
    private static final Set<String> ACTIVE = Set.of("OPEN", "RETRYING", "IN_QUEUE");

    private final MongoCollection<Document> fallouts;
    private final Supplier<RoutingTable> routing;

    public FalloutStore(MongoDatabase db, Supplier<RoutingTable> routing) {
        this.fallouts = db.getCollection(COLLECTION);
        this.routing = routing;
    }

    public static String id(String journeyKey, String entityKey, String falloutId) {
        return journeyKey + "|" + entityKey + "|" + falloutId;
    }

    /** The schema's status (OPEN, RESOLVED, CANCELLED) for the engine's own status. */
    public static String status(String engineStatus) {
        if (engineStatus == null || ACTIVE.contains(engineStatus)) {
            return "OPEN";
        }
        return "CANCELLED".equals(engineStatus) ? "CANCELLED" : "RESOLVED";
    }

    /** Upserts the fallouts of these mutations. Mutations without a fallout update are ignored. */
    public void apply(ClientSession session, String journeyKey, List<EntityMutation> mutations, Date now) {
        for (EntityMutation m : mutations) {
            if (!m.isHasFalloutUpdate() || m.getFalloutId() == null) {
                continue;
            }
            String status = status(m.getFalloutStatus());
            RoutingTable.Route route = routing.get().route(m.getTemplateId(), m.getLastErrorCode(), m.getAssignedQueue());
            Date openedAt = m.getFalloutOpenedAtMs() != null ? new Date(m.getFalloutOpenedAtMs()) : now;
            List<Bson> u = new ArrayList<>();
            u.add(Updates.setOnInsert("team", route.team()));
            u.add(Updates.setOnInsert("routedBy", route.routedBy().name()));
            u.add(Updates.setOnInsert("routedTeam", route.team())); // where a console move is cleared back to (spec 005)
            u.add(Updates.setOnInsert("createdAt", now));
            u.add(Updates.set("journeyKey", journeyKey));
            u.add(Updates.set("entityKey", m.getEntityKey()));
            u.add(Updates.set("falloutId", m.getFalloutId()));
            u.add(Updates.set("status", status));
            u.add(Updates.set("engineStatus", m.getFalloutStatus()));
            u.add(Updates.set("openedAt", openedAt));
            u.add(Updates.set("updatedAt", now));
            u.add(Updates.set("occurrenceCount", m.getFalloutOccurrenceCount()));
            u.add(Updates.set("reopenCount", m.getFalloutReopenCount()));
            u.add(Updates.set("mttrMs", m.getFalloutMttrMs()));
            setOrUnset(u, "templateId", m.getTemplateId());
            setOrUnset(u, "milestoneId", m.getMilestoneId());
            setOrUnset(u, "errorCode", m.getLastErrorCode());
            setOrUnset(u, "failedActivityId", m.getFailedActivityId());
            setOrUnset(u, "placedBy", m.getFalloutPlacedBy());
            setOrUnset(u, "processInstanceId", m.getFalloutProcessInstanceId());
            setOrUnset(u, "parentProcessInstanceId", m.getFalloutParentProcessInstanceId());
            setOrUnset(u, "assignedQueue", m.getAssignedQueue());
            setOrUnset(u, "source", m.getFalloutSource());
            setOrUnset(u, "orderType", m.getOrderType());
            setOrUnset(u, "customerId", m.getCustomerId());
            setOrUnset(u, "journeyRole", m.getJourneyRole());
            // resolvedAt has a TTL: set only once the fallout is no longer open.
            setOrUnset(u, "resolvedAt", !"OPEN".equals(status)
                    ? new Date(m.getFalloutResolvedAtMs() != null ? m.getFalloutResolvedAtMs() : now.getTime()) : null);
            fallouts.updateOne(session, Filters.eq("_id", id(journeyKey, m.getEntityKey(), m.getFalloutId())),
                    Updates.combine(u), new UpdateOptions().upsert(true));
        }
    }

    static void setOrUnset(List<Bson> u, String field, Object value) {
        u.add(value == null ? Updates.unset(field) : Updates.set(field, value));
    }
}
