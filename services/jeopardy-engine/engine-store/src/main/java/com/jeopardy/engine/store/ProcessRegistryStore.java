package com.jeopardy.engine.store;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * {@code process_registry}: Flowable process instance to journey key (spec 002, FR-027). Used by the event processor
 * to place sub-process events that carry no business key under their customer order (spec 003).
 */
public final class ProcessRegistryStore {

    public static final String COLLECTION = "process_registry";

    public record Entry(String processInstanceId, String parentProcessInstanceId, String journeyKey,
                        String businessKey, String processDefinitionKey) {
    }

    private final MongoCollection<Document> registry;

    public ProcessRegistryStore(MongoDatabase db) {
        this.registry = db.getCollection(COLLECTION);
    }

    /** Records or refreshes a process. A known journey key is never overwritten with null. */
    public void register(Entry e, Date seenAt) {
        List<org.bson.conversions.Bson> sets = new ArrayList<>();
        sets.add(Updates.set("lastSeenAt", seenAt));
        sets.add(Updates.setOnInsert("firstSeenAt", seenAt));
        if (e.parentProcessInstanceId() != null) {
            sets.add(Updates.set("parentProcessInstanceId", e.parentProcessInstanceId()));
        }
        if (e.journeyKey() != null) {
            sets.add(Updates.set("journeyKey", e.journeyKey()));
        }
        if (e.businessKey() != null) {
            sets.add(Updates.set("businessKey", e.businessKey()));
        }
        if (e.processDefinitionKey() != null) {
            sets.add(Updates.set("processDefinitionKey", e.processDefinitionKey()));
        }
        registry.updateOne(Filters.eq("_id", e.processInstanceId()), Updates.combine(sets), new UpdateOptions().upsert(true));
    }

    public Optional<Entry> find(String processInstanceId) {
        Document d = registry.find(Filters.eq("_id", processInstanceId)).first();
        return Optional.ofNullable(d).map(ProcessRegistryStore::entry);
    }

    /** Children waiting on a parent, so they can be resolved when the parent's journey key becomes known. */
    public List<Entry> children(String parentProcessInstanceId) {
        List<Entry> out = new ArrayList<>();
        registry.find(Filters.eq("parentProcessInstanceId", parentProcessInstanceId)).forEach(d -> out.add(entry(d)));
        return out;
    }

    private static Entry entry(Document d) {
        return new Entry(d.getString("_id"), d.getString("parentProcessInstanceId"), d.getString("journeyKey"),
                d.getString("businessKey"), d.getString("processDefinitionKey"));
    }
}
