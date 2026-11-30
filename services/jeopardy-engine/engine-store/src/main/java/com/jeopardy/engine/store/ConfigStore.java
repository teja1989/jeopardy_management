package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Sorts;
import org.bson.Document;

import java.util.Date;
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

    private final MongoCollection<Document> publications;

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

    /** Registry holding every published workflow version; the newest publication's versions are the active ones. */
    public CompiledBlueprintRegistry buildRegistry() {
        CompiledBlueprintRegistry registry = null;
        for (Document d : publications.find().sort(Sorts.ascending("publishedAt", "_id"))) {
            registry = CompiledBlueprintRegistry.parse(d.getString("bundleJson"), registry);
        }
        return registry != null ? registry : CompiledBlueprintRegistry.empty();
    }
}
