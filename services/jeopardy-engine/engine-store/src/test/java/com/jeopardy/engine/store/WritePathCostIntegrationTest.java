package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.store.engine.CaseStore;
import com.jeopardy.engine.store.engine.EntityViewStore;
import com.jeopardy.engine.store.engine.FalloutStore;
import com.jeopardy.engine.store.engine.RoutingTable;
import com.mongodb.MongoClientSettings;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.jeopardy.engine.store.StoresIntegrationTest.BUNDLE;
import static com.jeopardy.engine.store.StoresIntegrationTest.T0;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 004/FR-051: what one event costs MongoDB on the journey path, counted from the driver's own command events, with
 * the side effects production runs (fallouts, cases, entity views). An order with three items goes through its whole
 * lifecycle; the test fails if the average number of commands per event grows past the budget.
 */
class WritePathCostIntegrationTest extends MongoTestSupport {

    /** Commands that are part of every transaction or of the driver, not of our writes. */
    private static final Set<String> IGNORED = Set.of("hello", "isMaster", "ismaster", "commitTransaction", "abortTransaction",
            "endSessions", "ping", "buildInfo");

    @Test
    @DisplayName("004/FR-051 an event costs at most 7.5 MongoDB commands on average (it was 9.9), with the same results")
    void commandsPerEvent() {
        Map<String, Integer> byCommand = new TreeMap<>();
        AtomicBoolean counting = new AtomicBoolean(false);
        CommandListener listener = new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent e) {
                if (counting.get() && !IGNORED.contains(e.getCommandName())) {
                    String coll = e.getCommand().get(e.getCommandName()) != null && e.getCommand().get(e.getCommandName()).isString()
                            ? e.getCommand().getString(e.getCommandName()).getValue() : "";
                    byCommand.merge(e.getCommandName() + " " + coll, 1, Integer::sum);
                }
            }
        };
        MongoClient counted = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(MONGO.getReplicaSetUrl())).addCommandListener(listener).build());
        try {
            MongoDatabase cdb = counted.getDatabase(db.getName());
            CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(BUNDLE);
            JourneyEngine engine = new JourneyEngine(BUNDLE);
            FalloutStore fallouts = new FalloutStore(cdb, () -> RoutingTable.empty("UNASSIGNED"));
            CaseStore cases = new CaseStore(cdb);
            JourneyUnitOfWork uow = new JourneyUnitOfWork(counted, cdb, engine, () -> registry).withSideEffects(List.of(
                    (s, jk, r, now) -> fallouts.apply(s, jk, r.mutations(), now),
                    (s, jk, r, now) -> cases.apply(s, jk, r.mutations(), now),
                    new EntityViewStore(cdb)));

            List<CanonicalEvent> events = new ArrayList<>();
            for (String item : List.of("ITM-1", "ITM-2", "ITM-3")) {
                events.addAll(JourneyUnitOfWorkIntegrationTest.lifecycle("ORD-COST", item, 0));
            }
            events.sort(Comparator.comparingLong(CanonicalEvent::getEventTimeMs));
            counting.set(true);
            for (CanonicalEvent e : events) {
                assertThat(uow.applyEvent("ORD-COST", e, T0).status()).isEqualTo(JourneyUnitOfWork.Status.APPLIED);
            }
            counting.set(false);

            int total = byCommand.values().stream().mapToInt(Integer::intValue).sum();
            double perEvent = (double) total / events.size();
            System.out.printf("write path: %d events, %d commands, %.1f per event: %s%n", events.size(), total, perEvent, byCommand);
            assertThat(perEvent).as("commands per event: " + byCommand).isLessThanOrEqualTo(7.5);

            // same results as before: every record done, the order completed on every record
            assertThat(db.getCollection("entity_views").distinct("orderHealth", new Document("journeyKey", "ORD-COST"), String.class))
                    .containsExactly("COMPLETED");
            assertThat(db.getCollection("sla_timers").countDocuments(new Document("journeyKey", "ORD-COST")
                    .append("state", "PENDING"))).as("no timer left pending after completion").isZero();
        } finally {
            counted.close();
        }
    }
}
