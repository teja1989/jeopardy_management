package com.jeopardy.engine.store;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code process_registry}: Flowable process instance to journey (spec 002, FR-027; spec 003, FR-013). Lets the event
 * processor place sub-process events that carry no business key under their customer order, walking up the parent
 * chain when needed.
 */
public final class ProcessRegistryStore {

    public static final String COLLECTION = "process_registry";
    public static final int DEFAULT_MAX_DEPTH = 6;

    /**
     * One process. {@code journeyKey}, {@code entityKey} and {@code entityLevel} are known once an event of this
     * process (or an ancestor's, via {@link #resolve}) carried a business key; until then the entry only links a
     * child to its parent.
     */
    public record Entry(String processInstanceId, String parentProcessInstanceId, String journeyKey,
                        String businessKey, String processDefinitionKey, String entityKey, String entityLevel) {

        /** Spec 002 shape, without the entity. */
        public Entry(String processInstanceId, String parentProcessInstanceId, String journeyKey,
                     String businessKey, String processDefinitionKey) {
            this(processInstanceId, parentProcessInstanceId, journeyKey, businessKey, processDefinitionKey, null, null);
        }

        public boolean resolved() {
            return journeyKey != null && entityKey != null;
        }
    }

    /** Where a walk ended: the resolved ancestor entry, and how many hops it took (0 = the process itself). */
    public record Resolution(Entry entry, int depth) {
    }

    private final MongoCollection<Document> registry;

    public ProcessRegistryStore(MongoDatabase db) {
        this.registry = db.getCollection(COLLECTION);
    }

    /** Records or refreshes a process. Known values are never overwritten with null. */
    public void register(Entry e, Date seenAt) {
        registry.updateOne(Filters.eq("_id", e.processInstanceId()), update(e, seenAt), new UpdateOptions().upsert(true));
    }

    /**
     * Registers many processes in one round trip. Entries for the same process are merged first (later non-null
     * values win), so one batch never issues conflicting updates.
     */
    public void registerAll(List<Entry> entries, Date seenAt) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, Entry> merged = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e == null || e.processInstanceId() == null || e.processInstanceId().isBlank()) {
                continue;
            }
            merged.merge(e.processInstanceId(), e, ProcessRegistryStore::merge);
        }
        if (merged.isEmpty()) {
            return;
        }
        List<UpdateOneModel<Document>> ops = new ArrayList<>();
        merged.values().forEach(e -> ops.add(new UpdateOneModel<>(Filters.eq("_id", e.processInstanceId()),
                update(e, seenAt), new UpdateOptions().upsert(true))));
        registry.bulkWrite(ops);
    }

    public Optional<Entry> find(String processInstanceId) {
        if (processInstanceId == null) {
            return Optional.empty();
        }
        Document d = registry.find(Filters.eq("_id", processInstanceId)).first();
        return Optional.ofNullable(d).map(ProcessRegistryStore::entry);
    }

    /**
     * Finds the nearest resolved process: the process itself, then its parent, grandparent... up to {@code maxDepth}
     * hops. {@code parentHint} is used when the process itself is not registered yet (its parent id came on the
     * event). Cycles in bad data stop the walk.
     */
    public Optional<Resolution> resolve(String processInstanceId, String parentHint, int maxDepth) {
        boolean hasOwn = processInstanceId != null && !processInstanceId.isBlank();
        String current = hasOwn ? processInstanceId : parentHint;
        boolean hintUsed = !hasOwn;
        Set<String> visited = new HashSet<>();
        for (int depth = 0; depth <= maxDepth; depth++) {
            if (current == null || current.isBlank() || !visited.add(current)) {
                return Optional.empty();
            }
            Optional<Entry> found = find(current);
            if (found.isPresent() && found.get().resolved()) {
                return Optional.of(new Resolution(found.get(), depth));
            }
            String parent = found.map(Entry::parentProcessInstanceId).orElse(null);
            if ((parent == null || parent.isBlank()) && !hintUsed) {
                parent = parentHint;
            }
            hintUsed = true;
            current = parent;
        }
        return Optional.empty();
    }

    /** Children waiting on a parent, so they can be resolved when the parent's journey key becomes known. */
    public List<Entry> children(String parentProcessInstanceId) {
        List<Entry> out = new ArrayList<>();
        registry.find(Filters.eq("parentProcessInstanceId", parentProcessInstanceId)).forEach(d -> out.add(entry(d)));
        return out;
    }

    private static Bson update(Entry e, Date seenAt) {
        List<Bson> sets = new ArrayList<>();
        sets.add(Updates.set("lastSeenAt", seenAt));
        sets.add(Updates.setOnInsert("firstSeenAt", seenAt));
        setIfPresent(sets, "parentProcessInstanceId", e.parentProcessInstanceId());
        setIfPresent(sets, "journeyKey", e.journeyKey());
        setIfPresent(sets, "businessKey", e.businessKey());
        setIfPresent(sets, "processDefinitionKey", e.processDefinitionKey());
        setIfPresent(sets, "entityKey", e.entityKey());
        setIfPresent(sets, "entityLevel", e.entityLevel());
        return Updates.combine(sets);
    }

    private static void setIfPresent(List<Bson> sets, String field, String value) {
        if (value != null && !value.isBlank()) {
            sets.add(Updates.set(field, value));
        }
    }

    private static Entry merge(Entry a, Entry b) {
        return new Entry(a.processInstanceId(), or(b.parentProcessInstanceId(), a.parentProcessInstanceId()),
                or(b.journeyKey(), a.journeyKey()), or(b.businessKey(), a.businessKey()),
                or(b.processDefinitionKey(), a.processDefinitionKey()), or(b.entityKey(), a.entityKey()),
                or(b.entityLevel(), a.entityLevel()));
    }

    private static String or(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private static Entry entry(Document d) {
        return new Entry(d.getString("_id"), d.getString("parentProcessInstanceId"), d.getString("journeyKey"),
                d.getString("businessKey"), d.getString("processDefinitionKey"), d.getString("entityKey"),
                d.getString("entityLevel"));
    }
}
