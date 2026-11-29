package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineResult;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.EntityMutation;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.jeopardy.engine.store.StoresIntegrationTest.BUNDLE;
import static com.jeopardy.engine.store.StoresIntegrationTest.T0;
import static com.jeopardy.engine.store.StoresIntegrationTest.ev;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JourneyUnitOfWorkIntegrationTest extends MongoTestSupport {

    private final CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(BUNDLE);

    private JourneyUnitOfWork uow() {
        return new JourneyUnitOfWork(client, db, new JourneyEngine(BUNDLE), () -> registry);
    }

    /** The upgrade lifecycle from the engine scenarios, for one line item of a journey. */
    static List<CanonicalEvent> lifecycle(String journey, String item, long base) {
        String key = journey + ":" + item;
        String[][] steps = {
                {"domain.order.events", "ORDER_SUBMITTED", "0"},
                {"domain.fraud.events", "FRAUD_CHECK_STARTED", "1000"},
                {"domain.fraud.events", "FRAUD_CHECK_APPROVED", "16000"},
                {"domain.payment.events", "PAYMENT_AUTH_STARTED", "20000"},
                {"domain.payment.events", "PAYMENT_AUTH_CAPTURED", "32000"},
                {"domain.fulfillment.events", "WAREHOUSE_PICK_STARTED", "40000"},
                {"domain.fulfillment.events", "SHIPMENT_DELIVERED", "140000"},
                {"domain.provisioning.events", "ESIM_DOWNLOAD_STARTED", "150000"},
                {"domain.provisioning.events", "ESIM_ACTIVATED", "210000"},
                {"domain.billing.events", "BILLING_SYNC_STARTED", "220000"},
                {"domain.billing.events", "BILLING_SYNC_COMPLETED", "250000"},
                {"domain.order.events", "ORDER_COMPLETED", "260000"}};
        List<CanonicalEvent> out = new ArrayList<>();
        for (int i = 0; i < steps.length; i++) {
            out.add(ev(key, steps[i][0], steps[i][1], base + Long.parseLong(steps[i][2]), key + "#" + i));
        }
        return out;
    }

    @Test
    @DisplayName("002/SC-002 stored processing gives exactly the in-memory engine's mutations and final state (FR-029)")
    void storedProcessingMatchesInMemoryEngine() {
        List<CanonicalEvent> events = lifecycle("ORD-P", "ITM-1", 0);

        JourneyEngine reference = new JourneyEngine(BUNDLE);
        JourneySnapshot refSnap = new JourneySnapshot();
        List<EntityMutation> refMutations = new ArrayList<>();
        for (CanonicalEvent e : events) {
            refMutations.addAll(reference.onEvent(refSnap, e, T0).mutations());
        }

        JourneyUnitOfWork uow = uow();
        List<EntityMutation> stored = new ArrayList<>();
        for (CanonicalEvent e : events) {
            JourneyUnitOfWork.Outcome o = uow.applyEvent("ORD-P", e, T0);
            assertThat(o.status()).isEqualTo(JourneyUnitOfWork.Status.APPLIED);
            stored.addAll(o.result().mutations());
        }
        assertThat(StoreCodec.json(stored)).isEqualTo(StoreCodec.json(refMutations));
        JourneySnapshot loaded = new JourneyStore(db).load(null, "ORD-P", registry).entity("ORD-P:ITM-1");
        assertThat(StoreCodec.json(loaded.state())).isEqualTo(StoreCodec.json(refSnap.state()));
        assertThat(loaded.state().getEntityStatus()).isEqualTo("COMPLETED");

        Document journey = db.getCollection("journeys").find(new Document("_id", "ORD-P")).first();
        assertThat(journey.get("version", Number.class).longValue()).isEqualTo(events.size());
        assertThat(journey.getDate("closedAt")).isNotNull();
        assertThat(db.getCollection("journey_events").countDocuments()).isEqualTo(events.size());
        assertThat(db.getCollection("outbox").countDocuments()).isEqualTo(refMutations.size());
        assertThat(new EventLog(db).effects(events.get(2).getEventId()))
                .anyMatch(d -> "COMPLETED".equals(d.getString("milestoneStatus")));
    }

    @Test
    @DisplayName("002/FR-029 a redelivered event is a duplicate: nothing is written a second time")
    void redeliveryWritesNothing() {
        JourneyUnitOfWork uow = uow();
        List<CanonicalEvent> events = lifecycle("ORD-R", "ITM-1", 0);
        events.forEach(e -> uow.applyEvent("ORD-R", e, T0));
        long outbox = db.getCollection("outbox").countDocuments();
        Document before = db.getCollection("journeys").find(new Document("_id", "ORD-R")).first();

        for (CanonicalEvent e : events) {
            assertThat(uow.applyEvent("ORD-R", e, T0).status()).isEqualTo(JourneyUnitOfWork.Status.DUPLICATE);
        }
        Document after = db.getCollection("journeys").find(new Document("_id", "ORD-R")).first();
        assertThat(after.get("version")).isEqualTo(before.get("version"));
        assertThat(after.get("entities")).isEqualTo(before.get("entities"));
        assertThat(db.getCollection("outbox").countDocuments()).isEqualTo(outbox);
        assertThat(db.getCollection("journey_events").countDocuments()).isEqualTo(events.size());
    }

    @Test
    @DisplayName("002/FR-029 a failure before commit leaves no trace: no event, no journey, no timers, no outbox")
    void failureBeforeCommitIsAllOrNothing() {
        JourneyUnitOfWork uow = uow();
        uow.beforeCommit(s -> {
            throw new IllegalStateException("simulated crash before commit");
        });
        assertThatThrownBy(() -> uow.applyEvent("ORD-A", lifecycle("ORD-A", "ITM-1", 0).get(1), T0))
                .hasMessageContaining("simulated crash");
        for (String c : List.of("journeys", "journey_events", "sla_timers", "outbox")) {
            assertThat(db.getCollection(c).countDocuments()).as(c).isZero();
        }
    }

    @Test
    @DisplayName("002/FR-029 concurrent writers on one journey never lose an update (version check plus retry)")
    void concurrentWritersOnOneJourney() throws Exception {
        List<CanonicalEvent> itemA = lifecycle("ORD-C", "ITM-1", 0);
        List<CanonicalEvent> itemB = lifecycle("ORD-C", "ITM-2", 0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> runs = new ArrayList<>();
        for (List<CanonicalEvent> events : List.of(itemA, itemB)) {
            runs.add(pool.submit(() -> {
                JourneyUnitOfWork uow = uow();
                events.forEach(e -> uow.applyEvent("ORD-C", e, T0));
            }));
        }
        for (Future<?> f : runs) {
            f.get();
        }
        pool.shutdown();
        Document journey = db.getCollection("journeys").find(new Document("_id", "ORD-C")).first();
        assertThat(journey.get("version", Number.class).longValue()).isEqualTo(itemA.size() + itemB.size());
        var loaded = new JourneyStore(db).load(null, "ORD-C", registry);
        assertThat(loaded.entities()).containsOnlyKeys("ORD-C:ITM-1", "ORD-C:ITM-2");
        assertThat(loaded.entity("ORD-C:ITM-1").state().getEntityStatus()).isEqualTo("COMPLETED");
        assertThat(loaded.entity("ORD-C:ITM-2").state().getEntityStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("002/FR-024 a claimed SLA timer fires through the unit of work: breach recorded, timer marked fired, alert in the outbox")
    void claimedTimerFires() {
        JourneyUnitOfWork uow = uow();
        List<CanonicalEvent> events = lifecycle("ORD-B", "ITM-1", 0);
        uow.applyEvent("ORD-B", events.get(0), T0);
        uow.applyEvent("ORD-B", events.get(1), T0); // fraud check starts; never completes

        TimerStore timers = new TimerStore(db);
        long breachAt = T0 + 1_000 + 2 * 3_600_000L;
        List<TimerStore.ClaimedTimer> due = timers.claimDue(breachAt, breachAt, "worker-1", 60_000, 10);
        assertThat(due).extracting(TimerStore.ClaimedTimer::dueAtMs).contains(breachAt);

        List<EntityMutation> alerts = new ArrayList<>();
        for (TimerStore.ClaimedTimer t : due) {
            alerts.addAll(uow.applyTimer(t, breachAt + 1_000).result().mutations());
        }
        assertThat(alerts).anyMatch(m -> "BREACHED".equals(m.getMilestoneStatus()) && m.isHasJeopardyAlert());
        assertThat(db.getCollection("sla_timers").countDocuments(new Document("state", "FIRED"))).isEqualTo(due.size());
        assertThat(db.getCollection("sla_timers").countDocuments(new Document("state", "CLAIMED"))).isZero();
        assertThat(db.getCollection("outbox").find(new Document("payload.hasJeopardyAlert", true)).first()).isNotNull();

        // Firing the same claim again writes nothing.
        assertThat(uow.applyTimer(due.get(0), breachAt + 2_000).status()).isEqualTo(JourneyUnitOfWork.Status.DUPLICATE);
    }

    @Test
    @DisplayName("002/SC-003 50 journeys, every event delivered twice and interleaved: same result as one clean pass, no duplicates stored")
    void interleavedRedeliveryAcrossJourneys() {
        Map<String, List<CanonicalEvent>> perJourney = new LinkedHashMap<>();
        for (int j = 0; j < 50; j++) {
            perJourney.put("ORD-S" + j, lifecycle("ORD-S" + j, "ITM-1", j * 7L));
        }
        // Deliver journeys interleaved; each journey keeps its own order (re-keying guarantees that), and every event
        // is delivered a second time a little later, as Kafka redelivery after a rebalance would.
        List<String[]> deliveries = new ArrayList<>();
        Random rnd = new Random(7);
        Map<String, Integer> cursor = new LinkedHashMap<>();
        perJourney.keySet().forEach(k -> cursor.put(k, 0));
        List<String> active = new ArrayList<>(perJourney.keySet());
        while (!active.isEmpty()) {
            String j = active.get(rnd.nextInt(active.size()));
            int i = cursor.get(j);
            deliveries.add(new String[] {j, String.valueOf(i)});
            if (i > 0 && rnd.nextBoolean()) {
                deliveries.add(new String[] {j, String.valueOf(i - 1)}); // late duplicate of the previous event
            }
            if (i + 1 == perJourney.get(j).size()) {
                active.remove(j);
                deliveries.add(new String[] {j, String.valueOf(i)}); // duplicate of the last event
            }
            cursor.put(j, i + 1);
        }

        JourneyUnitOfWork uow = uow();
        int duplicates = 0;
        for (String[] d : deliveries) {
            CanonicalEvent e = perJourney.get(d[0]).get(Integer.parseInt(d[1]));
            if (uow.applyEvent(d[0], e, T0).status() == JourneyUnitOfWork.Status.DUPLICATE) {
                duplicates++;
            }
        }
        int unique = perJourney.values().stream().mapToInt(List::size).sum();
        assertThat(duplicates).isEqualTo(deliveries.size() - unique);
        assertThat(db.getCollection("journey_events").countDocuments()).isEqualTo(unique);

        JourneyStore store = new JourneyStore(db);
        for (Map.Entry<String, List<CanonicalEvent>> j : perJourney.entrySet()) {
            JourneyEngine reference = new JourneyEngine(BUNDLE);
            JourneySnapshot ref = new JourneySnapshot();
            for (CanonicalEvent e : j.getValue()) {
                EngineResult ignored = reference.onEvent(ref, e, T0);
            }
            JourneySnapshot stored = store.load(null, j.getKey(), registry).entity(j.getKey() + ":ITM-1");
            assertThat(StoreCodec.json(stored.state())).as(j.getKey()).isEqualTo(StoreCodec.json(ref.state()));
        }
    }
}
