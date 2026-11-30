package com.jeopardy.console.anomalies;

import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import com.jeopardy.engine.store.engine.ActivityStore;
import com.jeopardy.engine.store.lanes.FlowStatsStore;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MongoDBContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 005/FR-085..FR-087 on real MongoDB with the shipped workflows: the alarms that say tracking itself broke, which no
 * SLA or stuck rule can see. A renamed OMS task means its step never starts; an order waiting between two steps has
 * nothing running to breach.
 */
class TrackingBreakAlarmsIntegrationTest {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static MongoClient client;
    static MongoDatabase db;
    static final Instant NOW = Instant.parse("2026-11-30T10:20:00Z");

    @BeforeAll
    static void start() throws Exception {
        MONGO.start();
        client = MongoClients.create(MONGO.getReplicaSetUrl());
        db = client.getDatabase("tracking_it");
        new com.jeopardy.engine.store.SchemaManager().apply(db);
        Path repo = Path.of("").toAbsolutePath();
        while (!Files.isDirectory(repo.resolve("config/templates"))) {
            repo = repo.getParent();
        }
        new ConfigStore(db).publish(1, ConfigBundleBuilder.build(repo.resolve("config"), 1, "test").json(), "test", new Date());
    }

    @AfterAll
    static void stop() {
        client.close();
        MONGO.stop();
    }

    @BeforeEach
    void clean() {
        db.getCollection("flow_stats").deleteMany(new Document());
        db.getCollection("entity_views").deleteMany(new Document());
        db.getCollection("entity_activity").deleteMany(new Document());
    }

    private static AnomalyRule rule(String id) {
        return AnomalyRule.defaults().stream().filter(r -> r.ruleId().equals(id)).findFirst().orElseThrow();
    }

    private static AnomalyRule withThresholds(AnomalyRule r, Double warn, Double high) {
        return new AnomalyRule(r.ruleId(), r.kind(), r.name(), true, warn, high, r.params(), r.filter(), true, "test", null);
    }

    /** Counts per hour for the last 3 complete hours (window) and the same hours {@code days} days back. */
    private static void steps(FlowStatsStore flow, String key, long usual, long now, int days) {
        Instant end = FlowStatsStore.hourOf(NOW);
        for (int h = 1; h <= 3; h++) {
            Instant hour = end.minus(Duration.ofHours(h));
            flow.record(hour.plusSeconds(60), Map.of(key, now), null, 0, 0);
            for (int d = 1; d <= days; d++) {
                flow.record(hour.minus(Duration.ofDays(d)).plusSeconds(60), Map.of(key, usual), null, 0, 0);
            }
        }
    }

    @Test
    @DisplayName("005/FR-085 a step whose trigger stopped matching pages at HIGH; rare, removed and normal steps never fire; no verdict while learning (003/FR-051)")
    void silentStepTrigger() {
        AnomalyDetectors detectors = new AnomalyDetectors(db);
        FlowStatsStore flow = new FlowStatsStore(db);
        AnomalyRule r = rule("step-trigger-silent");
        steps(flow, "TMPL_PAYMENT_AUTH|COMPLETE", 50, 0, 2);
        AnomalyDetectors.Finding learning = detectors.evaluate(r, NOW);
        assertThat(learning.severity()).as("two days of history: still learning").isNull();
        assertThat(learning.detail()).contains("learning");

        db.getCollection("flow_stats").deleteMany(new Document());
        steps(flow, "TMPL_PAYMENT_AUTH|COMPLETE", 50, 0, 7);   // renamed at the source: gone
        steps(flow, "TMPL_FRAUD_CHECK|COMPLETE", 50, 48, 7);    // as usual
        steps(flow, "TMPL_FULFILLMENT_SHIP|START", 5, 0, 7);    // too rare to judge
        steps(flow, "TMPL_RETIRED_STEP|START", 50, 0, 7);       // no longer in any published workflow
        AnomalyDetectors.Finding f = detectors.evaluate(r, NOW);
        assertThat(f.severity()).isEqualTo("HIGH");
        assertThat(f.measure()).isEqualTo(100.0);
        assertThat(f.subjects()).extracting(AnomalyDetectors.Subject::key).containsExactly("TMPL_PAYMENT_AUTH|COMPLETE");
        assertThat(f.subjects().get(0).detail()).contains("(complete)").contains("0 in the last 3 h, usually 150");

        // a partial drop (84%) warns; a smaller one (70%) is quiet
        db.getCollection("flow_stats").deleteMany(new Document());
        steps(flow, "TMPL_PAYMENT_AUTH|COMPLETE", 50, 8, 7);
        assertThat(detectors.evaluate(r, NOW).severity()).isEqualTo("WARN");
        db.getCollection("flow_stats").deleteMany(new Document());
        steps(flow, "TMPL_PAYMENT_AUTH|COMPLETE", 50, 15, 7);
        assertThat(detectors.evaluate(r, NOW).severity()).isNull();
    }

    @Test
    @DisplayName("005/FR-086 a lane whose untracked share jumps warns; quiet lanes are not judged")
    void untrackedShareShift() {
        AnomalyDetectors detectors = new AnomalyDetectors(db);
        FlowStatsStore flow = new FlowStatsStore(db);
        Instant end = FlowStatsStore.hourOf(NOW);
        for (int h = 1; h <= 3; h++) {
            Instant hour = end.minus(Duration.ofHours(h)).plusSeconds(60);
            flow.record(hour, Map.of(), "flowable", 100, 500);   // 83% untracked now
            flow.record(hour, Map.of(), "quiet", 1, 9);
            for (int d = 1; d <= 7; d++) {
                flow.record(hour.minus(Duration.ofDays(d)), Map.of(), "flowable", 300, 300); // usually 50%
                flow.record(hour.minus(Duration.ofDays(d)), Map.of(), "quiet", 9, 1);
            }
        }
        AnomalyDetectors.Finding f = detectors.evaluate(rule("untracked-shift"), NOW);
        assertThat(f.severity()).isEqualTo("WARN");
        assertThat(f.measure()).isEqualTo(33.3);
        assertThat(f.subjects()).extracting(AnomalyDetectors.Subject::key).containsExactly("flowable");
        assertThat(f.subjects().get(0).detail()).contains("untracked 83%").contains("usually 50%");
        assertThat(AnomalyRule.isSystemKind(AnomalyRule.UNTRACKED_SHIFT)).isTrue();
        assertThat(AnomalyRule.isSystemKind(AnomalyRule.STEP_TRIGGER_SILENT)).isTrue();
    }

    private static Document view(String id, Date lastEvent, List<Document> milestones) {
        return new Document("_id", id).append("journeyKey", id).append("orderType", "SALES_UPGRADE").append("blueprintId", "bp")
                .append("status", "IN_PROGRESS").append("createdAt", lastEvent).append("updatedAt", lastEvent)
                .append("lastEventTime", lastEvent).append("milestones", milestones);
    }

    private static Document ms(String template, String name, String status, Date completedAt) {
        Document m = new Document("milestoneId", template).append("templateId", template).append("displayName", name).append("status", status);
        return completedAt == null ? m : m.append("completedAt", completedAt);
    }

    @Test
    @DisplayName("005/FR-087 orders waiting between steps with no event for hours are grouped by the step they finished; running, recent, busy, fallout and not-started orders are not")
    void stalledBetweenSteps() {
        Instant wm = Instant.parse("2026-11-30T10:00:00Z");
        db.getCollection("watermarks").replaceOne(new Document("_id", "global|journeys"),
                new Document("_id", "global|journeys").append("watermark", Date.from(wm)), new com.mongodb.client.model.ReplaceOptions().upsert(true));
        Date fiveHoursAgo = Date.from(wm.minus(Duration.ofHours(5)));
        Date oneHourAgo = Date.from(wm.minus(Duration.ofHours(1)));
        List<Document> between = List.of(ms("TMPL_PAYMENT_AUTH", "Payment", "COMPLETED", fiveHoursAgo), ms("TMPL_FULFILLMENT_SHIP", "Shipping", "PENDING", null));
        db.getCollection("entity_views").insertMany(List.of(
                view("STALL-1", fiveHoursAgo, between),
                view("STALL-2", fiveHoursAgo, between),
                view("RECENT", oneHourAgo, between),
                view("BUSY", fiveHoursAgo, between),
                view("RUNNING", fiveHoursAgo, List.of(ms("TMPL_PAYMENT_AUTH", "Payment", "COMPLETED", fiveHoursAgo),
                        ms("TMPL_FULFILLMENT_SHIP", "Shipping", "IN_PROGRESS", null))),
                view("FALLOUT", fiveHoursAgo, between).append("hasActiveFallout", true),
                view("NOT-STARTED", fiveHoursAgo, List.of(ms("TMPL_PAYMENT_AUTH", "Payment", "PENDING", null))),
                view("CLOSED", fiveHoursAgo, between).append("closedAt", fiveHoursAgo)));
        new ActivityStore(db).recordAll(List.of(new ActivityStore.Seen("BUSY", "BUSY", wm.minus(Duration.ofMinutes(30)).toEpochMilli())));

        AnomalyDetectors.Finding f = new AnomalyDetectors(db).evaluate(withThresholds(rule("stalled-between-steps"), 1d, 2d), NOW);
        assertThat(f.severity()).isEqualTo("HIGH");
        assertThat(f.total()).isEqualTo(2);
        assertThat(f.subjects().get(0).type()).isEqualTo("MILESTONE");
        assertThat(f.subjects().get(0).detail()).startsWith("After Payment: 2 waiting for the next step");
        assertThat(f.subjects()).filteredOn(s -> s.type().equals("ENTITY")).extracting(AnomalyDetectors.Subject::key)
                .containsExactlyInAnyOrder("STALL-1", "STALL-2");
        assertThat(AnomalyRule.isSystemKind(AnomalyRule.STALLED_BETWEEN_STEPS)).as("orders: users see it").isFalse();
    }
}
