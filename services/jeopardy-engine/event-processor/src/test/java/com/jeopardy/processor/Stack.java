package com.jeopardy.processor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.processor.config.ProcessorProperties;
import com.jeopardy.processor.lane.LaneWorker;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.kafka.KafkaContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Real Kafka and MongoDB 6.0 (replica set) for the whole test run; the ClickHouse archive is off in tests. Every test gets its own database,
 * source topics (suffixed), journey topic and group prefix, so tests never see each other's data.
 */
final class Stack {

    static final Path REPO = Path.of("../../..").toAbsolutePath().normalize();
    static final ObjectMapper JSON = new ObjectMapper();

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");
    private static final AtomicInteger SEQ = new AtomicInteger();

    static {
        Stream.of(MONGO, KAFKA).parallel().forEach(GenericContainer::start);
    }

    private Stack() {
    }

    /** One isolated test namespace. */
    static final class Ns implements AutoCloseable {
        final String suffix = "t" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 6);
        final MongoClient client = MongoClients.create(MONGO.getReplicaSetUrl());
        final MongoDatabase db = client.getDatabase("ep_" + suffix.replace('-', '_'));
        final String journeyTopic = "jeopardy.journey-events.v1." + suffix;
        final String groupPrefix = "jeopardy-ep-" + suffix + "-";
        final List<ProcessorRuntime> runtimes = new ArrayList<>();

        Ns() {
            createTopic(journeyTopic, 6);
        }

        /** A source topic for this test: the real name plus the suffix. */
        String topic(String base) {
            return base + "." + suffix;
        }

        /** Publishes the repository's config/ bundle, with every adapter's topic suffixed for this test. */
        void publishBundle(int version) throws IOException {
            ConfigBundleBuilder.Bundle b = ConfigBundleBuilder.build(REPO.resolve("config"), version, "test");
            String json = b.json().replaceAll("\"sourceTopic\":\"([^\"]+)\"", "\"sourceTopic\":\"$1." + suffix + "\"");
            new ConfigStore(db).publish(version, json, "test", new Date());
        }

        void lane(String laneId, String baseTopic, LaneDefinition.Mode mode, int partitions) {
            lane(laneId, baseTopic, mode, partitions, Map.of());
        }

        void lane(String laneId, String baseTopic, LaneDefinition.Mode mode, int partitions, Map<String, Object> extra) {
            createTopic(topic(baseTopic), partitions);
            Map<String, Object> m = new java.util.HashMap<>(Map.of("laneId", laneId, "topic", topic(baseTopic),
                    "mode", mode.name(), "startFrom", "earliest", "consumers", 2));
            m.putAll(extra);
            var r = new TopicLaneStore(db).apply(LaneDefinition.fromMap(m), "test", new Date());
            if (!r.problems().isEmpty()) {
                throw new IllegalStateException(r.problems().toString());
            }
        }

        ProcessorProperties props(String clickhouseUrl) {
            return new ProcessorProperties("test-" + suffix + "-" + runtimes.size(),
                    new ProcessorProperties.Mongo(MONGO.getReplicaSetUrl(), db.getName()),
                    new ProcessorProperties.Kafka(KAFKA.getBootstrapServers(), journeyTopic, groupPrefix, Duration.ofSeconds(30)),
                    new ProcessorProperties.Correlation(Duration.ofMillis(300), Duration.ofSeconds(5), 100, 6, 10_000,
                            Duration.ofHours(1)),
                    new ProcessorProperties.Archive(clickhouseUrl != null, clickhouseUrl == null ? "http://unused" : clickhouseUrl,
                            "jeopardy", "jeopardy", "jeopardy", Duration.ofSeconds(3), 64, Duration.ofSeconds(1),
                            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30), 1000, 10),
                    new ProcessorProperties.Actuator("ops", "secret"),
                    Duration.ofSeconds(1), Duration.ofSeconds(1), 900_000);
        }

        ProcessorRuntime start() {
            return start(props(null), LaneWorker.CommitHook.NONE);
        }

        ProcessorRuntime start(ProcessorProperties props, LaneWorker.CommitHook hook) {
            ProcessorRuntime r = new ProcessorRuntime(props, new Properties(), ProcessorMetrics.noop(), Clock.systemUTC(), hook);
            runtimes.add(r);
            r.start();
            return r;
        }

        void produce(String baseTopic, String value) {
            produceRaw(topic(baseTopic), value);
        }

        /** Every record on this test's journey topic so far: key, value and headers. */
        List<ConsumerRecord<String, String>> journeyEvents(int atLeast, Duration timeout) {
            List<ConsumerRecord<String, String>> out = new ArrayList<>();
            Properties p = new Properties();
            p.put("bootstrap.servers", KAFKA.getBootstrapServers());
            p.put("key.deserializer", StringDeserializer.class.getName());
            p.put("value.deserializer", StringDeserializer.class.getName());
            p.put("auto.offset.reset", "earliest");
            p.put("enable.auto.commit", "false");
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
                var partitions = c.partitionsFor(journeyTopic).stream()
                        .map(pi -> new org.apache.kafka.common.TopicPartition(journeyTopic, pi.partition())).toList();
                c.assign(partitions);
                c.seekToBeginning(partitions);
                long deadline = System.currentTimeMillis() + timeout.toMillis();
                while (System.currentTimeMillis() < deadline) {
                    c.poll(Duration.ofMillis(300)).forEach(out::add);
                    if (out.size() >= atLeast && atLeast > 0) {
                        // drain what is already there
                        c.poll(Duration.ofMillis(300)).forEach(out::add);
                        break;
                    }
                }
            }
            return out;
        }

        @Override
        public void close() {
            runtimes.forEach(r -> {
                try {
                    r.close();
                } catch (RuntimeException ignored) {
                    // already closed
                }
            });
            client.close();
        }
    }

    static void createTopic(String name, int partitions) {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(name, partitions, (short) 1))).all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (!(e.getCause() instanceof org.apache.kafka.common.errors.TopicExistsException)) {
                throw new IllegalStateException(e);
            }
        }
    }

    static void produceRaw(String topic, String value) {
        Properties p = new Properties();
        p.put("bootstrap.servers", KAFKA.getBootstrapServers());
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            producer.send(new ProducerRecord<>(topic, null, value)).get(30, TimeUnit.SECONDS); // no key, like OMS
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The synthetic samples, in file order. */
    static List<JsonNode> samples() throws IOException {
        try (Stream<Path> files = Files.list(REPO.resolve("samples/oms"))) {
            List<JsonNode> out = new ArrayList<>();
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                out.add(JSON.readTree(f.toFile()));
            }
            return out;
        }
    }

    static String payloadOf(JsonNode sample) {
        return sample.has("payloadRaw") ? sample.get("payloadRaw").asText() : sample.get("payload").toString();
    }

    static void await(Duration timeout, BooleanSupplier condition, String what) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("timed out after " + timeout + " waiting for: " + what);
    }
}
