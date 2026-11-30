package com.jeopardy.engineapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One real order end to end: a sales upgrade with 5 handsets, each with a 60-day trade-in, as OMS, Flowable,
 * fulfilment, provisioning and billing send it (samples/scenarios/sales-5-items-tradein.json), through the real event
 * processor and the real journey engine.
 */
class SalesOrderScenarioIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String[]> LANES = List.of(new String[] {"orders", "domain.order.events"},
            new String[] {"flowable", "flowable.activity.events"}, new String[] {"fulfilment", "domain.fulfillment.events"},
            new String[] {"provisioning", "domain.provisioning.events"}, new String[] {"billing", "domain.billing.events"});

    @Test
    @DisplayName("004/SC-001 a 5-item sales order with a trade-in per item: order, items and trade-ins each complete every milestone, linked, within SLA, trade-ins not closed by the order's completion (004/FR-045)")
    void salesOrderWithTradeInsCompletesEndToEnd() throws Exception {
        run(null);
    }

    @Test
    @DisplayName("004/FR-045 the same order with the billing system lagging behind all others: every close is held until billing lands, then applied")
    void billingLaggingBehindFlowableStillCloses() throws Exception {
        run("domain.billing.events");
    }

    @Test
    @DisplayName("004/FR-045 the same order with Flowable lagging: the order's close arrives first, each item's own earlier close moves the close time back")
    void flowableLaggingStillRecordsTheRightCloseTime() throws Exception {
        run("flowable.activity.events");
    }

    /** Replays the scenario; with a lagging topic, every event of that topic arrives after all the others. */
    private void run(String laggingTopic) throws Exception {
        JsonNode scenario = JSON.readTree(EngineStack.REPO.resolve("samples/scenarios/sales-5-items-tradein.json").toFile());
        Instant base = Instant.now().minus(12, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        try (EngineStack.Ns ns = new EngineStack.Ns(6)) {
            ConfigBundleBuilder.Bundle b = ConfigBundleBuilder.build(EngineStack.REPO.resolve("config"), 1, "test");
            String bundle = b.json().replaceAll("\"sourceTopic\":\"([^\"]+)\"", "\"sourceTopic\":\"$1." + ns.suffix + "\"");
            new ConfigStore(ns.db).publish(1, bundle, "test", new Date());
            for (String[] lane : LANES) {
                EngineStack.createTopic(lane[1] + "." + ns.suffix, 3);
                var r = new TopicLaneStore(ns.db).apply(LaneDefinition.fromMap(Map.of("laneId", lane[0],
                        "topic", lane[1] + "." + ns.suffix, "mode", "LIVE", "startFrom", "earliest", "consumers", 1)), "test", new Date());
                assertThat(r.problems()).isEmpty();
            }
            ProcessorRuntime processor = new ProcessorRuntime(processorProps(ns), new Properties(), ProcessorMetrics.noop(),
                    Clock.systemUTC(), LaneWorker.CommitHook.NONE);
            ns.running.add(processor);
            processor.start();
            ns.startEngine(Duration.ofMinutes(5), 200);

            try (KafkaProducer<String, String> producer = producer()) {
                List<JsonNode> ordered = new ArrayList<>();
                scenario.get("events").forEach(ordered::add);
                if (laggingTopic != null) {
                    ordered.sort(java.util.Comparator.comparing(e -> e.get("topic").asText().equals(laggingTopic)));
                }
                for (JsonNode e : ordered) {
                    ObjectNode payload = (ObjectNode) e.get("payload").deepCopy();
                    payload.put("eventTime", base.plusSeconds(e.get("t").asLong()).toString());
                    producer.send(new ProducerRecord<>(e.get("topic").asText() + "." + ns.suffix, null, payload.toString()))
                            .get(30, TimeUnit.SECONDS);
                }
            }

            JsonNode exp = scenario.get("expected");
            List<JsonNode> all = new ArrayList<>();
            all.add(exp.get("order"));
            exp.get("items").forEach(all::add);
            exp.get("tradeIns").forEach(all::add);
            EngineStack.await(Duration.ofSeconds(120), () -> all.stream().allMatch(x -> allCompleted(ns, x)),
                    "order, 5 items and 5 trade-ins with every milestone completed");

            for (JsonNode x : all) {
                Document v = view(ns, x.get("entityKey").asText());
                assertThat(v.getString("journeyKey")).as(x.get("entityKey").asText()).isEqualTo(x.get("journeyKey").asText());
                assertThat(v.getString("blueprintId")).as(x.get("entityKey").asText()).isEqualTo(x.get("blueprintId").asText());
                // 004/FR-049: written per event, the whole order's health on each of its records
                assertThat(v.getString("orderHealth")).as(x.get("entityKey").asText() + " order health").isEqualTo("COMPLETED");
                List<Document> ms = v.getList("milestones", Document.class);
                assertThat(ms).as(x.get("entityKey").asText()).hasSize(x.get("milestones").asInt())
                        .allSatisfy(m -> assertThat(m.getString("status")).as(x.get("entityKey").asText() + " " + m.getString("milestoneId"))
                                .isEqualTo("COMPLETED"));
            }
            // trade-ins are their own journeys, linked to the order and to their line item
            for (JsonNode t : exp.get("tradeIns")) {
                List<String> targets = view(ns, t.get("entityKey").asText()).getList("links", Document.class).stream()
                        .map(l -> l.getString("targetEntityKey")).toList();
                List<String> want = new ArrayList<>();
                t.get("linkedTo").forEach(n -> want.add(n.asText()));
                assertThat(targets).as(t.get("entityKey").asText()).containsAll(want);
                // closed by its own Flowable process at day 11, not by the order's ORDER_COMPLETED at hour 30
                Document close = view(ns, t.get("entityKey").asText()).getList("milestones", Document.class).stream()
                        .filter(m -> "T6".equals(m.getString("milestoneId"))).findFirst().orElseThrow();
                assertThat(close.getDate("completedAt").toInstant()).as(t.get("entityKey").asText() + " closed by its own process")
                        .isAfter(base.plus(Duration.ofDays(11)));
            }
            // each item closes when its own Flowable sub-process completes (t = 30h15m + 3 s per item), whatever arrived first
            for (int n = 0; n < 5; n++) {
                JsonNode item = exp.get("items").get(n);
                Document s7 = view(ns, item.get("entityKey").asText()).getList("milestones", Document.class).stream()
                        .filter(m -> "S7".equals(m.getString("milestoneId"))).findFirst().orElseThrow();
                assertThat(s7.getDate("completedAt").toInstant()).as(item.get("entityKey").asText() + " close time")
                        .isEqualTo(base.plusSeconds(30 * 3600 + 15 * 60 + 3L * n));
            }
            // items belong to the order journey
            assertThat(ns.db.getCollection("journeys").find(new Document("_id", exp.get("order").get("journeyKey").asText())).first()
                    .getList("entities", Document.class)).hasSize(6);
            // Flowable noise never reached a journey; nothing parked; no SLA was breached
            assertThat(ns.db.getCollection("journey_events").countDocuments(new Document("eventType", "VARIABLE_UPDATED"))).isZero();
            assertThat(ns.db.getCollection("dead_letters").countDocuments()).as("dead letters").isZero();
            assertThat(ns.db.getCollection("entity_views").countDocuments(new Document("milestones.status", "BREACHED"))).isZero();
            assertThat(ns.db.getCollection("jeopardy_cases").countDocuments()).as("jeopardy cases").isZero();
        }
    }

    private static Document view(EngineStack.Ns ns, String entityKey) {
        return ns.db.getCollection("entity_views").find(new Document("_id", entityKey)).first();
    }

    private static boolean allCompleted(EngineStack.Ns ns, JsonNode x) {
        Document v = view(ns, x.get("entityKey").asText());
        if (v == null || v.getList("milestones", Document.class) == null) {
            return false;
        }
        List<Document> ms = v.getList("milestones", Document.class);
        return ms.size() == x.get("milestones").asInt() && ms.stream().allMatch(m -> "COMPLETED".equals(m.getString("status")));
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
}
