package com.jeopardy.engine.store.lanes;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.PushOptions;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * {@code lane_stats}: what each lane did, summed across instances (spec 003, FR-006). This is the shadow-mode report:
 * how events resolved, and samples of the ones that didn't. Samples hold identifiers only, never payloads.
 */
public final class LaneStatsStore {

    public static final String COLLECTION = "lane_stats";
    public static final int MAX_SAMPLES = 20;

    private final MongoCollection<Document> stats;

    public LaneStatsStore(MongoDatabase db) {
        this.stats = db.getCollection(COLLECTION);
    }

    /** Adds counters and unresolved samples for one batch, in one write. Zero counters are skipped. */
    public void record(String laneId, Map<String, Long> counters, List<Document> unresolvedSamples, Date now) {
        List<Bson> u = new ArrayList<>();
        counters.forEach((k, v) -> {
            if (v != null && v != 0) {
                u.add(Updates.inc("counters." + k, v));
            }
        });
        if (unresolvedSamples != null && !unresolvedSamples.isEmpty()) {
            u.add(Updates.pushEach("unresolvedSamples", unresolvedSamples, new PushOptions().slice(-MAX_SAMPLES)));
        }
        if (u.isEmpty()) {
            return;
        }
        u.add(Updates.set("updatedAt", now));
        u.add(Updates.setOnInsert("since", now));
        stats.updateOne(Filters.eq("_id", laneId), Updates.combine(u), new UpdateOptions().upsert(true));
    }

    public Document get(String laneId) {
        return stats.find(Filters.eq("_id", laneId)).first();
    }

    /** Starts a fresh measurement, e.g. after fixing a shadow lane's adapter mapping. */
    public void reset(String laneId) {
        stats.deleteOne(Filters.eq("_id", laneId));
    }
}
