package com.jeopardy.engine.store.engine;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code entity_activity} (003/FR-018): when an order or item last did anything at all, including tasks no workflow
 * tracks. Those events stop at the processor (003/FR-019), so this one timestamp per entity is all that is kept of
 * them: the stuck-order rule uses it, so an order busy on untracked tasks between milestones is not called stuck.
 * Written once per batch (one bulk write, the latest time per entity, never moved back); expires 30 days after the
 * entity's last activity.
 */
public final class ActivityStore {

    public static final String COLLECTION = "entity_activity";

    /** One untracked event: whose, and when (event time). */
    public record Seen(String entityKey, String journeyKey, long eventTimeMs) {
    }

    private final MongoCollection<Document> activity;

    public ActivityStore(MongoDatabase db) {
        this.activity = db.getCollection(COLLECTION);
    }

    /** Records the latest event time per entity in one unordered bulk write. @return entities written */
    public int recordAll(Collection<Seen> seen) {
        Map<String, Seen> latest = new HashMap<>();
        for (Seen s : seen) {
            if (s.entityKey() != null && s.journeyKey() != null) {
                latest.merge(s.entityKey(), s, (a, b) -> a.eventTimeMs() >= b.eventTimeMs() ? a : b);
            }
        }
        if (latest.isEmpty()) {
            return 0;
        }
        List<WriteModel<Document>> writes = new ArrayList<>(latest.size());
        for (Seen s : latest.values()) {
            writes.add(new UpdateOneModel<>(Filters.eq("_id", s.entityKey()),
                    Updates.combine(Updates.setOnInsert("journeyKey", s.journeyKey()),
                            Updates.max("lastActivityAt", new Date(s.eventTimeMs()))),
                    new UpdateOptions().upsert(true)));
        }
        activity.bulkWrite(writes, new BulkWriteOptions().ordered(false));
        return latest.size();
    }

    /** Last activity per entity, for the given entities (absent when nothing untracked was seen). */
    public Map<String, Date> lastActivity(Collection<String> entityKeys) {
        Map<String, Date> out = new HashMap<>();
        if (entityKeys.isEmpty()) {
            return out;
        }
        activity.find(Filters.in("_id", entityKeys)).forEach(d -> out.put(d.getString("_id"), d.getDate("lastActivityAt")));
        return out;
    }
}
