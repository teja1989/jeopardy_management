package com.jeopardy.engine.store.engine;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * {@code watermarks}: the event-time progress of every journey-topic partition, and the global watermark SLA timers
 * fire behind (spec 004, FR-010, FR-011).
 *
 * <p>Partition documents ({@code _id = <topic>|<partition>}) are written by whichever engine instance owns the
 * partition. The global document ({@code _id = global|<topic>}) only ever moves forward.
 */
public final class WatermarkStore {

    public static final String COLLECTION = "watermarks";

    /**
     * One partition's progress.
     *
     * @param maxEventTimeMs highest canonical event time applied; null until the first record
     * @param lastRecordAtMs wall-clock time of the last record (or of the assignment, before any record)
     * @param caughtUp       the owner's lag on this partition was 0 when written; unknown lag counts as false
     */
    public record Partition(int partition, Long maxEventTimeMs, long lastRecordAtMs, boolean caughtUp, String owner,
                            long updatedAtMs) {
    }

    /** Settings of {@link #compute}. */
    public record Rules(long allowedLatenessMs, long idleTimeoutMs) {
    }

    /** The outcome of one computation: the watermark and why (for health and metrics). */
    public record Global(long watermarkMs, int partitions, int idle, Integer holdingPartition, String reason) {
    }

    private final MongoCollection<Document> marks;

    public WatermarkStore(MongoDatabase db) {
        this.marks = db.getCollection(COLLECTION);
    }

    /**
     * FR-011, as a pure function. {@code partitionCount} is the topic's partition count; a partition with no document
     * yet, or with no record yet while not idle, holds the watermark (returns {@code previous}).
     */
    public static Global compute(int partitionCount, Map<Integer, Partition> docs, long nowMs, Rules rules, long previous) {
        long cap = nowMs - rules.allowedLatenessMs();
        long min = Long.MAX_VALUE;
        Integer holding = null;
        int idle = 0;
        for (int p = 0; p < partitionCount; p++) {
            Partition d = docs.get(p);
            if (d == null) {
                return new Global(previous, partitionCount, idle, p, "partition " + p + " not reported yet");
            }
            if (d.caughtUp() && nowMs - d.lastRecordAtMs() >= rules.idleTimeoutMs()) {
                idle++;
                continue;
            }
            if (d.maxEventTimeMs() == null) {
                return new Global(previous, partitionCount, idle, p, "partition " + p + " has no event yet");
            }
            if (d.maxEventTimeMs() < min) {
                min = d.maxEventTimeMs();
                holding = p;
            }
        }
        long candidate;
        String reason;
        if (min == Long.MAX_VALUE) {
            candidate = cap;
            reason = partitionCount == 0 ? "no partitions" : "all partitions idle: wall clock minus lateness";
        } else {
            candidate = Math.min(min - rules.allowedLatenessMs(), cap);
            reason = candidate == cap ? "capped at wall clock minus lateness" : "slowest partition " + holding;
        }
        return new Global(Math.max(previous, candidate), partitionCount, idle, holding, reason);
    }

    /** Records progress for partitions this instance owns. {@code maxEventTimeMs} only ever grows. */
    public void report(String topic, List<Partition> partitions) {
        for (Partition p : partitions) {
            List<Bson> u = new ArrayList<>();
            u.add(Updates.set("topic", topic));
            u.add(Updates.set("partition", p.partition()));
            u.add(Updates.set("lastRecordAt", new Date(p.lastRecordAtMs())));
            u.add(Updates.set("caughtUp", p.caughtUp()));
            u.add(Updates.set("owner", p.owner()));
            u.add(Updates.set("updatedAt", new Date(p.updatedAtMs())));
            if (p.maxEventTimeMs() != null) {
                u.add(Updates.max("maxEventTime", new Date(p.maxEventTimeMs())));
            }
            marks.updateOne(Filters.eq("_id", topic + "|" + p.partition()), Updates.combine(u),
                    new UpdateOptions().upsert(true));
        }
    }

    public Map<Integer, Partition> partitions(String topic) {
        Map<Integer, Partition> out = new HashMap<>();
        for (Document d : marks.find(Filters.eq("topic", topic))) {
            if (!d.containsKey("partition")) {
                continue;
            }
            Date max = d.getDate("maxEventTime");
            out.put(d.getInteger("partition"), new Partition(d.getInteger("partition"),
                    max == null ? null : max.getTime(), d.getDate("lastRecordAt").getTime(),
                    Boolean.TRUE.equals(d.getBoolean("caughtUp")), d.getString("owner"), d.getDate("updatedAt").getTime()));
        }
        return out;
    }

    public OptionalLong global(String topic) {
        Document d = marks.find(Filters.eq("_id", "global|" + topic)).first();
        return d == null || d.getDate("watermark") == null ? OptionalLong.empty() : OptionalLong.of(d.getDate("watermark").getTime());
    }

    /** Stores the global watermark, never moving it backwards. @return the stored value. */
    public long saveGlobal(String topic, long watermarkMs, long nowMs) {
        marks.updateOne(Filters.eq("_id", "global|" + topic),
                Updates.combine(Updates.max("watermark", new Date(watermarkMs)), Updates.set("updatedAt", new Date(nowMs))),
                new UpdateOptions().upsert(true));
        return global(topic).orElse(watermarkMs);
    }
}
