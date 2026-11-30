package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * {@code config_publications}: every published config bundle, kept forever (spec 002, FR-028).
 *
 * <p>{@link #buildRegistry()} folds all publications oldest-first, so the workflow registry knows every version ever
 * published. That is what lets a stored journey be rehydrated with exactly the workflow version it was pinned to,
 * even weeks and several publications later.
 */
public final class ConfigStore {

    public static final String COLLECTION = "config_publications";

    public record Publication(int bundleVersion, String bundleJson, Date publishedAt, String publishedBy) {
    }

    /** A publication with its document id: the cursor for reading only newer ones (004/FR-052). */
    public record Stored(ObjectId id, Publication publication) {
    }

    private final MongoCollection<Document> publications;
    private final Object registryLock = new Object();
    private CompiledBlueprintRegistry registry;
    private ObjectId registryLastId;
    private long registryCount;

    public ConfigStore(MongoDatabase db) {
        this.publications = db.getCollection(COLLECTION);
    }

    /** Publishes with audit fields (source, content hash, counts, change summary: spec 005, FR-060). */
    public void publish(int bundleVersion, String bundleJson, String publishedBy, Date at, Document audit) {
        Document d = new Document("bundleVersion", bundleVersion).append("bundleJson", bundleJson)
                .append("publishedBy", publishedBy).append("publishedAt", at);
        if (audit != null) {
            d.append("audit", audit);
        }
        publications.insertOne(d);
    }

    public void publish(int bundleVersion, String bundleJson, String publishedBy, Date at) {
        publications.insertOne(new Document("bundleVersion", bundleVersion).append("bundleJson", bundleJson)
                .append("publishedBy", publishedBy).append("publishedAt", at));
    }

    public Optional<Publication> latest() {
        Document d = publications.find().sort(Sorts.descending("publishedAt", "_id")).first();
        return Optional.ofNullable(d).map(x -> new Publication(x.getInteger("bundleVersion", 0), x.getString("bundleJson"),
                x.getDate("publishedAt"), x.getString("publishedBy")));
    }

    /** Every publication, oldest first (the order {@link #buildRegistry()} folds them in). */
    public java.util.List<Publication> all() {
        java.util.List<Publication> out = new java.util.ArrayList<>();
        for (Document x : publications.find().sort(Sorts.ascending("publishedAt", "_id"))) {
            out.add(new Publication(x.getInteger("bundleVersion", 0), x.getString("bundleJson"), x.getDate("publishedAt"),
                    x.getString("publishedBy")));
        }
        return out;
    }

    /** How many publications exist (an indexed count: cheap enough for every refresh). */
    public long count() {
        return publications.countDocuments();
    }

    /**
     * Publications inserted after {@code lastId} (all of them when null), oldest first (004/FR-052). Publications are
     * insert-only, so a refresh reads only what is new instead of every bundle ever published.
     */
    public List<Stored> after(ObjectId lastId) {
        List<Stored> out = new ArrayList<>();
        Bson filter = lastId == null ? new Document() : Filters.gt("_id", lastId);
        for (Document x : publications.find(filter).sort(Sorts.ascending("publishedAt", "_id"))) {
            out.add(new Stored(x.getObjectId("_id"), new Publication(x.getInteger("bundleVersion", 0), x.getString("bundleJson"),
                    x.getDate("publishedAt"), x.getString("publishedBy"))));
        }
        return out;
    }

    /**
     * Registry holding every published workflow version; the newest publication's versions are the active ones. Kept
     * between calls and extended with new publications only; rebuilt from scratch when the number of publications is
     * not what it should be (one was removed or inserted out of order).
     */
    public CompiledBlueprintRegistry buildRegistry() {
        synchronized (registryLock) {
            List<Stored> fresh = after(registryLastId);
            long n = count();
            if (registry == null || n != registryCount + fresh.size()) {
                fresh = after(null);
                registry = null;
                registryCount = 0;
            }
            for (Stored st : fresh) {
                registry = CompiledBlueprintRegistry.parse(st.publication().bundleJson(), registry);
                registryLastId = st.id();
                registryCount++;
            }
            return registry != null ? registry : CompiledBlueprintRegistry.empty();
        }
    }
}
