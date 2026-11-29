package com.jeopardy.platform.bench;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real MongoDB 6.0 single-node replica set, so transactions behave as in production. */
@Testcontainers
class MongoLatencyBenchIntegrationTest {

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");

    private static BenchConfig config(Map<String, String> flags) {
        Map<String, String> f = new HashMap<>(Map.of("threads", "16", "warmup", "1", "duration", "5",
                "rate", "100", "journeys", "2000", "event-bytes", "512"));
        f.putAll(flags);
        return BenchConfig.from(f, Map.of("MONGODB_URI", MONGO.getReplicaSetUrl())::get);
    }

    @Test
    @DisplayName("001/SC-002 sustains 250 tx/s for 20 s with p99 under 50 ms, no errors, consistent (FR-010, FR-012)")
    void sustainsTheTargetRateAndPasses() {
        BenchReport r = new MongoLatencyBench(config(Map.of("rate", "250", "duration", "20", "warmup", "2",
                "duplicate-ratio", "0.01"))).run();
        System.out.println(r.toSummary());
        assertThat(r.verdict()).as(r.toSummary()).isEqualTo(BenchReport.PASS);
        assertThat(r.achievedRate()).isGreaterThanOrEqualTo(0.95 * 250);
        assertThat(r.p99Ms()).isLessThan(50);
        assertThat(r.errors()).isZero();
        assertThat(r.consistencyPassed()).isTrue();
        assertThat(r.toJsonLine()).contains("\"verdict\":\"PASS\"").contains("\"p99\"").contains("\"achievedRate\"");
    }

    @Test
    @DisplayName("001/FR-015 duplicate events are skipped, never applied, and every journey version matches its events")
    void duplicatesAreSkippedAndStateIsConsistent() {
        BenchReport r = new MongoLatencyBench(config(Map.of("duplicate-ratio", "0.2", "journeys", "200"))).run();
        assertThat(r.duplicatesSkipped()).isGreaterThan(0);
        assertThat(r.consistencyPassed()).as(r.consistencyProblems().toString()).isTrue();
        assertThat(r.eventsStored()).isGreaterThanOrEqualTo(r.committed());
    }

    @Test
    @DisplayName("001/FR-015 the consistency check catches a journey whose version does not match its events")
    void consistencyCheckDetectsCorruption() {
        BenchConfig c = config(Map.of("database", "corrupt_bench"));
        new MongoLatencyBench(c).run();
        try (MongoClient client = MongoClients.create(MONGO.getReplicaSetUrl())) {
            MongoDatabase db = client.getDatabase("corrupt_bench");
            long committed = db.getCollection("journey_events").countDocuments();
            Document anyTouched = db.getCollection("journeys").find(new Document("version", new Document("$gt", 0))).first();
            db.getCollection("journeys").updateOne(new Document("_id", anyTouched.getString("_id")),
                    new Document("$inc", new Document("version", 1)));
            assertThat(MongoLatencyBench.checkConsistency(db, committed))
                    .anyMatch(p -> p.contains(anyTouched.getString("_id")));
        }
    }

    @Test
    @DisplayName("001/FR-013 a p99 over budget or throughput under target fails with the reason named, and a server "
            + "that can't keep up still ends the run on time")
    @org.junit.jupiter.api.Timeout(value = 60, unit = TimeUnit.SECONDS)
    void thresholdsFailTheRun() {
        BenchReport overBudget = new MongoLatencyBench(config(Map.of("p99-budget-ms", "0", "duration", "3"))).run();
        assertThat(overBudget.verdict()).isEqualTo(BenchReport.FAIL);
        assertThat(overBudget.failures()).anyMatch(f -> f.contains("p99"));
        assertThat(overBudget.exitCode()).isEqualTo(1);

        BenchReport tooSlow = new MongoLatencyBench(config(Map.of("threads", "1", "rate", "100000", "duration", "3"))).run();
        assertThat(tooSlow.verdict()).isEqualTo(BenchReport.FAIL);
        assertThat(tooSlow.failures()).anyMatch(f -> f.contains("throughput"));
    }

    @Test
    @DisplayName("001/FR-014 cleanup drops only the benchmark's own database")
    void cleanupDropsOnlyTheBenchDatabase() {
        try (MongoClient client = MongoClients.create(MONGO.getReplicaSetUrl())) {
            client.getDatabase("jeopardy").getCollection("keep_me").insertOne(new Document("x", 1));
            BenchReport r = new MongoLatencyBench(config(Map.of("database", "drop_bench", "cleanup", "true", "duration", "2"))).run();
            assertThat(r.eventsStored()).as("counted before the database is dropped").isGreaterThan(0);
            assertThat(client.listDatabaseNames().into(new java.util.ArrayList<>())).doesNotContain("drop_bench").contains("jeopardy");
            assertThat(client.getDatabase("jeopardy").getCollection("keep_me").countDocuments()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("001/FR-010 the benchmark collections carry the production indexes from schema.json")
    void benchUsesProductionIndexes() {
        new MongoLatencyBench(config(Map.of("database", "idx_bench", "duration", "1"))).run();
        try (MongoClient client = MongoClients.create(MONGO.getReplicaSetUrl())) {
            var names = client.getDatabase("idx_bench").getCollection("journey_events").listIndexes()
                    .map(d -> d.getString("name")).into(new java.util.ArrayList<>());
            assertThat(names).contains("journeyKey_1_eventTime_1", "receivedAt_1");
        }
    }

    @Test
    @DisplayName("001/FR-012 stopping early still produces a report, marked INTERRUPTED with a non-zero exit")
    void earlyStopStillReports() throws Exception {
        MongoLatencyBench bench = new MongoLatencyBench(config(Map.of("database", "stop_bench", "duration", "60")));
        CompletableFuture<BenchReport> f = CompletableFuture.supplyAsync(bench::run);
        Thread.sleep(4000);
        bench.stopEarly();
        BenchReport r = f.get(60, TimeUnit.SECONDS);
        assertThat(r.verdict()).isEqualTo(BenchReport.INTERRUPTED);
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.consistencyPassed()).isTrue();
    }

    @Test
    @DisplayName("001/FR-017 a standalone server (no replica set) fails fast with a clear message")
    void standaloneServerFailsFast() {
        try (GenericContainer<?> standalone = new GenericContainer<>("mongo:6.0").withExposedPorts(27017)) {
            standalone.start();
            String uri = "mongodb://" + standalone.getHost() + ":" + standalone.getMappedPort(27017);
            BenchConfig c = BenchConfig.from(Map.of("duration", "1"), Map.of("MONGODB_URI", uri)::get);
            assertThatThrownBy(() -> new MongoLatencyBench(c).run())
                    .isInstanceOf(MongoLatencyBench.NotTransactionalException.class)
                    .hasMessageContaining("replica set");
        }
    }
}
