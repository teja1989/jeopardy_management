package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.TimerTable;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code sla_timers}: the scheduler's view of every entity's active SLA timers (spec 002, FR-024).
 *
 * <p>The journey document's timer table is the source of truth; {@link #sync} mirrors it here in the same
 * transaction. Workers claim due timers with a lease ({@link #claimDue}): one atomic find-and-update per timer, so two
 * workers can never claim the same timer, and a crashed worker's claim expires and is picked up again.
 */
public final class TimerStore {

    public static final String COLLECTION = "sla_timers";
    public static final String PENDING = "PENDING";
    public static final String CLAIMED = "CLAIMED";
    public static final String FIRED = "FIRED";

    /** A timer claimed by a worker until {@code leaseUntil}. */
    public record ClaimedTimer(String id, String journeyKey, String entityKey, long dueAtMs, String owner, Date leaseUntil) {
    }

    private final MongoCollection<Document> timers;

    public TimerStore(MongoDatabase db) {
        this.timers = db.getCollection(COLLECTION);
    }

    static String id(String journeyKey, String entityKey, long dueAtMs) {
        return journeyKey + "|" + entityKey + "|" + dueAtMs;
    }

    /** Makes the stored timers of one entity equal to its timer table (adds new, removes gone, leaves claims alone). */
    public void sync(ClientSession session, String journeyKey, String entityKey, TimerTable table) {
        Set<String> wanted = new HashSet<>();
        table.view().forEach((ts, entries) -> {
            String id = id(journeyKey, entityKey, ts);
            wanted.add(id);
            timers.updateOne(session, Filters.eq("_id", id),
                    Updates.combine(
                            Updates.setOnInsert("journeyKey", journeyKey),
                            Updates.setOnInsert("entityKey", entityKey),
                            Updates.setOnInsert("dueAt", new Date(ts)),
                            Updates.setOnInsert("state", PENDING),
                            Updates.set("entries", entries)),
                    new UpdateOptions().upsert(true));
        });
        Bson stale = Filters.and(Filters.eq("journeyKey", journeyKey), Filters.eq("entityKey", entityKey),
                Filters.in("state", PENDING, CLAIMED), Filters.nin("_id", wanted));
        timers.deleteMany(session, stale);
    }

    /**
     * 004/FR-051: writes only the difference between the entity's timer table before and after an event. The table is
     * saved with the journey in the same transaction, so {@code before} is exactly what {@code sla_timers} holds; most
     * events change no timer and cost nothing here. Claimed and fired timers are left alone, as in {@link #sync}.
     */
    public void syncChanges(ClientSession session, String journeyKey, String entityKey, TimerTable before, TimerTable after) {
        after.view().forEach((ts, entries) -> {
            if (!entries.equals(before.get(ts))) {
                timers.updateOne(session, Filters.eq("_id", id(journeyKey, entityKey, ts)),
                        Updates.combine(
                                Updates.setOnInsert("journeyKey", journeyKey),
                                Updates.setOnInsert("entityKey", entityKey),
                                Updates.setOnInsert("dueAt", new Date(ts)),
                                Updates.setOnInsert("state", PENDING),
                                Updates.set("entries", entries)),
                        new UpdateOptions().upsert(true));
            }
        });
        List<String> gone = new java.util.ArrayList<>();
        before.view().keySet().forEach(ts -> {
            if (!after.contains(ts)) {
                gone.add(id(journeyKey, entityKey, ts));
            }
        });
        if (!gone.isEmpty()) {
            timers.deleteMany(session, Filters.and(Filters.in("_id", gone), Filters.in("state", PENDING, CLAIMED)));
        }
    }

    /**
     * Claims up to {@code limit} timers due at or before {@code watermarkMs}, plus claims whose lease expired before
     * {@code nowMs}. Ordered by due time.
     */
    public List<ClaimedTimer> claimDue(long watermarkMs, long nowMs, String owner, long leaseMs, int limit) {
        Date now = new Date(nowMs);
        Date leaseUntil = new Date(nowMs + leaseMs);
        Bson due = Filters.or(
                Filters.and(Filters.eq("state", PENDING), Filters.lte("dueAt", new Date(watermarkMs))),
                Filters.and(Filters.eq("state", CLAIMED), Filters.lt("leaseUntil", now),
                        Filters.lte("dueAt", new Date(watermarkMs))));
        List<ClaimedTimer> out = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Document d = timers.findOneAndUpdate(due,
                    Updates.combine(Updates.set("state", CLAIMED), Updates.set("leaseOwner", owner),
                            Updates.set("leaseUntil", leaseUntil)),
                    new FindOneAndUpdateOptions().sort(Sorts.ascending("dueAt")).returnDocument(ReturnDocument.AFTER));
            if (d == null) {
                break;
            }
            out.add(new ClaimedTimer(d.getString("_id"), d.getString("journeyKey"), d.getString("entityKey"),
                    d.getDate("dueAt").getTime(), owner, leaseUntil));
        }
        return out;
    }

    /** Marks a claimed timer fired, only if this owner still holds the claim. @return false when the claim was lost. */
    public boolean markFired(ClientSession session, ClaimedTimer t, Date firedAt) {
        Bson mine = Filters.and(Filters.eq("_id", t.id()), Filters.eq("state", CLAIMED), Filters.eq("leaseOwner", t.owner()));
        Bson fired = Updates.combine(Updates.set("state", FIRED), Updates.set("firedAt", firedAt),
                Updates.unset("leaseUntil"));
        return (session == null ? timers.updateOne(mine, fired) : timers.updateOne(session, mine, fired))
                .getModifiedCount() == 1;
    }
}
