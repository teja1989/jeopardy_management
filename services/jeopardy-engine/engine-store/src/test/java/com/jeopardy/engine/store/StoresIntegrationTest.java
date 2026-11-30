package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineFixtures;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.engine.TimerTable;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.store.JourneyStore.JourneyDocument;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoresIntegrationTest extends MongoTestSupport {

    static final long T0 = 1_760_000_000_000L;
    static final String BUNDLE = EngineFixtures.buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");

    static CanonicalEvent ev(String key, String topic, String type, long offset, String id) {
        CanonicalEvent e = EngineFixtures.domainEvent(key, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", T0 + offset);
        e.setEventId(id);
        return e;
    }

    // ---------------- journeys ----------------

    @Test
    @DisplayName("002/FR-022 a journey round-trips losslessly and is rehydrated with its exact pinned workflow version")
    void journeyRoundTrip() {
        CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(BUNDLE);
        JourneyEngine engine = new JourneyEngine(BUNDLE);
        JourneyDocument doc = JourneyDocument.empty("ORD-1");
        JourneySnapshot snap = doc.entity("ORD-1:ITM-1");
        engine.onEvent(snap, ev("ORD-1:ITM-1", "domain.order.events", "ORDER_SUBMITTED", 0, "a"), T0);
        engine.onEvent(snap, ev("ORD-1:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", 1000, "b"), T0);

        JourneyStore store = new JourneyStore(db);
        try (var s = client.startSession()) {
            assertThat(store.save(s, doc, new Date(T0))).isEqualTo(1);
        }
        JourneyDocument loaded = store.load(null, "ORD-1", registry);
        JourneySnapshot back = loaded.entity("ORD-1:ITM-1");
        assertThat(StoreCodec.json(back.state())).isEqualTo(StoreCodec.json(snap.state()));
        assertThat(back.timers().view()).isEqualTo(snap.timers().view());
        assertThat(back.state().getPinnedBlueprint()).isSameAs(
                registry.getExactBlueprintVersion(snap.state().getBlueprintId(), snap.state().getBlueprintVersion()));
        Document raw = db.getCollection("journeys").find(new Document("_id", "ORD-1")).first();
        assertThat(raw.toJson()).as("the workflow itself is not copied into the journey").doesNotContain("\"steps\"");
        assertThat(raw.getString("customerId")).isEqualTo("CUST-4421");
        assertThat(raw).doesNotContainKey("closedAt");
    }

    @Test
    @DisplayName("002/FR-022 saving from a stale read fails with a version conflict instead of overwriting")
    void staleSaveConflicts() {
        CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(BUNDLE);
        JourneyStore store = new JourneyStore(db);
        try (var s = client.startSession()) {
            store.save(s, JourneyDocument.empty("ORD-2"), new Date());
            JourneyDocument a = store.load(s, "ORD-2", registry);
            JourneyDocument b = store.load(s, "ORD-2", registry);
            store.save(s, a, new Date());
            assertThatThrownBy(() -> store.save(s, b, new Date())).isInstanceOf(JourneyStore.VersionConflictException.class);
            assertThatThrownBy(() -> store.save(s, JourneyDocument.empty("ORD-2"), new Date()))
                    .isInstanceOf(JourneyStore.VersionConflictException.class);
        }
    }

    @Test
    @DisplayName("002/FR-022 a journey pinned to an unknown workflow version fails loudly, never silently switching versions")
    void unknownWorkflowVersionFails() {
        JourneyEngine engine = new JourneyEngine(BUNDLE);
        JourneyDocument doc = JourneyDocument.empty("ORD-3");
        engine.onEvent(doc.entity("ORD-3:ITM-1"), ev("ORD-3:ITM-1", "domain.order.events", "ORDER_SUBMITTED", 0, "c"), T0);
        JourneyStore store = new JourneyStore(db);
        try (var s = client.startSession()) {
            store.save(s, doc, new Date());
        }
        CompiledBlueprintRegistry onlyV2 = CompiledBlueprintRegistry.parse(
                EngineFixtures.buildTestBundle(2, "v2", "3m", "10m", "2h", "3m", "10m", "12h"));
        assertThatThrownBy(() -> store.load(null, "ORD-3", onlyV2))
                .isInstanceOf(JourneyStore.UnknownWorkflowVersionException.class).hasMessageContaining("v1");
    }

    // ---------------- event log ----------------

    @Test
    @DisplayName("002/FR-023 the event log deduplicates by event id and returns a journey's events in event-time order")
    void eventLogDedupesAndOrders() {
        EventLog log = new EventLog(db);
        try (var s = client.startSession()) {
            assertThat(log.append(s, "ORD-4", ev("ORD-4:I", "t", "LATE", 5000, "e-late"), List.of(), new Date())).isTrue();
            assertThat(log.append(s, "ORD-4", ev("ORD-4:I", "t", "EARLY", 1000, "e-early"), List.of(), new Date())).isTrue();
            assertThat(log.append(s, "ORD-4", ev("ORD-4:I", "t", "LATE", 5000, "e-late"), List.of(), new Date())).isFalse();
        }
        assertThat(log.forJourney("ORD-4")).extracting(CanonicalEvent::getEventId).containsExactly("e-early", "e-late");
        assertThat(log.forJourney("ORD-4").get(0).getEntityKey()).isEqualTo("ORD-4:I");
        assertThat(db.getCollection("journey_events").countDocuments()).isEqualTo(2);
    }

    // ---------------- timers ----------------

    @Test
    @DisplayName("002/FR-024 timers mirror the entity's timer table: new ones added, removed ones deleted")
    void timerSync() {
        TimerStore timers = new TimerStore(db);
        TimerTable table = new TimerTable();
        table.put(T0 + 100, "WARN:S2");
        table.put(T0 + 200, "BREACH:S2");
        try (var s = client.startSession()) {
            timers.sync(s, "ORD-5", "ORD-5:I", table);
            table.remove(T0 + 100);
            table.put(T0 + 300, "BREACH:S3");
            timers.sync(s, "ORD-5", "ORD-5:I", table);
        }
        List<Long> due = new ArrayList<>();
        db.getCollection("sla_timers").find().forEach(d -> due.add(d.getDate("dueAt").getTime()));
        assertThat(due).containsExactlyInAnyOrder(T0 + 200, T0 + 300);
    }

    @Test
    @DisplayName("002/FR-024 only timers behind the watermark are claimed, each by exactly one of 8 concurrent workers")
    void timersClaimedOnceBehindWatermark() throws Exception {
        TimerStore timers = new TimerStore(db);
        try (var s = client.startSession()) {
            for (int j = 0; j < 40; j++) {
                TimerTable t = new TimerTable();
                for (int k = 0; k < 5; k++) {
                    t.put(T0 + (j * 5L + k) * 1000, "BREACH:S" + k);
                }
                timers.sync(s, "ORD-T" + j, "ORD-T" + j + ":I", t);
            }
        }
        long watermark = T0 + 149_000; // 150 of the 200 timers are due
        Set<String> claimed = ConcurrentHashMap.newKeySet();
        List<String> doubles = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int w = 0; w < 8; w++) {
            String owner = "w" + w;
            pool.submit(() -> {
                List<TimerStore.ClaimedTimer> batch;
                while (!(batch = timers.claimDue(watermark, T0, owner, 60_000, 7)).isEmpty()) {
                    for (TimerStore.ClaimedTimer c : batch) {
                        if (!claimed.add(c.id())) {
                            doubles.add(c.id());
                        }
                        assertThat(c.dueAtMs()).isLessThanOrEqualTo(watermark);
                    }
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        assertThat(doubles).isEmpty();
        assertThat(claimed).hasSize(150);
    }

    @Test
    @DisplayName("002/FR-024 an expired claim is taken over, and the old owner can no longer mark it fired")
    void expiredClaimIsReclaimed() {
        TimerStore timers = new TimerStore(db);
        TimerTable t = new TimerTable();
        t.put(T0, "BREACH:S2");
        try (var s = client.startSession()) {
            timers.sync(s, "ORD-6", "ORD-6:I", t);
        }
        TimerStore.ClaimedTimer first = timers.claimDue(T0, T0, "crashed", 1_000, 10).get(0);
        assertThat(timers.claimDue(T0, T0 + 500, "other", 1_000, 10)).isEmpty();
        TimerStore.ClaimedTimer second = timers.claimDue(T0, T0 + 5_000, "other", 1_000, 10).get(0);
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(timers.markFired(null, first, new Date())).isFalse();
        assertThat(timers.markFired(null, second, new Date())).isTrue();
    }

    // ---------------- outbox ----------------

    @Test
    @DisplayName("002/FR-025 outbox messages are claimed by exactly one of several concurrent relays and sent once")
    void outboxClaimedOnce() throws Exception {
        OutboxStore outbox = new OutboxStore(db);
        try (var s = client.startSession()) {
            for (int i = 0; i < 120; i++) {
                outbox.add(s, OutboxStore.TYPE_MUTATION, "ORD-" + (i % 7), new Document("n", i), new Date(T0 + i));
            }
        }
        Set<Integer> seen = ConcurrentHashMap.newKeySet();
        List<Integer> doubles = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        for (int w = 0; w < 6; w++) {
            String owner = "relay" + w;
            pool.submit(() -> {
                List<OutboxStore.Message> batch;
                while (!(batch = outbox.claim(T0, owner, 60_000, 10)).isEmpty()) {
                    for (OutboxStore.Message m : batch) {
                        if (!seen.add(m.payload().getInteger("n"))) {
                            doubles.add(m.payload().getInteger("n"));
                        }
                        assertThat(outbox.markSent(m, new Date())).isTrue();
                    }
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        assertThat(doubles).isEmpty();
        assertThat(seen).hasSize(120);
        assertThat(db.getCollection("outbox").countDocuments(new Document("state", "SENT"))).isEqualTo(120);
    }

    // ---------------- dead letters ----------------

    @Test
    @DisplayName("002/FR-026 dead letters: re-parking is idempotent, retries come due, expired retries are parked, and only resolved ones can expire")
    void deadLetters() {
        DeadLetterStore dl = new DeadLetterStore(db);
        Date now = new Date(T0);
        String id = DeadLetterStore.DeadLetter.idOf("flowable.activity.events", 3, 42);
        DeadLetterStore.DeadLetter letter = new DeadLetterStore.DeadLetter(id, DeadLetterStore.Stage.CORRELATION,
                "parent process unknown", "flowable.activity.events", 3, 42, "warehouseLabelSubBpmn", null,
                new Date(T0 + 30 * 60_000));
        dl.park(letter, now);
        dl.park(letter, new Date(T0 + 1000));
        assertThat(db.getCollection("dead_letters").countDocuments()).isEqualTo(1);
        assertThat(dl.find(id).getDate("createdAt")).isEqualTo(now);
        assertThat(dl.find(id).getString("status")).isEqualTo("RETRYING");

        assertThat(dl.claimDueRetries(T0 + 2000, 60_000, 10)).hasSize(1);
        assertThat(dl.claimDueRetries(T0 + 3000, 60_000, 10)).as("backed off").isEmpty();

        assertThat(dl.parkExpired(T0 + 31 * 60_000)).isEqualTo(1);
        assertThat(dl.find(id).getString("status")).isEqualTo("PARKED");
        assertThat(dl.find(id)).doesNotContainKey("resolvedAt");

        assertThat(dl.resolve(id, new Date(T0 + 40 * 60_000))).isTrue();
        assertThat(dl.find(id).getString("status")).isEqualTo("RESOLVED");
        assertThat(dl.find(id).getDate("resolvedAt")).isNotNull();
    }

    // ---------------- registry and config ----------------

    @Test
    @DisplayName("002/FR-027 process registry: register, find, list children; a known journey key is never erased")
    void processRegistry() {
        ProcessRegistryStore reg = new ProcessRegistryStore(db);
        reg.register(new ProcessRegistryStore.Entry("p-root", null, "ORD-9", "ORD-9", "salesOrderBpmn"), new Date());
        reg.register(new ProcessRegistryStore.Entry("p-child", "p-root", null, null, "warehouseLabelSubBpmn"), new Date());
        reg.register(new ProcessRegistryStore.Entry("p-root", null, null, null, null), new Date());
        assertThat(reg.find("p-root").orElseThrow().journeyKey()).isEqualTo("ORD-9");
        assertThat(reg.children("p-root")).extracting(ProcessRegistryStore.Entry::processInstanceId).containsExactly("p-child");
        assertThat(reg.find("missing")).isEmpty();
    }

    @Test
    @DisplayName("002/FR-028 the registry built from all publications keeps every workflow version; latest is the newest")
    void configRegistryKeepsEveryVersion() {
        ConfigStore config = new ConfigStore(db);
        config.publish(1, BUNDLE, "admin", new Date(T0));
        config.publish(2, EngineFixtures.buildTestBundle(2, "v2 Enhanced", "3m", "10m", "2h", "3m", "10m", "12h"), "admin", new Date(T0 + 1));
        CompiledBlueprintRegistry r = config.buildRegistry();
        assertThat(r.getExactBlueprintVersion("bp-sales-iphone-upgrade", 1)).isNotNull();
        assertThat(r.getExactBlueprintVersion("bp-sales-iphone-upgrade", 2)).isNotNull();
        assertThat(r.getExactBlueprintVersion("bp-sales-iphone-upgrade", 3)).isNull();
        assertThat(config.latest().orElseThrow().bundleVersion()).isEqualTo(2);
        assertThat(r.getBundleVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("004/FR-052 the registry is kept and extended with new publications only; rebuilt when one disappears")
    void configRegistryIsIncremental() {
        ConfigStore config = new ConfigStore(db);
        config.publish(1, BUNDLE, "admin", new Date(T0));
        CompiledBlueprintRegistry r1 = config.buildRegistry();
        assertThat(config.buildRegistry()).as("nothing new: the same registry, not re-read").isSameAs(r1);
        config.publish(2, EngineFixtures.buildTestBundle(2, "v2 Enhanced", "3m", "10m", "2h", "3m", "10m", "12h"), "admin", new Date(T0 + 1));
        CompiledBlueprintRegistry r2 = config.buildRegistry();
        assertThat(r2).isNotSameAs(r1);
        assertThat(r2.getExactBlueprintVersion("bp-sales-iphone-upgrade", 1)).isNotNull();
        assertThat(r2.getExactBlueprintVersion("bp-sales-iphone-upgrade", 2)).isNotNull();
        assertThat(config.after(config.after(null).get(0).id())).extracting(st -> st.publication().bundleVersion()).containsExactly(2);
        assertThat(config.count()).isEqualTo(2);

        db.getCollection(ConfigStore.COLLECTION).deleteOne(new org.bson.Document("bundleVersion", 2));
        CompiledBlueprintRegistry r3 = config.buildRegistry();
        assertThat(r3.getExactBlueprintVersion("bp-sales-iphone-upgrade", 2)).as("rebuilt without the removed one").isNull();
        assertThat(r3.getExactBlueprintVersion("bp-sales-iphone-upgrade", 1)).isNotNull();
    }
}
