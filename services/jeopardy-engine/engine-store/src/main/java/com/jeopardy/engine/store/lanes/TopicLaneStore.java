package com.jeopardy.engine.store.lanes;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code topic_lanes} and its audit trail {@code topic_lanes_history} (spec 003, FR-001, FR-004). Lanes are never
 * deleted, only disabled, so their history and consumer group stay explainable.
 */
public final class TopicLaneStore {

    public static final String COLLECTION = "topic_lanes";
    public static final String HISTORY = "topic_lanes_history";

    public enum Outcome { CREATED, UPDATED, UNCHANGED, REJECTED }

    public record ApplyResult(String laneId, Outcome outcome, long revision, List<String> problems) {
    }

    /** A stored lane with its revision; the processor restarts a lane when its revision changes. */
    public record StoredLane(LaneDefinition definition, long revision, Date updatedAt, String updatedBy) {
    }

    private final MongoCollection<Document> lanes;
    private final MongoCollection<Document> history;

    public TopicLaneStore(MongoDatabase db) {
        this.lanes = db.getCollection(COLLECTION);
        this.history = db.getCollection(HISTORY);
    }

    /** Problems across a whole file: each lane's own, plus duplicate lane ids and topics. */
    public static Map<String, List<String>> validate(List<LaneDefinition> defs) {
        Map<String, List<String>> out = new HashMap<>();
        Map<String, String> topicOwner = new HashMap<>();
        Map<String, Integer> idCount = new HashMap<>();
        for (LaneDefinition d : defs) {
            String key = d.laneId() == null ? "<missing laneId>" : d.laneId();
            List<String> p = new ArrayList<>(d.problems());
            if (idCount.merge(key, 1, Integer::sum) > 1) {
                p.add("laneId " + key + " appears more than once");
            }
            if (d.topic() != null) {
                String owner = topicOwner.putIfAbsent(d.topic(), key);
                if (owner != null && !owner.equals(key)) {
                    p.add("topic " + d.topic() + " is already used by lane " + owner);
                }
            }
            if (!p.isEmpty()) {
                out.computeIfAbsent(key, k -> new ArrayList<>()).addAll(p);
            }
        }
        return out;
    }

    /** What {@link #apply} would do, without writing. */
    public ApplyResult plan(LaneDefinition def) {
        List<String> problems = new ArrayList<>(def.problems());
        if (!problems.isEmpty()) {
            return new ApplyResult(def.laneId(), Outcome.REJECTED, -1, problems);
        }
        Document other = lanes.find(Filters.and(Filters.eq("topic", def.topic()), Filters.ne("_id", def.laneId()))).first();
        if (other != null) {
            return new ApplyResult(def.laneId(), Outcome.REJECTED, -1,
                    List.of("topic " + def.topic() + " is already used by lane " + other.getString("_id")));
        }
        Optional<StoredLane> current = find(def.laneId());
        if (current.isEmpty()) {
            return new ApplyResult(def.laneId(), Outcome.CREATED, 1, List.of());
        }
        if (current.get().definition().equals(def)) {
            return new ApplyResult(def.laneId(), Outcome.UNCHANGED, current.get().revision(), List.of());
        }
        return new ApplyResult(def.laneId(), Outcome.UPDATED, current.get().revision() + 1, List.of());
    }

    /** Creates or updates a lane, bumping its revision and recording the change; invalid lanes are rejected. */
    public ApplyResult apply(LaneDefinition def, String actor, Date now) {
        ApplyResult plan = plan(def);
        if (plan.outcome() == Outcome.REJECTED || plan.outcome() == Outcome.UNCHANGED) {
            return plan;
        }
        Optional<StoredLane> before = find(def.laneId());
        Document doc = def.toDocument()
                .append("revision", plan.revision())
                .append("updatedAt", now)
                .append("updatedBy", actor);
        try {
            if (before.isEmpty()) {
                lanes.insertOne(doc);
            } else {
                long seen = before.get().revision();
                if (lanes.replaceOne(Filters.and(Filters.eq("_id", def.laneId()), Filters.eq("revision", seen)), doc)
                        .getMatchedCount() == 0) {
                    return new ApplyResult(def.laneId(), Outcome.REJECTED, -1,
                            List.of("lane changed concurrently; re-run the apply"));
                }
            }
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return new ApplyResult(def.laneId(), Outcome.REJECTED, -1,
                        List.of("lane or topic created concurrently; re-run the apply"));
            }
            throw e;
        }
        history.insertOne(new Document("laneId", def.laneId())
                .append("revision", plan.revision())
                .append("before", before.map(s -> s.definition().toDocument()).orElse(null))
                .append("after", def.toDocument())
                .append("changedBy", actor)
                .append("changedAt", now));
        return plan;
    }

    public Optional<StoredLane> find(String laneId) {
        return Optional.ofNullable(lanes.find(Filters.eq("_id", laneId)).first()).map(TopicLaneStore::stored);
    }

    public List<StoredLane> list() {
        List<StoredLane> out = new ArrayList<>();
        lanes.find().sort(Sorts.ascending("_id")).forEach(d -> out.add(stored(d)));
        return out;
    }

    public List<Document> history(String laneId) {
        List<Document> out = new ArrayList<>();
        history.find(Filters.eq("laneId", laneId)).sort(Sorts.descending("revision")).forEach(out::add);
        return out;
    }

    private static StoredLane stored(Document d) {
        return new StoredLane(LaneDefinition.fromMap(d), ((Number) d.get("revision")).longValue(),
                d.getDate("updatedAt"), d.getString("updatedBy"));
    }
}
