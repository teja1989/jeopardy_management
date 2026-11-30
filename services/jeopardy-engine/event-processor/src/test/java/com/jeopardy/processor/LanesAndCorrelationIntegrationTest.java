package com.jeopardy.processor;

import com.fasterxml.jackson.databind.JsonNode;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.LaneDefinition.Mode;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.processor.lane.LaneState;
import com.jeopardy.processor.lane.LaneStatus;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LanesAndCorrelationIntegrationTest {

    static JsonNode sample(String prefix) throws Exception {
        return Stack.samples().stream().filter(s -> s.get("description") != null)
                .filter(s -> s.toString().contains(prefix)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("003/SC-005 a grandchild Flowable event seen before its parents is parked, then resolved and published automatically (003/FR-014)")
    void childBeforeParentResolvesAutomatically() throws Exception {
        try (Stack.Ns ns = new Stack.Ns()) {
            ns.publishBundle(1);
            ns.lane("flowable", "flowable.activity.events", Mode.LIVE, 1);
            ns.start();
            List<JsonNode> samples = Stack.samples();
            JsonNode root = samples.get(1), child = samples.get(2), grandchild = samples.get(3);

            ns.produce("flowable.activity.events", Stack.payloadOf(grandchild));
            Stack.await(Duration.ofSeconds(30), () -> ns.db.getCollection("dead_letters")
                    .countDocuments(new Document("stage", "CORRELATION").append("status", "RETRYING")) == 1, "parked");
            assertThat(ns.journeyEvents(0, Duration.ofSeconds(1))).isEmpty();

            ns.produce("flowable.activity.events", Stack.payloadOf(root));
            ns.produce("flowable.activity.events", Stack.payloadOf(child));
            Stack.await(Duration.ofSeconds(60), () -> ns.journeyEvents(3, Duration.ofSeconds(2)).stream()
                    .anyMatch(r -> r.value().contains("\"eventId\":\"flw-0003\"")), "grandchild published");
            var published = ns.journeyEvents(3, Duration.ofSeconds(2)).stream()
                    .filter(r -> r.value().contains("\"eventId\":\"flw-0003\"")).findFirst().orElseThrow();
            assertThat(published.key()).isEqualTo("ORD-1001");
            assertThat(published.value()).contains("\"entityKey\":\"ORD-1001:L1\"");
            Document letter = ns.db.getCollection("dead_letters").find(new Document("stage", "CORRELATION")).first();
            assertThat(letter.getString("status")).isEqualTo("RESOLVED");
        }
    }

    @Test
    @DisplayName("003/SC-002 a lane added to a running processor starts consuming without a restart; a lane without an adapter waits in ERROR; a disabled lane stops (003/FR-002, 003/FR-003)")
    void lanesChangeAtRuntime() throws Exception {
        try (Stack.Ns ns = new Stack.Ns()) {
            ns.publishBundle(1);
            ns.lane("orders", "domain.order.events", Mode.LIVE, 2);
            ProcessorRuntime rt = ns.start();
            Stack.await(Duration.ofSeconds(30), () -> state(rt, "orders") == LaneState.RUNNING, "orders running");

            // New topic, onboarded while running
            Stack.createTopic(ns.topic("domain.fulfillment.events"), 3);
            ns.produce("domain.fulfillment.events", Stack.payloadOf(Stack.samples().get(5)));
            ns.lane("fulfilment", "domain.fulfillment.events", Mode.LIVE, 3);
            Stack.await(Duration.ofSeconds(60), () -> ns.journeyEvents(1, Duration.ofSeconds(2)).stream()
                    .anyMatch(r -> r.value().contains("ful-0001")), "event from the new lane");
            assertThat(rt.lanes().statuses().stream().filter(s -> s.laneId().equals("fulfilment")).findFirst()
                    .orElseThrow().threads()).as("min(consumers=2, partitions=3)").isEqualTo(2);

            // A topic with no adapter in the bundle
            Stack.createTopic("no.adapter." + ns.suffix, 1);
            new TopicLaneStore(ns.db).apply(LaneDefinition.fromMap(Map.of("laneId", "unmapped",
                    "topic", "no.adapter." + ns.suffix)), "test", new Date());
            Stack.await(Duration.ofSeconds(30), () -> state(rt, "unmapped") == LaneState.ERROR, "unmapped in ERROR");

            // Disable a lane
            var orders = new TopicLaneStore(ns.db).find("orders").orElseThrow().definition();
            new TopicLaneStore(ns.db).apply(orders.withEnabled(false), "test", new Date());
            Stack.await(Duration.ofSeconds(30), () -> state(rt, "orders") == LaneState.STOPPED, "orders stopped");
        }
    }

    static LaneState state(ProcessorRuntime rt, String laneId) {
        return rt.lanes().statuses().stream().filter(s -> s.laneId().equals(laneId)).map(LaneStatus::state)
                .findFirst().orElse(null);
    }
}
