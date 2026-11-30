package com.jeopardy.processor.ops;

import com.jeopardy.processor.ProcessorRuntime;
import com.jeopardy.processor.archive.ClickHouseRawEvents;
import com.jeopardy.processor.lane.LaneState;
import com.jeopardy.processor.lane.LaneStatus;
import org.bson.Document;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * FR-031. DOWN only when MongoDB or Kafka can't be reached (nothing can be processed). Lane problems are reported
 * but don't fail health: one bad lane must not get the app restarted and stop the healthy lanes. ClickHouse is
 * information only: the journey path never depends on it.
 */
@Component("processor")
public class ProcessorHealthIndicator implements HealthIndicator {

    private final ProcessorRuntime runtime;

    public ProcessorHealthIndicator(ProcessorRuntime runtime) {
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
        ClickHouseRawEvents ch = runtime.clickhouse();
        details.put("clickhouse", ch == null ? "archive off" : (ch.ping() ? "UP" : "DOWN (journeys unaffected; archive catches up later)"));
        List<LaneStatus> lanes = runtime.lanes().statuses();
        Map<String, String> laneStates = new LinkedHashMap<>();
        lanes.forEach(l -> laneStates.put(l.laneId(), l.state() + (l.detail() == null ? "" : ": " + l.detail())));
        details.put("lanes", laneStates);
        details.put("lanesInError", lanes.stream().filter(l -> l.state() == LaneState.ERROR).count());
        return (up ? Health.up() : Health.down()).withDetails(details).build();
    }
}
