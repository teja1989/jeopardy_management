package com.jeopardy.platform.topics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Jeopardy's own MSK topics, defined in one file (spec 001, FR-020). */
public final class TopicDefinitions {

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9._-]{1,249}$");
    private static final Pattern CONFIG_KEY = Pattern.compile("^[a-z0-9.]{1,100}$");

    /**
     * @param keyed true when producers key records (journey key): adding partitions later moves keys, so the
     *              provisioner warns loudly before doing it
     */
    public record Topic(String name, int partitions, short replicationFactor, Map<String, String> configs, boolean keyed) {
    }

    private TopicDefinitions() {
    }

    public static List<Topic> load(Path file) throws IOException {
        JsonNode root = new ObjectMapper().readTree(file.toFile());
        JsonNode topics = root.get("topics");
        if (topics == null || !topics.isArray() || topics.isEmpty()) {
            throw new IllegalArgumentException(file + ": expected a non-empty \"topics\" array");
        }
        List<Topic> out = new ArrayList<>();
        for (JsonNode t : topics) {
            String name = text(t, "name");
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid topic name \"" + name + "\"");
            }
            int partitions = t.path("partitions").asInt(-1);
            if (partitions < 1 || partitions > 10_000) {
                throw new IllegalArgumentException(name + ": partitions must be 1..10000");
            }
            int rf = t.path("replicationFactor").asInt(-1);
            if (rf < 1 || rf > 5) {
                throw new IllegalArgumentException(name + ": replicationFactor must be 1..5");
            }
            Map<String, String> configs = new LinkedHashMap<>();
            JsonNode c = t.get("configs");
            if (c != null) {
                c.fields().forEachRemaining(e -> {
                    if (!CONFIG_KEY.matcher(e.getKey()).matches()) {
                        throw new IllegalArgumentException(name + ": invalid config key \"" + e.getKey() + "\"");
                    }
                    configs.put(e.getKey(), e.getValue().asText());
                });
            }
            out.add(new Topic(name, partitions, (short) rf, configs, t.path("keyed").asBoolean(false)));
        }
        return out;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.asText().isBlank()) {
            throw new IllegalArgumentException("topic entry is missing \"" + field + "\"");
        }
        return v.asText();
    }
}
