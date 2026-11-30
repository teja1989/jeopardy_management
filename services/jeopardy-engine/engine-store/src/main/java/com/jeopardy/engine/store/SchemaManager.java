package com.jeopardy.engine.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ValidationAction;
import com.mongodb.client.model.ValidationLevel;
import com.mongodb.client.model.ValidationOptions;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Applies {@code db/mongo/schema.json} (collections, indexes, validators) at app startup (spec 002, FR-020, FR-021).
 *
 * <p>Same rules as {@code jeopardy-schema.js}: idempotent; never drops or rebuilds an index; an index whose name exists
 * with different keys or options stops startup with the collection and index named; validators are (re)applied in
 * place. The applied schema version and checksum are recorded in {@code schema_migrations}, so an unchanged schema
 * costs one read at startup. Safe when several instances start at once.
 */
public final class SchemaManager {

    private static final Logger LOG = LoggerFactory.getLogger(SchemaManager.class);
    static final String RESOURCE = "/jeopardy-mongo/schema.json";
    static final String MIGRATIONS = "schema_migrations";
    private static final int NAMESPACE_EXISTS = 48;

    /** Thrown when the live database conflicts with the schema in a way the runner must not fix by itself. */
    public static final class SchemaConflictException extends RuntimeException {
        public SchemaConflictException(String message) {
            super(message);
        }
    }

    public record Report(int version, String checksum, int changes, boolean skipped) {
    }

    private final JsonNode schema;
    private final String checksum;

    public SchemaManager() {
        try (InputStream in = SchemaManager.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("schema.json is missing from the classpath (" + RESOURCE + ")");
            }
            byte[] bytes = in.readAllBytes();
            this.schema = new ObjectMapper().readTree(bytes);
            this.checksum = sha256(bytes);
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (JsonNode c : schema.path("collections")) {
                if (!seen.add(c.path("name").asText())) {
                    throw new IllegalStateException("schema.json declares collection " + c.path("name").asText() + " twice");
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read schema.json", e);
        }
    }

    public int version() {
        return schema.path("version").asInt(1);
    }

    public Report apply(MongoDatabase db) {
        Document recorded = db.getCollection(MIGRATIONS).find(new Document("_id", "schema")).first();
        if (recorded != null && checksum.equals(recorded.getString("checksum"))) {
            return new Report(version(), checksum, 0, true);
        }
        int changes = 0;
        List<String> existing = db.listCollectionNames().into(new ArrayList<>());
        for (JsonNode coll : schema.get("collections")) {
            String name = coll.get("name").asText();
            JsonNode validator = coll.get("validator");
            if (!existing.contains(name)) {
                CreateCollectionOptions opts = new CreateCollectionOptions();
                if (validator != null) {
                    opts.validationOptions(validation(validator));
                }
                try {
                    db.createCollection(name, opts);
                    changes++;
                } catch (MongoCommandException e) {
                    if (e.getErrorCode() != NAMESPACE_EXISTS) {
                        throw e;
                    }
                    // Another instance created it a moment ago; fall through to the validator check.
                    changes += applyValidator(db, name, validator);
                }
            } else {
                changes += applyValidator(db, name, validator);
            }
            changes += applyIndexes(db, name, coll.get("indexes"));
        }
        db.getCollection(MIGRATIONS).replaceOne(new Document("_id", "schema"),
                new Document("version", version()).append("checksum", checksum).append("appliedAt", new Date()),
                new ReplaceOptions().upsert(true));
        LOG.info("MongoDB schema v{} applied to {} ({} changes)", version(), db.getName(), changes);
        return new Report(version(), checksum, changes, false);
    }

    private static int applyValidator(MongoDatabase db, String name, JsonNode validator) {
        if (validator == null) {
            return 0;
        }
        Document want = Document.parse(validator.toString());
        Document info = db.listCollections().filter(new Document("name", name)).first();
        Document have = info == null ? null : info.get("options", Document.class) == null ? null
                : info.get("options", Document.class).get("validator", Document.class);
        if (want.equals(have)) {
            return 0;
        }
        db.runCommand(new Document("collMod", name).append("validator", want)
                .append("validationLevel", "moderate").append("validationAction", "error"));
        return 1;
    }

    private static int applyIndexes(MongoDatabase db, String coll, JsonNode indexes) {
        Map<String, Document> live = new HashMap<>();
        for (Document ix : db.getCollection(coll).listIndexes()) {
            live.put(ix.getString("name"), ix);
        }
        int changes = 0;
        for (JsonNode ix : indexes) {
            Document key = new Document();
            ix.get("key").fields().forEachRemaining(f -> key.append(f.getKey(), f.getValue().asInt()));
            String name = indexName(key);
            JsonNode o = ix.get("options");
            Document wantOpts = optionsOf(o);
            Document have = live.get(name);
            if (have != null) {
                Document haveOpts = new Document();
                for (String k : List.of("unique", "expireAfterSeconds", "partialFilterExpression")) {
                    if (have.containsKey(k)) {
                        haveOpts.append(k, k.equals("expireAfterSeconds") ? ((Number) have.get(k)).longValue() : have.get(k));
                    }
                }
                if (!keysEqual(have.get("key", Document.class), key) || !haveOpts.equals(wantOpts)) {
                    throw new SchemaConflictException("Index " + coll + "." + name + " exists with different keys or "
                            + "options (have " + have.toJson() + "). Resolve it by hand; the app will not rebuild indexes.");
                }
                continue;
            }
            IndexOptions opts = new IndexOptions().name(name);
            if (wantOpts.containsKey("unique")) {
                opts.unique(wantOpts.getBoolean("unique"));
            }
            if (wantOpts.containsKey("expireAfterSeconds")) {
                opts.expireAfter(wantOpts.getLong("expireAfterSeconds"), TimeUnit.SECONDS);
            }
            if (wantOpts.containsKey("partialFilterExpression")) {
                opts.partialFilterExpression(wantOpts.get("partialFilterExpression", Document.class));
            }
            db.getCollection(coll).createIndex(key, opts);
            changes++;
        }
        return changes;
    }

    private static Document optionsOf(JsonNode o) {
        Document d = new Document();
        if (o == null) {
            return d;
        }
        if (o.has("unique") && o.get("unique").asBoolean()) {
            d.append("unique", true);
        }
        if (o.has("expireAfterSeconds")) {
            d.append("expireAfterSeconds", o.get("expireAfterSeconds").asLong());
        }
        if (o.has("partialFilterExpression")) {
            d.append("partialFilterExpression", Document.parse(o.get("partialFilterExpression").toString()));
        }
        return d;
    }

    private static boolean keysEqual(Document have, Document want) {
        if (have == null || have.size() != want.size()) {
            return false;
        }
        var a = new ArrayList<>(have.entrySet());
        var b = new ArrayList<>(want.entrySet());
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).getKey().equals(b.get(i).getKey())
                    || ((Number) a.get(i).getValue()).intValue() != ((Number) b.get(i).getValue()).intValue()) {
                return false;
            }
        }
        return true;
    }

    static String indexName(Document key) {
        StringBuilder sb = new StringBuilder();
        key.forEach((f, d) -> {
            if (!sb.isEmpty()) {
                sb.append('_');
            }
            sb.append(f).append('_').append(((Number) d).intValue());
        });
        return sb.toString();
    }

    private static ValidationOptions validation(JsonNode validator) {
        return new ValidationOptions().validator(Document.parse(validator.toString()))
                .validationLevel(ValidationLevel.MODERATE).validationAction(ValidationAction.ERROR);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
