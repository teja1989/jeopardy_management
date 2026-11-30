package com.jeopardy.engineapp;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engineapp.config.EngineProperties;
import com.jeopardy.engineapp.ops.EngineMetrics;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.kafka.KafkaContainer;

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
 * Real Kafka and MongoDB 6.0 (replica set) for the whole run. Every test gets its own database, journey and
 * notification topics and consumer group, so tests never see each other's data.
 */
final class EngineStack {

    static final Path REPO = Path.of("../../..").toAbsolutePath().normalize();
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");
    private static final AtomicInteger SEQ = new AtomicInteger();

    static {
        Stream.of(MONGO, KAFKA).parallel().forEach(GenericContainer::start);
    }

    private EngineStack() {
    }

    static final class Ns implements AutoCloseable {
        final String suffix = "e" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 6);
        final MongoClient client = MongoClients.create(MONGO.getReplicaSetUrl());
        final MongoDatabase db = client.getDatabase("eng_" + suffix.replace('-', '_'));
        final String journeyTopic = "jeopardy.journey-events.v1." + suffix;
        final String notificationsTopic = "jeopardy.notifications.v1." + suffix;
        final int partitions;
        final List<AutoCloseable> running = new ArrayList<>();
        private final KafkaProducer<String, String> producer;

        Ns(int partitions) {
            this.partitions = partitions;
            createTopic(journeyTopic, partitions);
            createTopic(notificationsTopic, 3);
            Properties p = new Properties();
            p.put("bootstrap.servers", KAFKA.getBootstrapServers());
            p.put("key.serializer", StringSerializer.class.getName());
            p.put("value.serializer", StringSerializer.class.getName());
            p.put("linger.ms", "5");
            this.producer = new KafkaProducer<>(p);
        }

        void publishBundle(String bundleJson) {
            new ConfigStore(db).publish(1, bundleJson, "test", new Date());
        }

        EngineProperties props(Duration idleTimeout, int maxPollRecords) {
            return new EngineProperties("eng-" + suffix + "-" + running.size(),
                    new EngineProperties.Mongo(MONGO.getReplicaSetUrl(), db.getName()),
                    new EngineProperties.Kafka(KAFKA.getBootstrapServers(), "jeopardy-engine-" + suffix, journeyTopic,
                            notificationsTopic, Duration.ofSeconds(30)),
                    3, maxPollRecords,
                    new EngineProperties.Watermark(Duration.ofMinutes(2), idleTimeout, Duration.ofMillis(500)),
                    new EngineProperties.Timers(Duration.ofMillis(200), Duration.ofSeconds(30), 200),
                    Duration.ofMinutes(30),
                    new EngineProperties.Relay(Duration.ofMillis(100), Duration.ofSeconds(30), 500),
                    new EngineProperties.Retry(Duration.ofMillis(500), Duration.ofSeconds(30), 100, Duration.ofHours(1)),
                    new EngineProperties.Routing("UNASSIGNED", Duration.ofSeconds(30)),
                    EngineProperties.Analytics.rowsOnly(true),
                    new EngineProperties.Actuator("ops", "secret"),
                    Duration.ofSeconds(1));
        }

        EngineRuntime startEngine(Duration idleTimeout, int maxPollRecords) {
            EngineRuntime r = new EngineRuntime(props(idleTimeout, maxPollRecords), new Properties(), EngineMetrics.noop(),
                    Clock.systemUTC());
            running.add(r);
            r.start();
            return r;
        }

        /** Sends a canonical event to the journey topic, keyed by its journey, on an explicit partition. */
        void send(String journeyKey, int partition, CanonicalEvent ev) {
            producer.send(new ProducerRecord<>(journeyTopic, partition, journeyKey, CanonicalEventCodec.toJson(ev)));
        }

        void flush() {
            producer.flush();
        }

        List<ConsumerRecord<String, String>> notifications(Duration timeout, int atLeast) {
            return readAll(notificationsTopic, timeout, atLeast);
        }

        @Override
        public void close() {
            for (int i = running.size() - 1; i >= 0; i--) {
                try {
                    running.get(i).close();
                } catch (Exception ignored) {
                    // already closed
                }
            }
            producer.close();
            client.close();
        }
    }

    static List<ConsumerRecord<String, String>> readAll(String topic, Duration timeout, int atLeast) {
        List<ConsumerRecord<String, String>> out = new ArrayList<>();
        Properties p = new Properties();
        p.put("bootstrap.servers", KAFKA.getBootstrapServers());
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("enable.auto.commit", "false");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            List<TopicPartition> tps = c.partitionsFor(topic).stream().map(pi -> new TopicPartition(topic, pi.partition())).toList();
            c.assign(tps);
            c.seekToBeginning(tps);
            long deadline = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadline) {
                c.poll(Duration.ofMillis(300)).forEach(out::add);
                if (atLeast > 0 && out.size() >= atLeast) {
                    c.poll(Duration.ofMillis(300)).forEach(out::add);
                    break;
                }
            }
        }
        return out;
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
