package com.jeopardy.engine.core.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.EntityMutation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.jeopardy.engine.core.engine.EngineFixtures.buildTestBundle;
import static com.jeopardy.engine.core.engine.EngineFixtures.domainEvent;
import static org.assertj.core.api.Assertions.assertThat;

/** The engine's new plain-Java contract: timers as data, determinism, supplied clock, purity (spec 002). */
class JourneyEngineContractTest {

    private static final long T0 = 1_760_000_000_000L;
    private static final String KEY = "ORD-CONTRACT:ITM-1";
    private static final ObjectMapper JSON = new ObjectMapper()
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private static String bundle() {
        return buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");
    }

    private static CanonicalEvent event(String topic, String type, long offsetMs, String id) {
        CanonicalEvent e = domainEvent(KEY, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", T0 + offsetMs);
        e.setEventId(id);
        return e;
    }

    private static List<CanonicalEvent> lifecycle() {
        return List.of(
                event("domain.order.events", "ORDER_SUBMITTED", 0, "e1"),
                event("domain.fraud.events", "FRAUD_CHECK_STARTED", 1_000, "e2"),
                event("domain.fraud.events", "FRAUD_CHECK_APPROVED", 16_000, "e3"),
                event("domain.payment.events", "PAYMENT_AUTH_STARTED", 20_000, "e4"),
                event("domain.payment.events", "PAYMENT_AUTH_CAPTURED", 32_000, "e5"),
                event("domain.fulfillment.events", "WAREHOUSE_PICK_STARTED", 40_000, "e6"));
    }

    private static Map<Long, String> timersFor(JourneySnapshot snap, String stepId) {
        Map<Long, String> out = new java.util.TreeMap<>();
        snap.timers().view().forEach((ts, entries) -> {
            if (entries.contains(":" + stepId)) {
                out.put(ts, entries);
            }
        });
        return out;
    }

    @Test
    @DisplayName("002/FR-006 timers are data: a started milestone registers its SLA deadlines, completion removes them")
    void timersAreDataAndCompletionRemovesThem() {
        JourneyEngine engine = new JourneyEngine(bundle());
        JourneySnapshot snap = new JourneySnapshot();
        engine.onEvent(snap, event("domain.order.events", "ORDER_SUBMITTED", 0, "e1"), T0);

        EngineResult started = engine.onEvent(snap, event("domain.fraud.events", "FRAUD_CHECK_STARTED", 1_000, "e2"), T0);
        Map<Long, String> fraudTimers = timersFor(snap, "S2");
        assertThat(fraudTimers).isNotEmpty();
        assertThat(fraudTimers.values()).anyMatch(v -> v.contains("BREACH:S2"));
        assertThat(started.timersRegistered()).containsAll(fraudTimers.keySet());
        long breachAt = fraudTimers.entrySet().stream().filter(e -> e.getValue().contains("BREACH:S2"))
                .mapToLong(Map.Entry::getKey).findFirst().orElseThrow();
        assertThat(breachAt).isEqualTo(T0 + 1_000 + 2 * 3_600_000L);

        EngineResult completed = engine.onEvent(snap, event("domain.fraud.events", "FRAUD_CHECK_APPROVED", 16_000, "e3"), T0);
        assertThat(timersFor(snap, "S2")).as("no timer may outlive its completed milestone").isEmpty();
        assertThat(completed.timersDeleted()).containsAll(fraudTimers.keySet());
        assertThat(completed.stateChanged()).isTrue();
    }

    @Test
    @DisplayName("002/FR-003 same inputs, same outputs: two runs produce identical mutations, state and timers")
    void deterministic() throws Exception {
        assertThat(runToJson()).isEqualTo(runToJson());
    }

    private static String runToJson() throws Exception {
        JourneyEngine engine = new JourneyEngine(bundle());
        JourneySnapshot snap = new JourneySnapshot();
        List<EntityMutation> all = new ArrayList<>();
        for (CanonicalEvent e : lifecycle()) {
            all.addAll(engine.onEvent(snap, e, T0 + 60_000).mutations());
        }
        long next = snap.timers().view().firstKey();
        all.addAll(engine.onTimer(snap, next, next + 1_000).mutations());
        return JSON.writeValueAsString(Map.of("mutations", all, "state", snap.state(), "timers", snap.timers().view()));
    }

    @Test
    @DisplayName("002/FR-008 paging uses only the supplied wall-clock time: a fresh breach pages, a 3 h old one is recorded but not paged")
    void pagingDependsOnlyOnSuppliedClock() {
        long threshold = 30 * 60_000L;
        for (long lateness : new long[] {60_000L, 3 * 3_600_000L}) {
            JourneyEngine engine = new JourneyEngine(bundle(), new OnnxEtaPredictor(null),
                    JourneyEngine.DEFAULT_POST_FALLOUT_GRACE_MS, threshold);
            JourneySnapshot snap = new JourneySnapshot();
            engine.onEvent(snap, event("domain.order.events", "ORDER_SUBMITTED", 0, "e1"), T0);
            engine.onEvent(snap, event("domain.fraud.events", "FRAUD_CHECK_STARTED", 1_000, "e2"), T0);
            long breachAt = timersFor(snap, "S2").entrySet().stream()
                    .filter(e -> e.getValue().contains("BREACH:S2")).mapToLong(Map.Entry::getKey).findFirst().orElseThrow();

            EngineResult r = engine.onTimer(snap, breachAt, breachAt + lateness);
            EntityMutation alert = r.mutations().stream().filter(EntityMutation::isHasJeopardyAlert).findFirst().orElseThrow();
            assertThat(alert.getMilestoneStatus()).isEqualTo("BREACHED");
            assertThat(alert.isAlertPagingSuppressed()).as("lateness " + lateness).isEqualTo(lateness > threshold);
        }
    }

    @Test
    @DisplayName("002/FR-005 the engine returns cross-order signals and mutations instead of emitting to a framework")
    void resultsAreReturnedNotEmitted() {
        JourneyEngine engine = new JourneyEngine(bundle());
        JourneySnapshot snap = new JourneySnapshot();
        EngineResult r = engine.onEvent(snap, event("domain.order.events", "ORDER_SUBMITTED", 0, "e1"), T0);
        assertThat(r.mutations()).isNotEmpty();
        assertThat(r.mutations()).allMatch(m -> KEY.equals(m.getEntityKey()));
        assertThat(r.mutations()).allMatch(m -> m.getJourneyRole() != null, "journey role stamped on every mutation");
        assertThat(snap.state()).isNotNull();
        assertThat(snap.state().getEntityKey()).isEqualTo(KEY);
    }

    @Test
    @DisplayName("002/FR-001 engine-core has no framework, messaging or database dependency")
    void noFrameworkImports() throws Exception {
        List<String> forbidden = List.of("org.apache.flink", "org.springframework", "com.mongodb", "org.bson",
                "org.apache.kafka", "java.sql", "java.net.http", "jakarta.");
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                for (String bad : forbidden) {
                    assertThat(src).as(f + " imports " + bad).doesNotContain("import " + bad);
                }
            }
        }
    }

    @Test
    @DisplayName("002/FR-002 no clock reads or I/O on the engine's processing path")
    void noClockOrIoInEngine() throws Exception {
        for (String file : List.of("JourneyEngine.java", "CompiledBlueprintRegistry.java", "EntityState.java")) {
            String src = Files.readString(Path.of("src/main/java/com/jeopardy/engine/core/engine", file));
            for (String bad : List.of("System.currentTimeMillis", "System.nanoTime", "Instant.now", "LocalDateTime.now",
                    "new Random", "Files.", "Thread.sleep")) {
                assertThat(src).as(file + " uses " + bad).doesNotContain(bad);
            }
        }
        String predictor = Files.readString(Path.of("src/main/java/com/jeopardy/engine/core/engine/OnnxEtaPredictor.java"));
        assertThat(predictor).as("ETA scoring must not fall back to the wall clock").doesNotContain("System.currentTimeMillis");
    }
}
