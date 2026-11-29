package com.jeopardy.engine.store;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * {@code dead_letters}: events that could not be parsed, mapped, correlated or processed (spec 002, FR-026).
 *
 * <p>Keyed by source position ({@code topic:partition:offset}), so parking the same record twice (redelivery) keeps
 * one entry. Unresolved entries never expire (constitution I): only {@code resolvedAt}, set on resolve, has a TTL.
 */
public final class DeadLetterStore {

    public static final String COLLECTION = "dead_letters";

    public enum Stage { PARSE, MAPPING, CORRELATION, PROCESSING }

    public record DeadLetter(String id, Stage stage, String reason, String sourceTopic, int partition, long offset,
                             String processDefinitionKey, String eventId, Date retryUntil) {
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
        boolean retry = dl.retryUntil() != null && dl.retryUntil().after(now);
        letters.updateOne(Filters.eq("_id", dl.id()),
                Updates.combine(
                        Updates.setOnInsert("createdAt", now),
                        Updates.setOnInsert("attempts", 0),
                        Updates.set("stage", dl.stage().name()),
                        Updates.set("reason", dl.reason()),
                        Updates.set("status", retry ? "RETRYING" : "PARKED"),
                        Updates.set("sourceTopic", dl.sourceTopic()),
                        Updates.set("partition", dl.partition()),
                        Updates.set("offset", dl.offset()),
                        Updates.set("processDefinitionKey", dl.processDefinitionKey()),
                        Updates.set("eventId", dl.eventId()),
                        Updates.set("retryUntil", dl.retryUntil()),
                        Updates.set("nextRetryAt", retry ? now : null),
                        Updates.set("updatedAt", now)),
                new UpdateOptions().upsert(true));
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
