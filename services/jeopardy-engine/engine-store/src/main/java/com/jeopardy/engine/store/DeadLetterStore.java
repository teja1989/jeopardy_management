package com.jeopardy.engine.store;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * {@code dead_letters}: events that could not be parsed, mapped, correlated or processed (spec 002, FR-026).
 *
 * <p>Keyed by source position ({@code topic:partition:offset}), so parking the same record twice (redelivery) keeps
 * one entry. Unresolved entries never expire (constitution I): only {@code resolvedAt}, set on resolve, has a TTL.
 */
public final class DeadLetterStore {

    public static final String COLLECTION = "dead_letters";

    public enum Stage { PARSE, MAPPING, CORRELATION, PROCESSING }

    /**
     * A parked record or event. {@code payload} holds what a retry needs (for CORRELATION, the compact canonical
     * event); it is never the raw source payload of an unparseable record, which could not be redacted (spec 003,
     * FR-017). {@code details} carries identifiers and sizes for triage.
     */
    public record DeadLetter(String id, Stage stage, String reason, String sourceTopic, int partition, long offset,
                             String processDefinitionKey, String eventId, Date retryUntil, String laneId,
                             String payload, Map<String, Object> details) {

        /** Spec 002 shape. */
        public DeadLetter(String id, Stage stage, String reason, String sourceTopic, int partition, long offset,
                          String processDefinitionKey, String eventId, Date retryUntil) {
            this(id, stage, reason, sourceTopic, partition, offset, processDefinitionKey, eventId, retryUntil, null,
                    null, null);
        }

        public static String idOf(String topic, int partition, long offset) {
            return topic + ":" + partition + ":" + offset;
        }
    }

    private final MongoCollection<Document> letters;

    public DeadLetterStore(MongoDatabase db) {
        this.letters = db.getCollection(COLLECTION);
    }

    /**
     * Parks a record. With a {@code retryUntil} in the future it is RETRYING (automatic retries until then); otherwise
     * PARKED for a person to look at. Re-parking the same record updates the reason and keeps the first creation time.
     */
    public void park(DeadLetter dl, Date now) {
        parkAll(List.of(dl), now);
    }

    /** Parks many letters in one round trip (spec 003: one write per batch). */
    public void parkAll(List<DeadLetter> dls, Date now) {
        if (dls == null || dls.isEmpty()) {
            return;
        }
        List<UpdateOneModel<Document>> ops = new ArrayList<>();
        for (DeadLetter dl : dls) {
            ops.add(new UpdateOneModel<>(notResolved(dl.id()), parkUpdate(dl, now), new UpdateOptions().upsert(true)));
        }
        try {
            letters.bulkWrite(ops, new BulkWriteOptions().ordered(false));
        } catch (MongoBulkWriteException e) {
            // A letter already RESOLVED doesn't match the filter, so its upsert hits the existing _id: a redelivered
            // record must not revive a letter someone resolved. Anything else is a real failure.
            boolean onlyResolvedHits = e.getWriteErrors().stream().allMatch(w -> w.getCode() == 11000);
            if (!onlyResolvedHits || e.getWriteConcernError() != null) {
                throw e;
            }
        }
    }

    private static Bson notResolved(String id) {
        return Filters.and(Filters.eq("_id", id), Filters.nin("status", "RESOLVED", "DISCARDED"));
    }

    private static Bson parkUpdate(DeadLetter dl, Date now) {
        boolean retry = dl.retryUntil() != null && dl.retryUntil().after(now);
        List<Bson> u = new ArrayList<>();
        u.add(Updates.setOnInsert("createdAt", now));
        u.add(Updates.setOnInsert("attempts", 0));
        u.add(Updates.set("stage", dl.stage().name()));
        u.add(Updates.set("reason", dl.reason()));
        u.add(Updates.set("status", retry ? "RETRYING" : "PARKED"));
        u.add(Updates.set("sourceTopic", dl.sourceTopic()));
        u.add(Updates.set("partition", dl.partition()));
        u.add(Updates.set("offset", dl.offset()));
        u.add(Updates.set("updatedAt", now));
        setOrUnset(u, "processDefinitionKey", dl.processDefinitionKey());
        setOrUnset(u, "eventId", dl.eventId());
        setOrUnset(u, "laneId", dl.laneId());
        setOrUnset(u, "payload", dl.payload());
        setOrUnset(u, "details", dl.details() == null || dl.details().isEmpty() ? null : new Document(dl.details()));
        setOrUnset(u, "retryUntil", retry ? dl.retryUntil() : null);
        setOrUnset(u, "nextRetryAt", retry ? now : null);
        return Updates.combine(u);
    }

    /** Validators type these fields, so absent values are unset rather than stored as null. */
    private static void setOrUnset(List<Bson> u, String field, Object value) {
        u.add(value == null ? Updates.unset(field) : Updates.set(field, value));
    }

    /**
     * Claims due retrying letters of one stage for {@code leaseMs}: another instance can't claim them until the lease
     * runs out, and the owner sets the next attempt with {@link #reschedule} or ends it with {@link #resolve}.
     */
    public List<Document> claimDue(Stage stage, long nowMs, long leaseMs, int limit) {
        Date now = new Date(nowMs);
        List<Document> out = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Document d = letters.findOneAndUpdate(
                    Filters.and(Filters.eq("status", "RETRYING"), Filters.eq("stage", stage.name()),
                            Filters.lte("nextRetryAt", now)),
                    Updates.combine(Updates.set("nextRetryAt", new Date(nowMs + leaseMs)), Updates.inc("attempts", 1),
                            Updates.set("updatedAt", now)),
                    new FindOneAndUpdateOptions().sort(Sorts.ascending("nextRetryAt")).returnDocument(ReturnDocument.AFTER));
            if (d == null) {
                break;
            }
            out.add(d);
        }
        return out;
    }

    /** Sets a retrying letter's next attempt; past its {@code retryUntil} it becomes PARKED instead. */
    public void reschedule(String id, Date nextRetryAt, String reason, Date now) {
        Document d = letters.find(Filters.and(Filters.eq("_id", id), Filters.eq("status", "RETRYING"))).first();
        if (d == null) {
            return;
        }
        Date until = d.getDate("retryUntil");
        boolean park = until == null || !nextRetryAt.before(until);
        letters.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("status", "RETRYING")),
                park ? Updates.combine(Updates.set("status", "PARKED"), Updates.unset("nextRetryAt"),
                        Updates.set("reason", reason), Updates.set("updatedAt", now))
                        : Updates.combine(Updates.set("nextRetryAt", nextRetryAt), Updates.set("reason", reason),
                        Updates.set("updatedAt", now)));
    }

    /** Claims retrying letters whose next attempt is due; each claim pushes its next attempt out by {@code backoffMs}. */
    public List<Document> claimDueRetries(long nowMs, long backoffMs, int limit) {
        Date now = new Date(nowMs);
        List<Document> out = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Document d = letters.findOneAndUpdate(
                    Filters.and(Filters.eq("status", "RETRYING"), Filters.lte("nextRetryAt", now)),
                    Updates.combine(Updates.set("nextRetryAt", new Date(nowMs + backoffMs)), Updates.inc("attempts", 1)),
                    new FindOneAndUpdateOptions().sort(Sorts.ascending("nextRetryAt")).returnDocument(ReturnDocument.AFTER));
            if (d == null) {
                break;
            }
            out.add(d);
        }
        return out;
    }

    /** Moves retrying letters past their deadline to PARKED, for a person to handle. @return how many. */
    public long parkExpired(long nowMs) {
        Date now = new Date(nowMs);
        return letters.updateMany(Filters.and(Filters.eq("status", "RETRYING"), Filters.lt("retryUntil", now)),
                Updates.combine(Updates.set("status", "PARKED"), Updates.unset("nextRetryAt"), Updates.set("updatedAt", now)))
                .getModifiedCount();
    }

    public boolean resolve(String id, Date now) {
        return letters.updateOne(Filters.and(Filters.eq("_id", id), Filters.in("status", "RETRYING", "PARKED")),
                Updates.combine(Updates.set("status", "RESOLVED"), Updates.set("resolvedAt", now),
                        Updates.unset("nextRetryAt"))).getModifiedCount() == 1;
    }

    public Document find(String id) {
        return letters.find(Filters.eq("_id", id)).first();
    }
}
