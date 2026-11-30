package com.jeopardy.engineapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.processor.ProcessorRuntime;
import com.jeopardy.processor.config.ProcessorProperties;
import com.jeopardy.processor.lane.LaneWorker;
import com.jeopardy.processor.ops.ProcessorMetrics;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** SC-001: the synthetic OMS samples through the real processor and then the real engine. */
class EngineSamplesIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("004/SC-001 the samples, through the processor and the engine, are each applied once to their journeys, with an entity view per entity (004/FR-001, 004/FR-002, 004/FR-006, 004/FR-043, 004/FR-032, 005/FR-010)")
    void samplesReachJourneys() throws Exception {
        try (EngineStack.Ns ns = new EngineStack.Ns(6)) {
            ConfigBundleBuilder.Bundle b = ConfigBundleBuilder.build(EngineStack.REPO.resolve("config"), 1, "test");
            String json = b.json().replaceAll("\"sourceTopic\":\"([^\"]+)\"", "\"sourceTopic\":\"$1." + ns.suffix + "\"");
            new ConfigStore(ns.db).publish(1, json, "test", new Date());
            for (String[] lane : List.of(new String[] {"orders", "domain.order.events"},
                    new String[] {"flowable", "flowable.activity.events"}, new String[] {"fulfilment", "domain.fulfillment.events"})) {
                EngineStack.createTopic(lane[1] + "." + ns.suffix, 1);
                var r = new TopicLaneStore(ns.db).apply(LaneDefinition.fromMap(Map.of("laneId", lane[0],
                        "topic", lane[1] + "." + ns.suffix, "mode", "LIVE", "startFrom", "earliest", "consumers", 1)), "test", new Date());
                assertThat(r.problems()).isEmpty();
            }
            ProcessorRuntime processor = new ProcessorRuntime(processorProps(ns), new Properties(), ProcessorMetrics.noop(),
                    Clock.systemUTC(), LaneWorker.CommitHook.NONE);
            ns.running.add(processor);
            processor.start();
            ns.startEngine(Duration.ofMinutes(5), 200);

            Set<String> eventIds = new LinkedHashSet<>();
            Set<String> journeyKeys = new LinkedHashSet<>();
            try (KafkaProducer<String, String> producer = producer()) {
                for (JsonNode s : samples()) {
                    String payload = s.has("payloadRaw") ? s.get("payloadRaw").asText() : s.get("payload").toString();
                    producer.send(new ProducerRecord<>(s.get("topic").asText() + "." + ns.suffix, null, payload)).get(30, TimeUnit.SECONDS);
                    s.get("expected").forEach(e -> {
                        eventIds.add(e.get("eventId").asText());
                        journeyKeys.add(e.get("journeyKey").asText());
                    });
                    if (!s.get("expected").isEmpty()) {
                        int want = eventIds.size();
                        // file order matters across topics (the grandchild needs its parents): wait per sample
                        EngineStack.await(Duration.ofSeconds(60),
                                () -> ns.db.getCollection("journey_events").countDocuments() >= want, s.get("description").asText());
                    }
                }
            }
            EngineStack.await(Duration.ofSeconds(30),
                    () -> ns.db.getCollection("journey_events").countDocuments() == eventIds.size(), "every sample event applied");
            List<String> stored = ns.db.getCollection("journey_events").find().map(d -> d.getString("_id")).into(new ArrayList<>());
            assertThat(stored).containsExactlyInAnyOrderElementsOf(eventIds);
            Map<String, String> journeyOf = new HashMap<>();
            ns.db.getCollection("journey_events").find().forEach(d -> journeyOf.put(d.getString("_id"), d.getString("journeyKey")));
            assertThat(new LinkedHashSet<>(journeyOf.values())).containsExactlyInAnyOrderElementsOf(journeyKeys);
            // the order journey holds the order and its items
            Document order = ns.db.getCollection("journeys").find(new Document("_id", journeyKeys.iterator().next())).first();
            assertThat(order).isNotNull();
            assertThat(order.getList("entities", Document.class)).hasSizeGreaterThan(1);
            assertThat(ns.db.getCollection("dead_letters").countDocuments(new Document("stage", "PROCESSING"))).isZero();
            // 005/FR-010: one entity view per entity of every journey, in step with the journey documents
            long entities = 0;
            for (Document j : ns.db.getCollection("journeys").find()) {
                entities += j.getList("entities", Document.class).size();
            }
            assertThat(ns.db.getCollection("entity_views").countDocuments()).isEqualTo(entities);
            Document view = ns.db.getCollection("entity_views").find(new Document("journeyKey", order.getString("_id"))).first();
            assertThat(view.getDate("createdAt")).isNotNull();
            assertThat(view.getList("milestones", Document.class)).isNotEmpty();
            EngineStack.await(Duration.ofSeconds(30), () -> !ns.notifications(Duration.ofSeconds(2), 1).isEmpty(),
                    "live updates on the notifications topic");
        }
    }

    private static ProcessorProperties processorProps(EngineStack.Ns ns) {
        return new ProcessorProperties("ep-" + ns.suffix,
                new ProcessorProperties.Mongo(EngineStack.MONGO.getReplicaSetUrl(), ns.db.getName()),
                new ProcessorProperties.Kafka(EngineStack.KAFKA.getBootstrapServers(), ns.journeyTopic,
                        "jeopardy-ep-" + ns.suffix + "-", Duration.ofSeconds(30)),
                new ProcessorProperties.Correlation(Duration.ofMillis(300), Duration.ofSeconds(5), 100, 6, 10_000, Duration.ofHours(1)),
                new ProcessorProperties.Archive(false, "http://unused", "jeopardy", "jeopardy", "jeopardy", Duration.ofSeconds(3), 64,
                        Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30), 1000, 10),
                new ProcessorProperties.Actuator("ops", "secret"),
                Duration.ofSeconds(1), Duration.ofSeconds(1), 900_000);
    }

    private static KafkaProducer<String, String> producer() {
        Properties p = new Properties();
        p.put("bootstrap.servers", EngineStack.KAFKA.getBootstrapServers());
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        return new KafkaProducer<>(p);
    }

    private static List<JsonNode> samples() throws Exception {
        try (Stream<Path> files = Files.list(EngineStack.REPO.resolve("samples/oms"))) {
            List<JsonNode> out = new ArrayList<>();
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                out.add(JSON.readTree(f.toFile()));
            }
            return out;
        }
    }
}
