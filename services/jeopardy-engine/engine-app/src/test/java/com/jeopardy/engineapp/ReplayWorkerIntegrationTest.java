package com.jeopardy.engineapp;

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
import com.jeopardy.engine.store.replay.ReplayApplier;
import com.jeopardy.engine.store.replay.ReplayJobStore;
import com.jeopardy.engineapp.replay.ReplayWorker;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Replay jobs as the engine runs them: dry-run, approval, apply, resume (spec 006, FR-001, FR-009, FR-010). */
class ReplayWorkerIntegrationTest {

    static final String WRONG = EngineFixtures.buildTestBundle(1, "Fraud", "1m", "2m", "3m", "3m", "10m", "12h");
    static final String FIXED = EngineFixtures.buildTestBundle(2, "Fraud", "30m", "45m", "1h", "3m", "10m", "12h");

    @Test
    @DisplayName("006/FR-010 a job is dry-run, approved by an admin and applied by the engine; an orphaned job resumes on another instance (006/FR-001, 006/FR-009)")
    void jobLifecycleAndResume() throws Exception {
        try (EngineStack.Ns ns = new EngineStack.Ns(1)) {
            new SchemaManager().apply(ns.db);
            long now = System.currentTimeMillis();
            long base = now - Duration.ofHours(6).toMillis();
            new ConfigStore(ns.db).publish(1, WRONG, "test", new Date(now - 3_600_000));
            var registry = new ConfigStore(ns.db).buildRegistry();
            FalloutStore fallouts = new FalloutStore(ns.db, () -> RoutingTable.empty("UNASSIGNED"));
            CaseStore cases = new CaseStore(ns.db);
            JourneyUnitOfWork uow = new JourneyUnitOfWork(ns.client, ns.db, new JourneyEngine(WRONG), () -> registry).withSideEffects(List.of(
                    (s, k, r, t) -> fallouts.apply(s, k, r.mutations(), t), (s, k, r, t) -> cases.apply(s, k, r.mutations(), t),
                    new EntityViewStore(ns.db)));
            for (String order : List.of("ORD-W1", "ORD-W2", "ORD-W3")) {
                uow.applyEvent(order, ev(order + ":ITM-1", "domain.order.events", "ORDER_SUBMITTED", base, order + "#0"), now);
                uow.applyEvent(order, ev(order + ":ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", base + 1_000, order + "#1"), now);
            }
            for (TimerStore.ClaimedTimer t : new TimerStore(ns.db).claimDue(base + 600_000, now, "w", 60_000, 100)) {
                uow.applyTimer(t, now);
            }
            for (String order : List.of("ORD-W1", "ORD-W2", "ORD-W3")) { // fraud took 10 minutes: false breach under 3 minutes
                uow.applyEvent(order, ev(order + ":ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", base + 600_000, order + "#2"), now);
            }
            new ConfigStore(ns.db).publish(2, FIXED, "test", new Date(now - 60_000));

            ReplayApplier applier = new ReplayApplier(ns.client, ns.db, () -> new ConfigStore(ns.db).buildRegistry(), fallouts, Duration.ofDays(90));
            ReplayWorker worker = new ReplayWorker(ns.db, applier, () -> now - 120_000, Clock.systemUTC(), "engine-1", 60_000,
                    Duration.ofMinutes(10).toMillis());
            ReplayJobStore jobs = new ReplayJobStore(ns.db);

            long versionBefore = ns.db.getCollection("journeys").find(new Document("_id", "ORD-W1")).first().getLong("version");
            String id = jobs.create(null, Map.of("orderType", "SALES_UPGRADE"), "reader@example.com", 10_000, new Date()).getString("_id");
            assertThat(worker.runOnce()).isTrue();
            Document job = jobs.get(id);
            assertThat(job.getString("status")).isEqualTo("READY");
            assertThat(job.get("dryRun", Document.class).getInteger("journeys")).isEqualTo(3);
            assertThat(job.get("dryRun", Document.class).getInteger("breachesClosed")).isEqualTo(3);
            assertThat(ns.db.getCollection("journeys").find(new Document("_id", "ORD-W1")).first().getLong("version"))
                    .as("dry-run changed nothing").isEqualTo(versionBefore);

            assertThat(jobs.requestApply(id, "admin@example.com", new Date())).isTrue();
            assertThat(jobs.requestApply(id, "admin@example.com", new Date())).as("only a READY job can be approved").isFalse();
            assertThat(worker.runOnce()).isTrue();
            job = jobs.get(id);
            assertThat(job.getString("status")).isEqualTo("APPLIED");
            assertThat(job.getString("requestedBy")).isEqualTo("reader@example.com");
            assertThat(job.getString("approvedBy")).isEqualTo("admin@example.com");
            assertThat(job.get("applied", Document.class).getInteger("breachesClosed")).isEqualTo(3);
            assertThat(ns.db.getCollection("outbox").countDocuments(new Document("type", "ANALYTICS_REPLACE"))).isEqualTo(3);

            // an instance dies mid-apply: its lease runs out, another instance resumes and skips what was done
            String id2 = jobs.create(List.of("ORD-W1", "ORD-W2"), null, "reader@example.com", 10_000, new Date()).getString("_id");
            worker.runOnce();
            jobs.requestApply(id2, "admin@example.com", new Date());
            Document claimed = jobs.claim("engine-dead", 1, new Date()); // claimed, then the instance disappears
            assertThat(claimed.getString("status")).isEqualTo("APPLYING");
            Thread.sleep(20);
            assertThat(new ReplayWorker(ns.db, applier, () -> now - 120_000, Clock.systemUTC(), "engine-2", 60_000,
                    Duration.ofMinutes(10).toMillis()).runOnce()).isTrue();
            assertThat(jobs.get(id2).getString("status")).as("a journey with nothing left to change is not re-applied").isEqualTo("APPLIED");
            assertThat(jobs.get(id).getInteger("bundleVersion")).as("the audit names the configuration replayed on").isEqualTo(2);
            assertThat(jobs.get(id).get("dryRun", Document.class).getInteger("unchanged")).isZero();
        }
    }

    @Test
    @DisplayName("006/FR-009 a configuration published between dry-run and approval is never applied silently: the apply fails and asks for a new dry-run")
    void configChangedAfterDryRunIsRefused() throws Exception {
        try (EngineStack.Ns ns = new EngineStack.Ns(1)) {
            new SchemaManager().apply(ns.db);
            long now = System.currentTimeMillis();
            long base = now - Duration.ofHours(6).toMillis();
            new ConfigStore(ns.db).publish(1, WRONG, "test", new Date(now - 3_600_000));
            var registry = new ConfigStore(ns.db).buildRegistry();
            FalloutStore fallouts = new FalloutStore(ns.db, () -> RoutingTable.empty("UNASSIGNED"));
            JourneyUnitOfWork uow = new JourneyUnitOfWork(ns.client, ns.db, new JourneyEngine(WRONG), () -> registry)
                    .withSideEffects(List.of(new EntityViewStore(ns.db)));
            uow.applyEvent("ORD-V1", ev("ORD-V1:ITM-1", "domain.order.events", "ORDER_SUBMITTED", base, "V1#0"), now);
            uow.applyEvent("ORD-V1", ev("ORD-V1:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", base + 1_000, "V1#1"), now);
            for (TimerStore.ClaimedTimer t : new TimerStore(ns.db).claimDue(base + 600_000, now, "w", 60_000, 100)) {
                uow.applyTimer(t, now);
            }
            new ConfigStore(ns.db).publish(2, FIXED, "test", new Date(now - 60_000));
            ReplayApplier applier = new ReplayApplier(ns.client, ns.db, () -> new ConfigStore(ns.db).buildRegistry(), fallouts, Duration.ofDays(90));
            ReplayWorker worker = new ReplayWorker(ns.db, applier, () -> now - 120_000, Clock.systemUTC(), "engine-1", 60_000,
                    Duration.ofMinutes(10).toMillis());
            ReplayJobStore jobs = new ReplayJobStore(ns.db);
            String id = jobs.create(List.of("ORD-V1"), null, "reader@example.com", 10_000, new Date()).getString("_id");
            worker.runOnce();
            assertThat(jobs.get(id).get("dryRun", Document.class).getInteger("changed")).isEqualTo(1);
            long versionBefore = ns.db.getCollection("journeys").find(new Document("_id", "ORD-V1")).first().getLong("version");

            new ConfigStore(ns.db).publish(3, EngineFixtures.buildTestBundle(3, "Fraud", "2h", "3h", "4h", "3m", "10m", "12h"),
                    "someone-else", new Date());
            jobs.requestApply(id, "admin@example.com", new Date());
            worker.runOnce();
            Document job = jobs.get(id);
            assertThat(job.getString("status")).isEqualTo("FAILED");
            assertThat(job.getString("error")).contains("v3 was published after this dry-run (v2)").contains("new dry-run");
            assertThat(ns.db.getCollection("journeys").find(new Document("_id", "ORD-V1")).first().getLong("version"))
                    .as("nothing applied").isEqualTo(versionBefore);
        }
    }

    static CanonicalEvent ev(String key, String topic, String type, long time, String id) {
        CanonicalEvent e = EngineFixtures.domainEvent(key, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", time);
        e.setEventId(id);
        return e;
    }
}
