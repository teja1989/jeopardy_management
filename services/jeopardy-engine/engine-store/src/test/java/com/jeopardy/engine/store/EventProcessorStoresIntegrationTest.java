package com.jeopardy.engine.store;

import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.engine.store.archive.ArchiveProgressStore.Gap;
import com.jeopardy.engine.store.archive.ArchiveProgressStore.GapSource;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.LaneStatsStore;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.engine.store.lanes.TopicLaneStore.Outcome;
import com.mongodb.MongoWriteException;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Spec 003 additions to the store layer, against MongoDB 6.0 with the schema and validators applied. */
class EventProcessorStoresIntegrationTest extends MongoTestSupport {

    static final long T0 = 1_760_000_000_000L;

    static Date at(long ms) {
        return new Date(T0 + ms);
    }

    // ---------------- process registry ----------------

    @Test
    @DisplayName("003/FR-013 a grandchild process resolves through its parent chain to the process that carried the business key")
    void registryWalk() {
        ProcessRegistryStore reg = new ProcessRegistryStore(db);
        reg.registerAll(List.of(
                new ProcessRegistryStore.Entry("p-root", null, "ORD-1", "ORD-1", "salesOrderBpmn", "ORD-1", "ORDER"),
                new ProcessRegistryStore.Entry("p-child", "p-root", null, null, "fulfilmentSubBpmn"),
                new ProcessRegistryStore.Entry("p-grand", "p-child", null, null, "labelSubBpmn")), at(0));

        var r = reg.resolve("p-grand", null, 6).orElseThrow();
        assertThat(r.entry().journeyKey()).isEqualTo("ORD-1");
        assertThat(r.entry().entityKey()).isEqualTo("ORD-1");
        assertThat(r.depth()).isEqualTo(2);

        assertThat(reg.resolve("p-unknown", "p-child", 6)).as("an unregistered process uses the parent id from its event")
                .map(x -> x.entry().journeyKey()).contains("ORD-1");
        assertThat(reg.resolve("p-grand", null, 1)).as("depth limit").isEmpty();
        assertThat(reg.resolve("p-unknown", null, 6)).isEmpty();
        assertThat(reg.resolve(null, null, 6)).isEmpty();
    }

    @Test
    @DisplayName("003/FR-013 a cycle in bad registry data ends the walk instead of looping")
    void registryCycle() {
        ProcessRegistryStore reg = new ProcessRegistryStore(db);
        reg.register(new ProcessRegistryStore.Entry("a", "b", null, null, null), at(0));
        reg.register(new ProcessRegistryStore.Entry("b", "a", null, null, null), at(0));
        assertThat(reg.resolve("a", null, 50)).isEmpty();
    }

    @Test
    @DisplayName("003/FR-013 batched registration merges entries and never erases a known journey or entity")
    void registerAllNeverErases() {
        ProcessRegistryStore reg = new ProcessRegistryStore(db);
        reg.registerAll(List.of(
                new ProcessRegistryStore.Entry("p", null, "ORD-2", "ORD-2", "salesOrderBpmn", "ORD-2", "ORDER"),
                new ProcessRegistryStore.Entry("p", "parent-x", null, null, null)), at(0));
        reg.registerAll(List.of(new ProcessRegistryStore.Entry("p", null, null, null, null)), at(1000));
        ProcessRegistryStore.Entry e = reg.find("p").orElseThrow();
        assertThat(e.journeyKey()).isEqualTo("ORD-2");
        assertThat(e.entityKey()).isEqualTo("ORD-2");
        assertThat(e.entityLevel()).isEqualTo("ORDER");
        assertThat(e.parentProcessInstanceId()).isEqualTo("parent-x");
    }

    // ---------------- dead letters ----------------

    static DeadLetterStore.DeadLetter correlation(String id, long retryForMs) {
        return new DeadLetterStore.DeadLetter(id, DeadLetterStore.Stage.CORRELATION, "parent process unknown",
                "flowable.activity.events", 1, 7, "labelSubBpmn", "evt-7", at(retryForMs), "flowable",
                "{\"eventId\":\"evt-7\"}", Map.of("processInstanceId", "p-grand"));
    }

    @Test
    @DisplayName("003/FR-014 correlation letters carry their event, are claimed once under a lease and follow the retry schedule until parked")
    void correlationLetterLifecycle() {
        DeadLetterStore dl = new DeadLetterStore(db);
        dl.parkAll(List.of(correlation("a", 30 * 60_000)), at(0));
        Document d = dl.find("a");
        assertThat(d.getString("payload")).contains("evt-7");
        assertThat(d.get("details", Document.class).getString("processInstanceId")).isEqualTo("p-grand");
        assertThat(d.getString("laneId")).isEqualTo("flowable");

        assertThat(dl.claimDue(DeadLetterStore.Stage.CORRELATION, T0 + 2_000, 60_000, 10)).hasSize(1);
        assertThat(dl.claimDue(DeadLetterStore.Stage.CORRELATION, T0 + 3_000, 60_000, 10)).as("leased").isEmpty();
        assertThat(dl.claimDue(DeadLetterStore.Stage.PARSE, T0 + 90_000, 60_000, 10)).as("other stage").isEmpty();

        dl.reschedule("a", at(5_000), "still unknown", at(2_500));
        assertThat(dl.find("a").getDate("nextRetryAt")).isEqualTo(at(5_000));
        assertThat(dl.claimDue(DeadLetterStore.Stage.CORRELATION, T0 + 5_000, 60_000, 10)).hasSize(1);

        dl.reschedule("a", at(31 * 60_000), "still unknown", at(6_000));
        assertThat(dl.find("a").getString("status")).as("next try past the window").isEqualTo("PARKED");
        assertThat(dl.find("a")).doesNotContainKey("nextRetryAt");
    }

    @Test
    @DisplayName("003/FR-014 a redelivered record does not revive a letter that was already resolved")
    void reparkKeepsResolved() {
        DeadLetterStore dl = new DeadLetterStore(db);
        dl.park(correlation("b", 30 * 60_000), at(0));
        assertThat(dl.resolve("b", at(1000))).isTrue();
        dl.parkAll(List.of(correlation("b", 30 * 60_000), correlation("c", 30 * 60_000)), at(2000));
        assertThat(dl.find("b").getString("status")).isEqualTo("RESOLVED");
        assertThat(dl.find("c").getString("status")).as("the rest of the batch is still written").isEqualTo("RETRYING");
    }

    @Test
    @DisplayName("003/FR-017 a parked letter without payload or retry stores no null fields the validator would reject")
    void parkedWithoutOptionalFields() {
        DeadLetterStore dl = new DeadLetterStore(db);
        dl.park(new DeadLetterStore.DeadLetter("t:0:1", DeadLetterStore.Stage.PARSE, "Malformed JSON", "t", 0, 1,
                null, null, null, "orders", null, Map.of("payloadBytes", 12, "sha256", "ab")), at(0));
        Document d = dl.find("t:0:1");
        assertThat(d.getString("status")).isEqualTo("PARKED");
        assertThat(d).doesNotContainKeys("payload", "nextRetryAt", "retryUntil", "eventId");
    }

    // ---------------- lanes ----------------

    static LaneDefinition lane(String id, String topic) {
        return LaneDefinition.fromMap(Map.of("laneId", id, "topic", topic));
    }

    @Test
    @DisplayName("003/FR-001 a lane from a file gets defaults; invalid lanes are rejected with every reason")
    void laneValidation() {
        LaneDefinition d = lane("orders", "domain.order.events");
        assertThat(d.problems()).isEmpty();
        assertThat(d.mode()).isEqualTo(LaneDefinition.Mode.LIVE);
        assertThat(d.consumers()).isEqualTo(4);
        assertThat(d.maxPollRecords()).isEqualTo(200);
        assertThat(d.maxFetchBytes()).isEqualTo(16 * 1024 * 1024);
        assertThat(d.startFrom()).isEqualTo("latest");

        Map<String, Object> bad = new HashMap<>(Map.of("laneId", "X!", "topic", "ok.topic", "mode", "FAST",
                "consumers", 99, "maxPollRecords", 0, "maxFetchBytes", 10, "startFrom", "middle",
                "correlationRetryMinutes", 0));
        assertThat(LaneDefinition.fromMap(bad).problems()).hasSize(7);

        Map<String, List<String>> fileProblems = TopicLaneStore.validate(List.of(
                lane("orders", "t1"), lane("orders", "t2"), lane("fulfil", "t1")));
        assertThat(fileProblems.get("orders")).anyMatch(p -> p.contains("more than once"));
        assertThat(fileProblems.get("fulfil")).anyMatch(p -> p.contains("already used by lane orders"));
    }

    @Test
    @DisplayName("003/FR-004 applying lanes creates, ignores unchanged, bumps the revision on change and records history")
    void laneApplyAndHistory() {
        TopicLaneStore store = new TopicLaneStore(db);
        assertThat(store.apply(lane("orders", "domain.order.events"), "ops", at(0)).outcome()).isEqualTo(Outcome.CREATED);
        assertThat(store.apply(lane("orders", "domain.order.events"), "ops", at(1)).outcome()).isEqualTo(Outcome.UNCHANGED);
        var changed = store.apply(lane("orders", "domain.order.events").withEnabled(false), "alice", at(2));
        assertThat(changed.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(changed.revision()).isEqualTo(2);

        var stored = store.find("orders").orElseThrow();
        assertThat(stored.revision()).isEqualTo(2);
        assertThat(stored.definition().enabled()).isFalse();
        assertThat(stored.updatedBy()).isEqualTo("alice");

        List<Document> history = store.history("orders");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).getString("changedBy")).isEqualTo("alice");
        assertThat(history.get(0).get("before", Document.class).getBoolean("enabled")).isTrue();
        assertThat(history.get(0).get("after", Document.class).getBoolean("enabled")).isFalse();
        assertThat(history.get(1).get("before")).isNull();
    }

    @Test
    @DisplayName("003/FR-001 a topic can belong to one lane only, and the database itself rejects malformed lanes")
    void laneTopicUniqueAndValidated() {
        TopicLaneStore store = new TopicLaneStore(db);
        store.apply(lane("orders", "domain.order.events"), "ops", at(0));
        var dup = store.apply(lane("orders-2", "domain.order.events"), "ops", at(1));
        assertThat(dup.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(dup.problems()).anyMatch(p -> p.contains("already used by lane orders"));
        var invalid = store.apply(LaneDefinition.fromMap(Map.of("laneId", "x", "topic", "t")), "ops", at(1));
        assertThat(invalid.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(store.list()).hasSize(1);

        assertThatThrownBy(() -> db.getCollection("topic_lanes").insertOne(new Document("_id", "raw").append("topic", "t")
                .append("enabled", true).append("mode", "FAST").append("consumers", 1).append("maxPollRecords", 1)
                .append("maxFetchBytes", 2_000_000).append("startFrom", "latest").append("revision", 1L)
                .append("updatedAt", at(0)))).isInstanceOf(MongoWriteException.class);
    }

    @Test
    @DisplayName("003/FR-006 lane stats sum across batches and keep only the last 20 unresolved samples")
    void laneStats() {
        LaneStatsStore stats = new LaneStatsStore(db);
        for (int i = 0; i < 25; i++) {
            stats.record("flowable", Map.of("records", 2L, "unresolved", 1L, "noise", 0L),
                    List.of(new Document("eventId", "e" + i)), at(i));
        }
        Document d = stats.get("flowable");
        assertThat(d.get("counters", Document.class).getLong("records")).isEqualTo(50L);
        assertThat(d.get("counters", Document.class)).doesNotContainKey("noise");
        List<?> samples = d.getList("unresolvedSamples", Document.class);
        assertThat(samples).hasSize(20);
        assertThat(((Document) samples.get(19)).getString("eventId")).isEqualTo("e24");
    }

    // ---------------- archive progress and gaps ----------------

    @Test
    @DisplayName("003/FR-022 contiguous writes leave no gap; a write that skips ahead records the hole as a gap")
    void gapsAreDerivedFromProgress() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        a.ensureStarted("t", 0, 100, at(0));
        assertThat(a.recordArchived("t", 0, 100, 149, at(1))).isEmpty();
        assertThat(a.recordArchived("t", 0, 150, 199, at(2))).isEmpty();
        Optional<Gap> gap = a.recordArchived("t", 0, 260, 299, at(3));
        assertThat(gap).isPresent();
        assertThat(gap.get().fromOffset()).isEqualTo(200);
        assertThat(gap.get().toOffset()).isEqualTo(259);
        assertThat(gap.get().source()).isEqualTo("AUTO");
        assertThat(a.progress()).singleElement().extracting(ArchiveProgressStore.Progress::archivedThrough).isEqualTo(299L);

        assertThat(a.recordArchived("t", 0, 200, 259, at(4))).as("a late write inside covered offsets changes nothing").isEmpty();
        assertThat(a.progress().get(0).archivedThrough()).isEqualTo(299L);
    }

    @Test
    @DisplayName("003/FR-022 batches that fail before the first successful write are still a gap")
    void failuresBeforeFirstWrite() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        a.ensureStarted("t", 1, 0, at(0));
        a.ensureStarted("t", 1, 500, at(1)); // a later assignment doesn't move the start
        Optional<Gap> gap = a.recordArchived("t", 1, 300, 399, at(2));
        assertThat(gap).map(Gap::fromOffset).contains(0L);
        assertThat(gap).map(Gap::toOffset).contains(299L);
    }

    @Test
    @DisplayName("003/FR-022 a quiet partition's trailing range becomes a gap only after the quiet period")
    void trailingGap() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        a.ensureStarted("t", 2, 0, at(0));
        a.recordArchived("t", 2, 0, 9, at(1_000));
        assertThat(a.promoteTrailing("t", 2, 50, at(500), at(2_000))).as("not quiet long enough").isEmpty();
        assertThat(a.promoteTrailing("t", 2, 10, at(5_000), at(6_000))).as("nothing committed past the archive").isEmpty();
        Optional<Gap> g = a.promoteTrailing("t", 2, 50, at(5_000), at(6_000));
        assertThat(g).map(Gap::fromOffset).contains(10L);
        assertThat(g).map(Gap::toOffset).contains(49L);
        assertThat(g).map(Gap::source).contains("TRAILING");
        assertThat(a.recordArchived("t", 2, 50, 60, at(7_000))).as("live writes continue from the trailing gap").isEmpty();
    }

    @Test
    @DisplayName("003/FR-023 gaps are claimed by one worker under a lease, taken over when it expires, and finished only by the owner")
    void gapClaims() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        Gap g = a.addGap("t", 0, 10, 20, GapSource.MANUAL, at(0));
        assertThat(a.addGap("t", 0, 10, 20, GapSource.MANUAL, at(1)).id()).as("idempotent").isEqualTo(g.id());
        assertThat(a.gaps(List.of("OPEN"))).hasSize(1);

        assertThat(a.claimGap("w1", at(1_000), 60_000)).map(Gap::owner).contains("w1");
        assertThat(a.claimGap("w2", at(2_000), 60_000)).as("leased").isEmpty();
        assertThat(a.claimGap("w2", at(62_000), 60_000)).as("lease expired").map(Gap::owner).contains("w2");
        assertThat(a.completeGap(g.id(), "w1", 11, 0, at(63_000))).as("old owner can't finish").isFalse();
        assertThat(a.completeGap(g.id(), "w2", 11, 0, at(63_000))).isTrue();
        assertThat(a.gaps(List.of("DONE"))).singleElement().extracting(Gap::attempts).isEqualTo(2);
        assertThat(a.openGapCount()).isZero();
    }

    @Test
    @DisplayName("003/FR-023 a gap whose records are all past retention is EXPIRED; a failed run hands the gap back")
    void expiredAndReleased() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        Gap g1 = a.addGap("t", 0, 0, 9, GapSource.AUTO, at(0));
        Gap g2 = a.addGap("t", 0, 50, 59, GapSource.AUTO, at(1));
        a.claimGap("w", at(10), 60_000);
        assertThat(a.completeGap(g1.id(), "w", 0, 10, at(20))).isTrue();
        assertThat(a.gaps(List.of("EXPIRED"))).extracting(Gap::id).containsExactly(g1.id());

        a.claimGap("w", at(30), 60_000);
        a.releaseGap(g2.id(), "w", "ClickHouse 503", at(40));
        List<Gap> open = new ArrayList<>(a.gaps(List.of("OPEN")));
        assertThat(open).singleElement().satisfies(x -> {
            assertThat(x.lastError()).isEqualTo("ClickHouse 503");
            assertThat(x.owner()).isNull();
        });
        assertThatThrownBy(() -> a.addGap("t", 0, 5, 4, GapSource.MANUAL, at(0))).isInstanceOf(IllegalArgumentException.class);
    }
}
