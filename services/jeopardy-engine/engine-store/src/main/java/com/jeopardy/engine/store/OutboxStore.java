package com.jeopardy.engine.store;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * {@code outbox}: messages written in the same transaction as the state change, delivered later by a relay (spec 002,
 * FR-025). Nothing is ever sent for a change that didn't commit, and nothing committed is lost if the relay is down.
 * Claims use leases, so two relays never send the same message at the same time; a crashed relay's claim expires.
 */
public final class OutboxStore {

    public static final String COLLECTION = "outbox";
    public static final String TYPE_MUTATION = "MUTATION";
    public static final String TYPE_CROSS_ORDER_SIGNAL = "CROSS_ORDER_SIGNAL";
    /** Milestone telemetry and fallout rows for ClickHouse; drained by the analytics writer (spec 007), not the relay. */
    public static final String TYPE_ANALYTICS = "ANALYTICS";
    /** A replayed journey's complete ClickHouse rows, replacing the ones written before (spec 006, FR-007). */
    public static final String TYPE_ANALYTICS_REPLACE = "ANALYTICS_REPLACE";

    public record Message(ObjectId id, String type, String journeyKey, Document payload, String owner) {
    }

    private final MongoCollection<Document> outbox;

    public OutboxStore(MongoDatabase db) {
        this.outbox = db.getCollection(COLLECTION);
    }

    public void add(ClientSession session, String type, String journeyKey, Document payload, Date now) {
        outbox.insertOne(session, new Document("type", type).append("journeyKey", journeyKey)
                .append("state", "PENDING").append("createdAt", now).append("payload", payload));
    }

    /** Claims up to {@code limit} pending (or lease-expired) messages of any type, oldest first. */
    public List<Message> claim(long nowMs, String owner, long leaseMs, int limit) {
        return claim(null, nowMs, owner, leaseMs, limit);
    }

    /** Claims up to {@code limit} pending (or lease-expired) messages of the given types (null: any), oldest first. */
    public List<Message> claim(List<String> types, long nowMs, String owner, long leaseMs, int limit) {
        Date now = new Date(nowMs);
        Bson claimable = Filters.or(Filters.eq("state", "PENDING"),
                Filters.and(Filters.eq("state", "CLAIMED"), Filters.lt("leaseUntil", now)));
        if (types != null) {
            claimable = Filters.and(claimable, Filters.in("type", types));
        }
        List<Message> out = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Document d = outbox.findOneAndUpdate(claimable,
                    Updates.combine(Updates.set("state", "CLAIMED"), Updates.set("leaseOwner", owner),
                            Updates.set("leaseUntil", new Date(nowMs + leaseMs))),
                    new FindOneAndUpdateOptions().sort(Sorts.ascending("createdAt", "_id")).returnDocument(ReturnDocument.AFTER));
            if (d == null) {
                break;
            }
            out.add(new Message(d.getObjectId("_id"), d.getString("type"), d.getString("journeyKey"),
                    d.get("payload", Document.class), owner));
        }
        return out;
    }

    /** Marks every message still claimed by its owner as SENT, in one round trip. @return how many */
    public long markAllSent(List<Message> messages, Date sentAt) {
        if (messages.isEmpty()) {
            return 0;
        }
        String owner = messages.get(0).owner();
        return outbox.updateMany(Filters.and(Filters.in("_id", messages.stream().map(Message::id).toList()),
                        Filters.eq("state", "CLAIMED"), Filters.eq("leaseOwner", owner)),
                Updates.combine(Updates.set("state", "SENT"), Updates.set("sentAt", sentAt), Updates.unset("leaseUntil")))
                .getModifiedCount();
    }

    /** Messages not yet sent (pending or claimed) of one type. */
    public long unsentCount(String type) {
        return outbox.countDocuments(Filters.and(Filters.in("state", "PENDING", "CLAIMED"), Filters.eq("type", type)));
    }

    /** @return false when this owner no longer holds the claim (it expired and another relay took it). */
    public boolean markSent(Message m, Date sentAt) {
        return outbox.updateOne(
                Filters.and(Filters.eq("_id", m.id()), Filters.eq("state", "CLAIMED"), Filters.eq("leaseOwner", m.owner())),
                Updates.combine(Updates.set("state", "SENT"), Updates.set("sentAt", sentAt), Updates.unset("leaseUntil")))
                .getModifiedCount() == 1;
    }
}
