package com.jeopardy.console.journeys;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.store.ConfigStore;
import com.mongodb.client.MongoDatabase;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The workflows of the latest config publication (FR-012, `GET /workflows`): what the tracker draws as upcoming stages
 * and the journey view reads for companion coupling. Re-read at most every 30 seconds.
 */
@Component
public class WorkflowCatalog {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long TTL_MS = 30_000;

    private final ConfigStore config;
    private volatile List<JourneyBlueprintRecord> cached = List.of();
    private volatile long loadedAt;

    public WorkflowCatalog(MongoDatabase db) {
        this.config = new ConfigStore(db);
    }

    public List<JourneyBlueprintRecord> findActiveBlueprints() {
        long now = System.currentTimeMillis();
        if (now - loadedAt < TTL_MS) {
            return cached;
        }
        Optional<ConfigStore.Publication> latest = config.latest();
        List<JourneyBlueprintRecord> out = new ArrayList<>();
        if (latest.isPresent()) {
            try {
                JsonNode bundle = JSON.readTree(latest.get().bundleJson());
                JsonNode blueprints = bundle.has("content") ? bundle.path("content").path("blueprints") : bundle.path("blueprints");
                Instant at = latest.get().publishedAt() == null ? null : latest.get().publishedAt().toInstant();
                for (JsonNode bp : blueprints) {
                    if (bp.path("active").asBoolean(true)) {
                        out.add(new JourneyBlueprintRecord(bp.path("blueprintId").asText(), bp.path("version").asInt(1),
                                bp.path("entityLevel").asText(null), bp.path("orderType").asText(null),
                                bp.path("itemType").asText(null), true, bp, latest.get().publishedBy(), at));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("latest config publication is not readable: " + e.getMessage(), e);
            }
        }
        cached = List.copyOf(out);
        loadedAt = now;
        return cached;
    }
}
