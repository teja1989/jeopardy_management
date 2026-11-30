package com.jeopardy.engine.store.archive;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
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
import java.util.Optional;

/**
 * Raw archive bookkeeping (spec 003, FR-022 to FR-024).
 *
 * <ul>
 *   <li>{@code archive_progress}: per source partition, the offset the archive is complete through.</li>
 *   <li>{@code archive_gaps}: offset ranges the archive is missing, re-filled by the catch-up worker.</li>
 * </ul>
 *
 * <p>Gaps are derived, not logged: a successful write that does not continue from the archived-through offset records
 * the hole before it. One rule covers failed writes, batches dropped while ClickHouse was down, and batches lost in a
 * crash. A partition that goes quiet is covered by {@link #promoteTrailing}.
 */
public final class ArchiveProgressStore {

    public static final String PROGRESS = "archive_progress";
    public static final String GAPS = "archive_gaps";

    public enum GapSource { AUTO, TRAILING, MANUAL }

    public record Gap(String id, String topic, int partition, long fromOffset, long toOffset, String status,
                      String source, Date createdAt, String owner, int attempts, String lastError) {
        static Gap of(Document d) {
            return new Gap(d.getString("_id"), d.getString("topic"), d.getInteger("partition"),
                    ((Number) d.get("fromOffset")).longValue(), ((Number) d.get("toOffset")).longValue(),
                    d.getString("status"), d.getString("source"), d.getDate("createdAt"), d.getString("owner"),
                    d.getInteger("attempts", 0), d.getString("lastError"));
        }
    }

    public record Progress(String topic, int partition, long archivedThrough, Date updatedAt) {
    }

    private static final int CAS_ATTEMPTS = 8;

    private final MongoCollection<Document> progress;
    private final MongoCollection<Document> gaps;

    public ArchiveProgressStore(MongoDatabase db) {
        this.progress = db.getCollection(PROGRESS);
        this.gaps = db.getCollection(GAPS);
    }

    public static String partitionId(String topic, int partition) {
        return topic + ":" + partition;
    }

    /**
     * Called when the journey path first reads a partition: records where archiving starts, so batches that fail
     * before the first successful write are still recognised as a gap. Does nothing if progress already exists.
     */
    public void ensureStarted(String topic, int partition, long firstOffset, Date now) {
        progress.updateOne(Filters.eq("_id", partitionId(topic, partition)),
                Updates.combine(Updates.setOnInsert("topic", topic), Updates.setOnInsert("partition", partition),
                        Updates.setOnInsert("archivedThrough", firstOffset - 1), Updates.setOnInsert("updatedAt", now)),
                new UpdateOptions().upsert(true));
    }

    /**
     * Records a successful write of offsets {@code [from, to]}. If it does not continue from the archived-through
     * offset, the hole in between is recorded as an AUTO gap first.
     *
     * @return the gap recorded, if any
     */
    public Optional<Gap> recordArchived(String topic, int partition, long from, long to, Date now) {
        String id = partitionId(topic, partition);
        for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
            Document d = progress.find(Filters.eq("_id", id)).first();
            if (d == null) {
                try {
                    progress.insertOne(new Document("_id", id).append("topic", topic).append("partition", partition)
                            .append("archivedThrough", to).append("updatedAt", now));
                    return Optional.empty();
                } catch (MongoWriteException e) {
                    if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                        throw e;
                    }
                    continue;
                }
            }
            long through = ((Number) d.get("archivedThrough")).longValue();
            if (to <= through) {
                return Optional.empty(); // already covered (a late write after a rebalance or a catch-up)
            }
            Optional<Gap> gap = Optional.empty();
            if (from > through + 1) {
                gap = Optional.of(addGap(topic, partition, through + 1, from - 1, GapSource.AUTO, now));
            }
            if (progress.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("archivedThrough", through)),
                    Updates.combine(Updates.set("archivedThrough", to), Updates.set("updatedAt", now)))
                    .getModifiedCount() == 1) {
                return gap;
            }
        }
        throw new IllegalStateException("archive progress for " + id + " kept changing; giving up this update");
    }

    /**
     * Covers a partition that went quiet: if nothing was archived since {@code quietBefore} and the consumer group has
     * committed past the archived offset, the trailing range becomes a TRAILING gap and progress moves to the end.
     *
     * @param committedNext the group's committed offset (the next offset it will read)
     */
    public Optional<Gap> promoteTrailing(String topic, int partition, long committedNext, Date quietBefore, Date now) {
        String id = partitionId(topic, partition);
        Document d = progress.find(Filters.eq("_id", id)).first();
        if (d == null) {
            return Optional.empty();
        }
        long through = ((Number) d.get("archivedThrough")).longValue();
        Date updatedAt = d.getDate("updatedAt");
        if (committedNext - 1 <= through || updatedAt == null || !updatedAt.before(quietBefore)) {
            return Optional.empty();
        }
        Gap gap = addGap(topic, partition, through + 1, committedNext - 1, GapSource.TRAILING, now);
        if (progress.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("archivedThrough", through),
                        Filters.eq("updatedAt", updatedAt)),
                Updates.combine(Updates.set("archivedThrough", committedNext - 1), Updates.set("updatedAt", now)))
                .getModifiedCount() == 0) {
            // A live write moved progress meanwhile; it will record its own gap. Withdraw ours if nobody took it.
            gaps.deleteOne(Filters.and(Filters.eq("_id", gap.id()), Filters.eq("status", "OPEN")));
            return Optional.empty();
        }
        return Optional.of(gap);
    }

    /** Adds a gap (idempotent: the same range twice is one gap). */
    public Gap addGap(String topic, int partition, long from, long to, GapSource source, Date now) {
        if (to < from) {
            throw new IllegalArgumentException("gap range is empty: " + from + ".." + to);
        }
        String id = topic + ":" + partition + ":" + from + "-" + to;
        Document d = gaps.findOneAndUpdate(Filters.eq("_id", id),
                Updates.combine(Updates.setOnInsert("topic", topic), Updates.setOnInsert("partition", partition),
                        Updates.setOnInsert("fromOffset", from), Updates.setOnInsert("toOffset", to),
                        Updates.setOnInsert("status", "OPEN"), Updates.setOnInsert("source", source.name()),
                        Updates.setOnInsert("createdAt", now), Updates.setOnInsert("attempts", 0)),
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        return Gap.of(d);
    }

    /** Claims the oldest open gap (or one whose owner's lease ran out) for {@code leaseMs}. */
    public Optional<Gap> claimGap(String owner, Date now, long leaseMs) {
        Document d = gaps.findOneAndUpdate(
                Filters.or(Filters.eq("status", "OPEN"),
                        Filters.and(Filters.eq("status", "CLAIMED"), Filters.lt("leaseUntil", now))),
                Updates.combine(Updates.set("status", "CLAIMED"), Updates.set("owner", owner),
                        Updates.set("leaseUntil", new Date(now.getTime() + leaseMs)), Updates.inc("attempts", 1)),
                new FindOneAndUpdateOptions().sort(Sorts.ascending("createdAt")).returnDocument(ReturnDocument.AFTER));
        return Optional.ofNullable(d).map(Gap::of);
    }

    /** @return false if the claim was lost (another owner took over after the lease ran out) */
    public boolean extendLease(String gapId, String owner, Date until) {
        return gaps.updateOne(Filters.and(Filters.eq("_id", gapId), Filters.eq("owner", owner), Filters.eq("status", "CLAIMED")),
                Updates.set("leaseUntil", until)).getModifiedCount() == 1;
    }

    /**
     * Finishes a gap: DONE, or EXPIRED when none of its records still existed in Kafka. Records that were past the
     * topic's retention are counted, never silently skipped.
     */
    public boolean completeGap(String gapId, String owner, long archived, long expired, Date now) {
        String status = archived == 0 && expired > 0 ? "EXPIRED" : "DONE";
        return gaps.updateOne(Filters.and(Filters.eq("_id", gapId), Filters.eq("owner", owner), Filters.eq("status", "CLAIMED")),
                Updates.combine(Updates.set("status", status), Updates.set("doneAt", now),
                        Updates.set("archivedRecords", archived), Updates.set("expiredRecords", expired),
                        Updates.unset("leaseUntil"))).getModifiedCount() == 1;
    }

    /** Hands a gap back (ClickHouse failed mid-way); it is retried on a later run. */
    public void releaseGap(String gapId, String owner, String error, Date now) {
        gaps.updateOne(Filters.and(Filters.eq("_id", gapId), Filters.eq("owner", owner), Filters.eq("status", "CLAIMED")),
                Updates.combine(Updates.set("status", "OPEN"), Updates.unset("owner"), Updates.unset("leaseUntil"),
                        Updates.set("lastError", error), Updates.set("lastErrorAt", now)));
    }

    public List<Progress> progress() {
        List<Progress> out = new ArrayList<>();
        progress.find().sort(Sorts.ascending("_id")).forEach(d -> out.add(new Progress(d.getString("topic"),
                d.getInteger("partition"), ((Number) d.get("archivedThrough")).longValue(), d.getDate("updatedAt"))));
        return out;
    }

    public List<Gap> gaps(List<String> statuses) {
        List<Gap> out = new ArrayList<>();
        gaps.find(Filters.in("status", statuses)).sort(Sorts.ascending("createdAt")).forEach(d -> out.add(Gap.of(d)));
        return out;
    }

    public long openGapCount() {
        return gaps.countDocuments(Filters.in("status", "OPEN", "CLAIMED"));
    }
}
