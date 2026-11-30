package com.jeopardy.engineapp.ops;

import com.jeopardy.engine.store.engine.WatermarkStore;
import com.jeopardy.engineapp.EngineRuntime;
import com.jeopardy.engineapp.consume.JourneyConsumer;
import org.bson.Document;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * FR-041. DOWN only when MongoDB or Kafka can't be reached. Consumer states and watermark lag are information: a
 * backlog must not get the app restarted (that would only make it longer).
 */
@Component("engine")
public class EngineHealthIndicator implements HealthIndicator {

    private final EngineRuntime runtime;

    public EngineHealthIndicator(EngineRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public Health health() {
        Map<String, Object> details = new LinkedHashMap<>();
        boolean up = true;
        try {
            runtime.database().runCommand(new Document("ping", 1));
            details.put("mongodb", "UP");
        } catch (RuntimeException e) {
            details.put("mongodb", "DOWN: " + e.getMessage());
            up = false;
        }
        try {
            runtime.admin().describeCluster().clusterId().get(5, TimeUnit.SECONDS);
            details.put("kafka", "UP");
        } catch (Exception e) {
            details.put("kafka", "DOWN: " + e.getMessage());
            up = false;
        }
        Map<String, String> consumers = new LinkedHashMap<>();
        int i = 0;
        for (JourneyConsumer c : runtime.consumers()) {
            consumers.put("consumer-" + i++, c.state() + (c.detail() == null ? "" : ": " + c.detail()));
        }
        details.put("consumers", consumers);
        WatermarkStore.Global g = runtime.watermark().last();
        if (g != null) {
            details.put("watermarkLagSeconds", Double.isNaN(runtime.watermark().lagMs()) ? "unknown"
                    : Math.round(runtime.watermark().lagMs() / 1000));
            details.put("watermark", g.reason());
        }
        return (up ? Health.up() : Health.down()).withDetails(details).build();
    }
}
