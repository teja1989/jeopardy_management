package com.jeopardy.engine.store.replay;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineFixtures;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.jeopardy.engine.store.SchemaManager;
import com.jeopardy.engine.store.TimerStore;
import com.jeopardy.engine.store.engine.CaseStore;
import com.jeopardy.engine.store.engine.EntityViewStore;
import com.jeopardy.engine.store.engine.FalloutStore;
import com.jeopardy.engine.store.engine.RoutingTable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MongoDBContainer;

import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Replay on real MongoDB: a wrong fraud SLA, corrected and replayed (spec 006, SC-001, SC-002). */
class ReplayIntegrationTest {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static final AtomicInteger SEQ = new AtomicInteger();

    static {
        MONGO.start();
    }

    // wrong: fraud breaches after 3 minutes; corrected: after 1 hour
    static final String WRONG = EngineFixtures.buildTestBundle(1, "Identity & Device Fraud Check", "1m", "2m", "3m", "3m", "10m", "12h");
    static final String FIXED = EngineFixtures.buildTestBundle(2, "Identity & Device Fraud Check", "30m", "45m", "1h", "3m", "10m", "12h");

    MongoClient client;
    MongoDatabase db;
    long base;
    long now;

    @BeforeEach
    void setUp() {
        client = MongoClients.create(MONGO.getReplicaSetUrl());
        db = client.getDatabase("replay_" + SEQ.incrementAndGet());
        new SchemaManager().apply(db);
        now = System.currentTimeMillis();
        base = now - Duration.ofDays(1).toMillis();
    }

    @AfterEach
    void tearDown() {
        client.close();
    }

    CanonicalEvent ev(String key, String topic, String type, long offsetMs, String id) {
        CanonicalEvent e = EngineFixtures.domainEvent(key, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", base + offsetMs);
        e.setEventId(id);
        return e;
    }

    JourneyUnitOfWork liveEngine(String bundle) {
        CompiledBlueprintRegistry registry = new ConfigStore(db).buildRegistry();
        FalloutStore fallouts = new FalloutStore(db, () -> RoutingTable.empty("UNASSIGNED"));
        CaseStore cases = new CaseStore(db);
        return new JourneyUnitOfWork(client, db, new JourneyEngine(bundle), () -> registry).withSideEffects(List.of(
                (s, k, r, t) -> fallouts.apply(s, k, r.mutations(), t), (s, k, r, t) -> cases.apply(s, k, r.mutations(), t),
                new EntityViewStore(db)));
    }

    /** Order A's fraud check takes 10 minutes, order B's 2 hours; timers fire as the live engine would. */
    void liveUnderTheWrongSla() {
        new ConfigStore(db).publish(1, WRONG, "test", new Date(now - 3_600_000));
        JourneyUnitOfWork uow = liveEngine(WRONG);
        for (String[] o : new String[][] {{"ORD-A", "600000"}, {"ORD-B", "7200000"}}) {
            String key = o[0] + ":ITM-1";
            uow.applyEvent(o[0], ev(key, "domain.order.events", "ORDER_SUBMITTED", 0, o[0] + "#0"), now);
            uow.applyEvent(o[0], ev(key, "domain.fraud.events", "FRAUD_CHECK_STARTED", 1_000, o[0] + "#1"), now);
        }
        // order C: fraud started 10 minutes ago and is still running (falsely BREACHED now, with an open case)
        long cStart = now - base - 600_000;
        uow.applyEvent("ORD-C", ev("ORD-C:ITM-1", "domain.order.events", "ORDER_SUBMITTED", cStart - 1_000, "ORD-C#0"), now);
        uow.applyEvent("ORD-C", ev("ORD-C:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", cStart, "ORD-C#1"), now);
        TimerStore timers = new TimerStore(db);
        long watermark = now - 120_000;
        for (TimerStore.ClaimedTimer t : timers.claimDue(watermark, now, "w", 60_000, 100)) {
            uow.applyTimer(t, now);
        }
        uow.applyEvent("ORD-A", ev("ORD-A:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", 600_000, "ORD-A#2"), now);
        uow.applyEvent("ORD-B", ev("ORD-B:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", 7_200_000, "ORD-B#2"), now);
        new ConfigStore(db).publish(2, FIXED, "test", new Date(now - 60_000)); // the SLA is corrected
    }

    ReplayApplier applier() {
        ConfigStore configs = new ConfigStore(db);
        return new ReplayApplier(client, db, configs::buildRegistry, new FalloutStore(db, () -> RoutingTable.empty("UNASSIGNED")),
                Duration.ofDays(90));
    }

    String s2(String entityKey) {
        Document v = db.getCollection("entity_views").find(new Document("_id", entityKey)).first();
        return v.getList("milestones", Document.class).stream().filter(m -> "S2".equals(m.getString("milestoneId")))
                .findFirst().orElseThrow().toJson();
    }

    @Test
    @DisplayName("006/SC-001 a wrong SLA corrected and replayed: exactly the false breach closes, the real one stays, nothing is sent (006/FR-002, 006/FR-003, 006/FR-004, 006/FR-005, 006/FR-006)")
    void correctedSlaReplayClosesExactlyTheFalseBreach() {
        liveUnderTheWrongSla();
        Document liveS2 = Document.parse(s2("ORD-A:ITM-1"));
        assertThat(liveS2.getDate("completedAt").after(liveS2.getDate("slaBreachAt"))).as("falsely breached live").isTrue();
        assertThat(db.getCollection("jeopardy_cases").countDocuments(new Document("journeyKey", "ORD-A"))).isPositive();
        long mutationsBefore = db.getCollection("outbox").countDocuments(new Document("type", "MUTATION"));
        long versionBefore = db.getCollection("journeys").find(new Document("_id", "ORD-A")).first().getLong("version");

        JourneyReplayer replayer = new JourneyReplayer(new JourneyEngine(FIXED));
        long watermark = now - 120_000;
        ReplayApplier applier = applier();
        Document dryA = applier.dryRun("ORD-A", replayer, watermark, now);
        Document dryB = applier.dryRun("ORD-B", replayer, watermark, now);
        assertThat(dryA.getInteger("breachesClosed")).isEqualTo(1);
        assertThat(dryA.getInteger("breachesAdded")).isZero();
        assertThat(dryB.getInteger("breachesClosed")).as("2 hours is a real breach of a 1-hour SLA").isZero();
        assertThat(db.getCollection("journeys").find(new Document("_id", "ORD-A")).first().getLong("version"))
                .as("a dry-run changes nothing").isEqualTo(versionBefore);

        Document applied = applier.apply("ORD-A", replayer, watermark, now);
        assertThat(applied.getInteger("breachesClosed")).isEqualTo(1);
        Document view = db.getCollection("entity_views").find(new Document("_id", "ORD-A:ITM-1")).first();
        assertThat(view.getInteger("blueprintVersion")).as("rebuilt on the latest published version").isEqualTo(2);
        Document s2 = view.getList("milestones", Document.class).stream().filter(m -> "S2".equals(m.getString("milestoneId"))).findFirst().orElseThrow();
        assertThat(s2.getString("status")).isEqualTo("COMPLETED");
        assertThat(s2.getDate("completedAt").before(s2.getDate("slaBreachAt"))).as("completed within the corrected SLA").isTrue();
        assertThat(db.getCollection("jeopardy_cases").countDocuments(new Document("journeyKey", "ORD-A").append("status", "OPEN"))).isZero();
        assertThat(db.getCollection("outbox").countDocuments(new Document("type", "MUTATION")))
                .as("a replay sends no notification").isEqualTo(mutationsBefore);
        assertThat(db.getCollection("outbox").countDocuments(new Document("type", "ANALYTICS_REPLACE").append("journeyKey", "ORD-A"))).isEqualTo(1);
        // the "why" effects now describe the rebuilt state
        assertThat(db.getCollection("journey_events").find(new Document("_id", "ORD-A#2")).first().toJson()).contains("COMPLETED");

        // order C: the still-running false breach is cleared and its open case closed as corrected
        assertThat(db.getCollection("jeopardy_cases").countDocuments(new Document("journeyKey", "ORD-C").append("status", "OPEN"))).isPositive();
        assertThat(applier.apply("ORD-C", replayer, watermark, now).getInteger("casesClosed")).isEqualTo(1);
        assertThat(db.getCollection("jeopardy_cases").find(new Document("journeyKey", "ORD-C")).first().getString("closeReason"))
                .isEqualTo("REPLAY_CORRECTED");
        assertThat(Document.parse(s2("ORD-C:ITM-1")).getString("status")).isEqualTo("IN_PROGRESS");

        Document appliedB = applier.apply("ORD-B", replayer, watermark, now);
        assertThat(appliedB.getInteger("breachesClosed")).isZero();
        assertThat(db.getCollection("entity_views").find(new Document("_id", "ORD-B:ITM-1")).first().toJson())
                .as("the real breach stays").contains("slaBreachAt");
    }

    @Test
    @DisplayName("006/SC-002 a live event that lands during an apply is applied once and included in the replayed journey")
    void liveEventDuringApplyIsKept() {
        liveUnderTheWrongSla();
        ReplayApplier applier = applier();
        AtomicBoolean once = new AtomicBoolean();
        JourneyUnitOfWork live = liveEngine(FIXED);
        applier.beforeSave(session -> {
            if (once.compareAndSet(false, true)) {
                // the live consumer applies the next event while the replay is about to save
                live.applyEvent("ORD-A", ev("ORD-A:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", 700_000, "ORD-A#3"), now);
            }
        });
        applier.apply("ORD-A", new JourneyReplayer(new JourneyEngine(FIXED)), now - 120_000, now);
        assertThat(db.getCollection("journey_events").countDocuments(new Document("_id", "ORD-A#3"))).isEqualTo(1);
        Document view = db.getCollection("entity_views").find(new Document("_id", "ORD-A:ITM-1")).first();
        assertThat(view.getList("milestones", Document.class).stream().filter(m -> "S3".equals(m.getString("milestoneId")))
                .findFirst().orElseThrow().getString("status")).as("payment started by the live event").isNotEqualTo("PENDING");
    }

    @Test
    @DisplayName("006/FR-008 a journey with incomplete history is refused, never rebuilt from part of its events")
    void incompleteHistoryIsRefused() {
        liveUnderTheWrongSla();
        db.getCollection("journey_events").deleteMany(new Document("_id", "ORD-A#0")); // as if expired
        db.getCollection("journey_events").deleteMany(new Document("_id", "ORD-A#1"));
        db.getCollection("journey_events").deleteMany(new Document("_id", "ORD-A#2"));
        Document r = applier().apply("ORD-A", new JourneyReplayer(new JourneyEngine(FIXED)), now - 120_000, now);
        assertThat(r.getString("refused")).isNotNull();
        assertThat(db.getCollection("outbox").countDocuments(new Document("type", "ANALYTICS_REPLACE"))).isZero();
    }
}
