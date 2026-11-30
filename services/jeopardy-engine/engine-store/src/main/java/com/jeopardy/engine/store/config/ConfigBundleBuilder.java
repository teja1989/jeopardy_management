package com.jeopardy.engine.store.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * Builds the config bundle from the {@code config/} YAML files (spec 003, FR-041), the same shape the console's
 * publisher produces: {@code adapters}, {@code templates}, {@code blueprints}, {@code orderFamilies}.
 *
 * <pre>
 * config/adapters/*.yaml     one adapter per file, or adapters: [...]
 * config/templates/*.yaml    templates: [...]
 * config/blueprints/*.yaml   blueprints: [...]
 * config/taxonomy/*.yaml     families: [{familyId, orderTypes: [{orderType}]}]
 * </pre>
 *
 * It refuses to build a bundle the processor or engine would not fully load: every adapter must compile, every
 * blueprint must resolve with its templates, and adapter topics must be unique.
 */
public final class ConfigBundleBuilder {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A built bundle. {@code contentHash} covers the content only, so re-publishing unchanged files is detectable. */
    public record Bundle(String json, String contentHash, int adapters, int templates, int blueprints, int orderTypes) {
    }

    private ConfigBundleBuilder() {
    }

    public static Bundle build(Path configDir, int bundleVersion, String publishedBy) throws IOException {
        ArrayNode adapters = JSON.createArrayNode();
        ArrayNode templates = JSON.createArrayNode();
        ArrayNode blueprints = JSON.createArrayNode();
        ArrayNode families = JSON.createArrayNode();
        List<String> problems = new ArrayList<>();
        List<String> topics = new ArrayList<>();

        List<JsonNode> adapterDocs = new ArrayList<>();
        List<String> adapterFiles = new ArrayList<>();
        for (Path f : yaml(configDir.resolve("adapters"))) {
            JsonNode doc = YAML.readTree(f.toFile());
            // One adapter per file, or a file with "adapters: [...]"
            for (JsonNode a : doc.has("adapters") ? doc.get("adapters") : JSON.createArrayNode().add(doc)) {
                adapterDocs.add(a);
                adapterFiles.add(f.getFileName().toString());
            }
        }
        for (int i = 0; i < adapterDocs.size(); i++) {
            JsonNode a = adapterDocs.get(i);
            String f = adapterFiles.get(i);
            String topic = a.path("sourceTopic").asText(null);
            if (topic == null || a.path("adapterId").asText(null) == null) {
                problems.add(f + ": adapterId and sourceTopic are required");
                continue;
            }
            if (topics.contains(topic)) {
                problems.add(f + ": topic " + topic + " already has an adapter");
            }
            topics.add(topic);
            adapters.add(a);
        }
        for (Path f : yaml(configDir.resolve("templates"))) {
            YAML.readTree(f.toFile()).path("templates").forEach(templates::add);
        }
        for (Path f : yaml(configDir.resolve("blueprints"))) {
            YAML.readTree(f.toFile()).path("blueprints").forEach(blueprints::add);
        }
        for (Path f : yaml(configDir.resolve("taxonomy"))) {
            for (JsonNode fam : YAML.readTree(f.toFile()).path("families")) {
                for (JsonNode ot : fam.path("orderTypes")) {
                    ObjectNode o = JSON.createObjectNode();
                    o.put("orderType", ot.path("orderType").asText());
                    o.put("orderFamily", fam.path("familyId").asText());
                    families.add(o);
                }
            }
        }

        ObjectNode content = JSON.createObjectNode();
        content.set("orderFamilies", families);
        content.set("adapters", adapters);
        content.set("templates", templates);
        content.set("blueprints", blueprints);
        String contentHash = sha256(JSON.writeValueAsString(content));

        ObjectNode bundle = JSON.createObjectNode();
        bundle.put("bundleVersion", bundleVersion);
        bundle.put("publishedBy", publishedBy);
        bundle.put("contentHash", contentHash);
        bundle.setAll(content);
        String json = JSON.writeValueAsString(bundle);

        try {
            CompiledAdapterRegistry compiled = CompiledAdapterRegistry.fromBundleJson(json);
            if (compiled.getAdapterCount() != adapters.size()) {
                problems.add("only " + compiled.getAdapterCount() + " of " + adapters.size()
                        + " adapters are enabled and compile; check 'enabled' and 'sourceTopic'");
            }
        } catch (RuntimeException e) {
            problems.add("adapters don't compile: " + e.getMessage());
        }
        CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(json);
        for (JsonNode bp : blueprints) {
            String id = bp.path("blueprintId").asText(null);
            int v = bp.path("version").asInt(1);
            if (id == null || registry.getExactBlueprintVersion(id, v) == null) {
                problems.add("blueprint " + id + " v" + v + " doesn't load (unknown template or invalid steps)");
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(problems);
        }
        return new Bundle(json, contentHash, adapters.size(), templates.size(), blueprints.size(), families.size());
    }

    /** The content hash of an already-published bundle, or null for one published without it (e.g. by the console). */
    public static String contentHashOf(String bundleJson) {
        try {
            JsonNode n = JSON.readTree(bundleJson).get("contentHash");
            return n == null ? null : n.asText();
        } catch (IOException e) {
            return null;
        }
    }

    private static List<Path> yaml(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".yml")).sorted().toList();
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static final class InvalidConfigException extends IllegalArgumentException {
        private final List<String> problems;

        public InvalidConfigException(List<String> problems) {
            super("config is invalid:\n  - " + String.join("\n  - ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }
}
