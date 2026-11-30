package com.jeopardy.engine.store.lanes;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * {@code flow_stats} (003/FR-051): per clock hour (UTC, processing time), how many events of the live lanes matched
 * each step's start or complete trigger ({@link #STEP}, key {@code templateId|START} or {@code templateId|COMPLETE},
 * field {@code n}), and each lane's signal events a workflow needs or not ({@link #LANE}, key the lane id, fields
 * {@code needed} and {@code untracked}). It is what the tracking-break alarms compare (005/FR-085, FR-086): the last
 * hours against the same hours on the days before. One unordered bulk write per batch; documents expire 15 days after
 * their hour. A report, not data: a redelivered batch may count twice, and a failed write is logged, never retried.
 */
public final class FlowStatsStore {

    public static final String COLLECTION = "flow_stats";
    public static final String STEP = "STEP";
    public static final String LANE = "LANE";

    /** One hourly row as read back. */
    public record Row(String kind, String key, Instant hour, long n, long needed, long untracked) {
    }

    private final MongoCollection<Document> stats;

    public FlowStatsStore(MongoDatabase db) {
        this.stats = db.getCollection(COLLECTION);
    }

    public static Instant hourOf(Instant t) {
        return t.truncatedTo(ChronoUnit.HOURS);
    }

    static String id(String kind, String key, Instant hour) {
        return kind + "|" + key + "|" + hour.getEpochSecond() / 3600;
    }

    /** Adds one batch's counts. Zero counts are skipped; nothing to add is no write at all. */
    public void record(Instant at, Map<String, Long> steps, String laneId, long needed, long untracked) {
        Instant hour = hourOf(at);
        Date h = Date.from(hour);
        List<WriteModel<Document>> writes = new ArrayList<>();
        steps.forEach((key, n) -> {
            if (key != null && n != null && n > 0) {
                writes.add(upsert(STEP, key, hour, h, Updates.inc("n", n)));
            }
        });
        if (laneId != null && (needed > 0 || untracked > 0)) {
            writes.add(upsert(LANE, laneId, hour, h, Updates.combine(Updates.inc("needed", needed), Updates.inc("untracked", untracked))));
        }
        if (!writes.isEmpty()) {
            stats.bulkWrite(writes, new BulkWriteOptions().ordered(false));
        }
    }

    private static UpdateOneModel<Document> upsert(String kind, String key, Instant hour, Date h, org.bson.conversions.Bson inc) {
        return new UpdateOneModel<>(Filters.eq("_id", id(kind, key, hour)),
                Updates.combine(Updates.setOnInsert("kind", kind), Updates.setOnInsert("key", key), Updates.setOnInsert("hour", h), inc),
                new UpdateOptions().upsert(true));
    }

    /** Every row of one kind for the given hours (an indexed read on kind and hour). */
    public List<Row> rows(String kind, Collection<Instant> hours) {
        List<Row> out = new ArrayList<>();
        if (hours.isEmpty()) {
            return out;
        }
        List<Date> dates = hours.stream().map(Date::from).toList();
        stats.find(Filters.and(Filters.eq("kind", kind), Filters.in("hour", dates))).forEach(d -> out.add(new Row(
                d.getString("kind"), d.getString("key"), d.getDate("hour").toInstant(), num(d, "n"), num(d, "needed"),
                num(d, "untracked"))));
        return out;
    }

    private static long num(Document d, String f) {
        Object v = d.get(f);
        return v instanceof Number n ? n.longValue() : 0;
    }
}
