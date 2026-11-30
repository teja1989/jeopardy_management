package com.jeopardy.engine.store.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.store.ConfigStore;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The editable config (spec 005, FR-060, FR-061): versioned adapters, milestone templates, workflows and order families
 * in MongoDB ({@code adapters}, {@code milestone_templates}, {@code workflows}, {@code order_families}). MongoDB is the
 * working copy; the YAML files in git are defaults that only fill gaps ({@link #importMissing}). A publication is
 * assembled from the active versions here, validated by compiling it, and stored in {@code config_publications}.
 */
public final class StudioStore {

    /** The four kinds of config item. */
    public enum Kind {
        ADAPTER("adapters", "adapterId", "adapters"),
        TEMPLATE("milestone_templates", "templateId", "templates"),
        WORKFLOW("workflows", "workflowId", "blueprints"),
        ORDER_FAMILY("order_families", "orderType", "orderFamilies");

        final String collection;
        final String idField;
        /** The array this kind is published under in the bundle JSON. */
        final String bundleKey;

        Kind(String collection, String idField, String bundleKey) {
            this.collection = collection;
            this.idField = idField;
            this.bundleKey = bundleKey;
        }
    }

    /** One version of a config item. {@code fields}: kind-specific columns (sourceTopic, orderType, domain, ...). */
    public record Item(Kind kind, String id, int version, boolean active, Document definition, Map<String, Object> fields,
                       String createdBy, Date createdAt, String source) {
    }

    /** Outcome of assembling a bundle: its JSON, counts and anything that failed validation. */
    public record Assembly(String json, String contentHash, Map<String, Integer> counts, List<String> problems) {
        public boolean valid() {
            return problems.isEmpty();
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonWriterSettings RELAXED = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build();

    private final MongoDatabase db;
    private final ConfigStore publications;

    public StudioStore(MongoDatabase db) {
        this.db = db;
        this.publications = new ConfigStore(db);
    }

    private MongoCollection<Document> coll(Kind k) {
        return db.getCollection(k.collection);
    }

    // ------------------------------------------------------------------ reads

    public List<Item> active(Kind k) {
        if (k == Kind.ORDER_FAMILY) {
            return all(k);
        }
        return coll(k).find(Filters.eq("active", true)).sort(Sorts.ascending(k.idField)).map(d -> item(k, d)).into(new ArrayList<>());
    }

    /** The newest version of every item, active or not (the studio's list, including disabled workflows). */
    public List<Item> latest(Kind k) {
        Map<String, Item> latest = new LinkedHashMap<>();
        for (Document d : coll(k).find().sort(Sorts.orderBy(Sorts.ascending(k.idField), Sorts.descending("active"),
                Sorts.descending("version")))) {
            latest.putIfAbsent(d.getString(k.idField), item(k, d));
        }
        return new ArrayList<>(latest.values());
    }

    public List<Item> all(Kind k) {
        return coll(k).find().sort(Sorts.ascending(k.idField)).map(d -> item(k, d)).into(new ArrayList<>());
    }

    public List<Item> versions(Kind k, String id) {
        return coll(k).find(Filters.eq(k.idField, id)).sort(Sorts.descending("version")).map(d -> item(k, d)).into(new ArrayList<>());
    }

    public boolean exists(Kind k, String id) {
        return coll(k).countDocuments(Filters.eq(k.idField, id)) > 0;
    }

    public boolean isEmpty() {
        for (Kind k : Kind.values()) {
            if (coll(k).countDocuments() > 0) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ writes

    /** Saves a new version and makes it the active one (previous versions are kept for history and pinned entities). */
    public Item newVersion(Kind k, String id, Document definition, Map<String, Object> fields, String actor, String source) {
        return newVersion(k, id, definition, fields, actor, source, null);
    }

    /**
     * Saves a version; {@code explicitVersion} keeps the version number of imported YAML (entities are pinned to
     * workflow versions, so a workflow keeps its number when it moves from YAML into MongoDB). Null: next number.
     */
    public Item newVersion(Kind k, String id, Document definition, Map<String, Object> fields, String actor, String source,
                           Integer explicitVersion) {
        if (k == Kind.ORDER_FAMILY) {
            return upsertOrderFamily(id, String.valueOf(fields.get("orderFamily")), (String) fields.get("description"), actor, source);
        }
        Document top = coll(k).find(Filters.eq(k.idField, id)).sort(Sorts.descending("version")).first();
        int version = explicitVersion != null ? explicitVersion : top == null ? 1 : top.getInteger("version", 0) + 1;
        if (coll(k).countDocuments(Filters.and(Filters.eq(k.idField, id), Filters.eq("version", version))) > 0) {
            throw new IllegalArgumentException(k.name().toLowerCase() + " " + id + " version " + version + " already exists");
        }
        coll(k).updateMany(Filters.and(Filters.eq(k.idField, id), Filters.eq("active", true)), Updates.set("active", false));
        Document d = new Document("_id", id + ":v" + version).append(k.idField, id).append("version", version)
                .append("active", true).append("definition", definition).append("createdBy", actor)
                .append("createdAt", new Date()).append("source", source);
        fields.forEach((f, v) -> {
            if (v != null) {
                d.append(f, v);
            }
        });
        try {
            coll(k).insertOne(d);
        } catch (MongoWriteException e) {
            // e.g. two active workflows for the same order type, item type and level (001/FR-004): restore the previous
            coll(k).updateOne(Filters.and(Filters.eq(k.idField, id), Filters.eq("version", version - 1)), Updates.set("active", true));
            throw new IllegalArgumentException("could not save " + k.name().toLowerCase() + " " + id + ": " + e.getError().getMessage(), e);
        }
        return item(k, d);
    }

    public Item upsertOrderFamily(String orderType, String orderFamily, String description, String actor, String source) {
        Document d = new Document("_id", orderType).append("orderType", orderType).append("orderFamily", orderFamily)
                .append("version", 1).append("active", true).append("definition", new Document())
                .append("createdBy", actor).append("createdAt", new Date()).append("source", source);
        if (description != null) {
            d.append("description", description);
        }
        coll(Kind.ORDER_FAMILY).replaceOne(Filters.eq("_id", orderType), d, new ReplaceOptions().upsert(true));
        return item(Kind.ORDER_FAMILY, d);
    }

    /** Turns the newest version on or off (also written into the definition's {@code active} flag, as before). */
    public Optional<Item> setActive(Kind k, String id, boolean active) {
        Document top = coll(k).find(Filters.eq(k.idField, id)).sort(Sorts.descending("version")).first();
        if (top == null) {
            return Optional.empty();
        }
        coll(k).updateMany(Filters.and(Filters.eq(k.idField, id), Filters.eq("active", true)), Updates.set("active", false));
        if (active) {
            coll(k).updateOne(Filters.eq("_id", top.get("_id")), Updates.combine(Updates.set("active", true),
                    Updates.set("definition.active", true)));
        } else {
            coll(k).updateOne(Filters.eq("_id", top.get("_id")), Updates.set("definition.active", false));
        }
        return Optional.ofNullable(coll(k).find(Filters.eq("_id", top.get("_id"))).first()).map(d -> item(k, d));
    }

    public long delete(Kind k, String id) {
        return coll(k).deleteMany(Filters.eq(k.idField, id)).getDeletedCount();
    }

    // ------------------------------------------------------------------ YAML defaults

    /**
     * Imports items of a bundle (from the git YAML via {@link ConfigBundleBuilder}, or a publication) that MongoDB doesn't
     * have yet. MongoDB wins: an item already here is left alone unless {@code force}, which saves the bundle's
     * definition as a new active version. @return how many items were imported per kind, and {@code keptFromMongo}: items left as they are in MongoDB
     */
    public Map<String, Integer> importMissing(String bundleJson, String actor, String source, boolean force) throws Exception {
        JsonNode root = JSON.readTree(bundleJson);
        Map<String, Integer> imported = new LinkedHashMap<>();
        int kept = 0;
        for (Kind k : Kind.values()) {
            // all versions of one item together, oldest first
            Map<String, List<JsonNode>> byId = new LinkedHashMap<>();
            for (JsonNode raw : root.path(k.bundleKey)) {
                JsonNode def = raw.has("definition") && raw.get("definition").isObject() ? raw.get("definition") : raw;
                String id = text(raw, def, switch (k) {
                    case ADAPTER -> "adapterId";
                    case TEMPLATE -> "templateId";
                    case WORKFLOW -> "blueprintId";
                    case ORDER_FAMILY -> "orderType";
                });
                if (id != null) {
                    byId.computeIfAbsent(id, x -> new ArrayList<>()).add(raw);
                }
            }
            int n = 0;
            for (Map.Entry<String, List<JsonNode>> e : byId.entrySet()) {
                String id = e.getKey();
                boolean existed = exists(k, id);
                if (existed && !force) {
                    kept++;
                    continue; // MongoDB wins (spec 005, FR-061)
                }
                if (existed && force && sameAsActive(k, id, e.getValue())) {
                    kept++;
                    continue; // --force adds a version only where the YAML differs
                }
                List<JsonNode> versions = new ArrayList<>(e.getValue());
                versions.sort(java.util.Comparator.comparingInt(r -> version(r, 1)));
                for (JsonNode raw : versions) {
                    JsonNode def = raw.has("definition") && raw.get("definition").isObject() ? raw.get("definition") : raw;
                    if (k == Kind.ORDER_FAMILY) {
                        upsertOrderFamily(id, text(raw, def, "orderFamily"), text(raw, def, "description"), actor, source);
                        continue;
                    }
                    Document fields = switch (k) {
                        case ADAPTER -> new Document("sourceTopic", text(raw, def, "sourceTopic"));
                        case TEMPLATE -> new Document("defaultDisplayName", text(raw, def, "defaultDisplayName"))
                                .append("domain", text(raw, def, "domain"));
                        default -> new Document("orderType", text(raw, def, "orderType")).append("itemType", text(raw, def, "itemType"))
                                .append("entityLevel", "ORDER_ITEM".equalsIgnoreCase(text(raw, def, "entityLevel")) ? "ORDER_ITEM" : "ORDER");
                    };
                    // a forced re-import gets the next number; a first import keeps the YAML's version numbers
                    Integer explicit = existed ? null : version(raw, 1);
                    Item saved = newVersion(k, id, Document.parse(JSON.writeValueAsString(def)), fields, actor, source, explicit);
                    if (!raw.path("active").asBoolean(def.path("active").asBoolean(true))) {
                        setActive(k, saved.id(), false);
                    }
                }
                n++;
            }
            imported.put(k.bundleKey, n);
        }
        imported.put("keptFromMongo", kept);
        return imported;
    }

    /** True when the bundle's newest definition of this item equals MongoDB's active one (key order ignored). */
    private boolean sameAsActive(Kind k, String id, List<JsonNode> versions) {
        try {
            JsonNode newest = versions.stream().max(java.util.Comparator.comparingInt(r -> version(r, 1))).orElseThrow();
            JsonNode def = newest.has("definition") && newest.get("definition").isObject() ? newest.get("definition") : newest;
            Item current = active(k).stream().filter(i -> i.id().equals(id)).findFirst().orElse(null);
            if (current == null) {
                return false;
            }
            JsonNode have = JSON.readTree(current.definition().toJson());
            return normalized(have).equals(normalized(def));
        } catch (Exception e) {
            return false;
        }
    }

    /** Definition without version bookkeeping, for comparison. */
    private static JsonNode normalized(JsonNode def) {
        JsonNode copy = def.deepCopy();
        if (copy instanceof com.fasterxml.jackson.databind.node.ObjectNode o) {
            o.remove(List.of("version", "active", "enabled"));
        }
        return copy;
    }

    private static int version(JsonNode raw, int fallback) {
        JsonNode def = raw.has("definition") && raw.get("definition").isObject() ? raw.get("definition") : raw;
        return raw.has("version") ? raw.path("version").asInt(fallback) : def.path("version").asInt(fallback);
    }

    private static String text(JsonNode raw, JsonNode def, String field) {
        JsonNode v = raw.has(field) ? raw.get(field) : def.get(field);
        return v == null || v.isNull() || v.asText().isBlank() ? null : v.asText();
    }

    // ------------------------------------------------------------------ publish

    /** Builds the bundle from the active versions and validates it the way the processor and engine will load it. */
    public Assembly assemble(int bundleVersion, String actor) throws Exception {
        ObjectNode content = JSON.createObjectNode();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Kind k : List.of(Kind.ORDER_FAMILY, Kind.ADAPTER, Kind.TEMPLATE, Kind.WORKFLOW)) {
            ArrayNode arr = JSON.createArrayNode();
            for (Item i : active(k)) {
                arr.add(record(i));
            }
            content.set(k.bundleKey, arr);
            counts.put(k.bundleKey, arr.size());
        }
        String hash = sha256(JSON.writeValueAsString(content));
        ObjectNode bundle = JSON.createObjectNode();
        bundle.put("bundleVersion", bundleVersion);
        bundle.put("publishedBy", actor);
        bundle.put("contentHash", hash);
        bundle.setAll(content);
        String json = JSON.writeValueAsString(bundle);
        List<String> problems = new ArrayList<>();
        try {
            CompiledAdapterRegistry adapters = CompiledAdapterRegistry.fromBundleJson(json);
            if (adapters.getAdapterCount() != counts.get("adapters")) {
                problems.add("only " + adapters.getAdapterCount() + " of " + counts.get("adapters")
                        + " adapters compile; check each adapter's sourceTopic and mappings");
            }
        } catch (RuntimeException e) {
            problems.add("adapters: " + e.getMessage());
        }
        try {
            CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(json);
            for (Item w : active(Kind.WORKFLOW)) {
                if (registry.getExactBlueprintVersion(w.id(), w.version()) == null) {
                    problems.add("workflow " + w.id() + " does not load (check its steps and templates)");
                }
            }
        } catch (RuntimeException e) {
            problems.add("workflows: " + e.getMessage());
        }
        // Every milestone trigger path must be one the processor and engine can resolve (spec 004, FR-044)
        java.util.Set<String> badPaths = new java.util.TreeSet<>();
        com.jeopardy.engine.core.engine.TriggerPaths.forEachPath(JSON.readTree(json), path -> {
            String why = com.jeopardy.engine.core.engine.TriggerPaths.problem(path);
            if (why != null) {
                badPaths.add(why);
            }
        });
        problems.addAll(badPaths);
        return new Assembly(json, hash, counts, problems);
    }

    /** The bundle record of one item, in the shape the registries read (fields plus {@code definition}). */
    static ObjectNode record(Item i) throws Exception {
        ObjectNode r = JSON.createObjectNode();
        JsonNode def = JSON.readTree(i.definition().toJson(RELAXED));
        switch (i.kind()) {
            case ADAPTER -> {
                r.put("adapterId", i.id());
                r.put("version", i.version());
                r.put("sourceTopic", (String) i.fields().get("sourceTopic"));
                r.put("active", true);
            }
            case TEMPLATE -> {
                r.put("templateId", i.id());
                r.put("version", i.version());
                r.put("defaultDisplayName", (String) i.fields().get("defaultDisplayName"));
                r.put("domain", (String) i.fields().get("domain"));
                r.put("active", true);
            }
            case WORKFLOW -> {
                r.put("blueprintId", i.id());
                r.put("version", i.version());
                r.put("orderType", (String) i.fields().get("orderType"));
                r.put("itemType", (String) i.fields().get("itemType"));
                r.put("entityLevel", (String) i.fields().get("entityLevel"));
                r.put("active", true);
            }
            case ORDER_FAMILY -> {
                r.put("orderType", i.id());
                r.put("orderFamily", (String) i.fields().get("orderFamily"));
                return r;
            }
        }
        r.set("definition", def);
        return r;
    }

    /** Publishes an assembled bundle with its audit fields. @return the publication's bundle version */
    public int publish(Assembly a, int bundleVersion, String actor, String source, Map<String, Object> changeSummary) {
        if (!a.valid()) {
            throw new IllegalArgumentException("config does not validate: " + String.join("; ", a.problems()));
        }
        Document audit = new Document("source", source).append("contentHash", a.contentHash()).append("counts", new Document(
                new LinkedHashMap<>(a.counts()))).append("changes", new Document(changeSummary == null ? Map.of() : changeSummary));
        publications.publish(bundleVersion, a.json(), actor, new Date(), audit);
        return bundleVersion;
    }

    public int nextBundleVersion() {
        return publications.latest().map(p -> p.bundleVersion() + 1).orElse(1);
    }

    /** Content hash of the latest publication (to skip publishing an unchanged bundle). */
    public Optional<String> latestContentHash() {
        return publications.latest().map(p -> {
            try {
                return JSON.readTree(p.bundleJson()).path("contentHash").asText(null);
            } catch (Exception e) {
                return null;
            }
        });
    }

    private static Item item(Kind k, Document d) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String f : List.of("sourceTopic", "defaultDisplayName", "domain", "orderType", "itemType", "entityLevel",
                "orderFamily", "description")) {
            if (d.get(f) != null) {
                fields.put(f, d.get(f));
            }
        }
        Document def = d.get("definition", Document.class);
        return new Item(k, d.getString(k.idField), d.getInteger("version", 1), Boolean.TRUE.equals(d.getBoolean("active")),
                def == null ? new Document() : def, fields, d.getString("createdBy"), d.getDate("createdAt"), d.getString("source"));
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
