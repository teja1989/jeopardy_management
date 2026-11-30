package com.jeopardy.engine.store.engine;

import com.jeopardy.engine.store.engine.WatermarkStore.Global;
import com.jeopardy.engine.store.engine.WatermarkStore.Partition;
import com.jeopardy.engine.store.engine.WatermarkStore.Rules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The global watermark rules of spec 004, FR-011, as a pure function. */
class WatermarkStoreTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000;
    private static final Rules RULES = new Rules(2 * MIN, 5 * MIN);

    private static Partition p(int n, Long maxEventTime, long lastRecordAgoMs, boolean caughtUp) {
        return new Partition(n, maxEventTime, NOW - lastRecordAgoMs, caughtUp, "owner", NOW);
    }

    private static Map<Integer, Partition> of(Partition... ps) {
        Map<Integer, Partition> m = new HashMap<>();
        for (Partition x : ps) {
            m.put(x.partition(), x);
        }
        return m;
    }

    @Test
    @DisplayName("004/FR-011 the slowest busy partition holds the watermark, minus the allowed lateness")
    void slowestPartitionHolds() {
        Global g = WatermarkStore.compute(3, of(p(0, NOW - 10 * MIN, 0, false), p(1, NOW - 60 * MIN, 0, false),
                p(2, NOW - 1 * MIN, 0, true)), NOW, RULES, Long.MIN_VALUE);
        assertThat(g.watermarkMs()).isEqualTo(NOW - 62 * MIN);
        assertThat(g.holdingPartition()).isEqualTo(1);
    }

    @Test
    @DisplayName("004/FR-011 a caught-up partition quiet for the idle timeout stops holding; all idle follows wall clock")
    void idlePartitionsAreExcluded() {
        Global oneIdle = WatermarkStore.compute(2, of(p(0, NOW - 3 * MIN, 0, false), p(1, NOW - 90 * MIN, 6 * MIN, true)),
                NOW, RULES, Long.MIN_VALUE);
        assertThat(oneIdle.watermarkMs()).isEqualTo(NOW - 5 * MIN);
        assertThat(oneIdle.idle()).isEqualTo(1);

        Global allIdle = WatermarkStore.compute(2, of(p(0, NOW - 30 * MIN, 6 * MIN, true), p(1, null, 9 * MIN, true)),
                NOW, RULES, Long.MIN_VALUE);
        assertThat(allIdle.watermarkMs()).isEqualTo(NOW - 2 * MIN);
    }

    @Test
    @DisplayName("004/FR-011 a quiet partition that still has lag is not idle: a stuck consumer holds the watermark")
    void quietButLaggingHolds() {
        Global g = WatermarkStore.compute(2, of(p(0, NOW - 3 * MIN, 0, false), p(1, NOW - 90 * MIN, 30 * MIN, false)),
                NOW, RULES, Long.MIN_VALUE);
        assertThat(g.watermarkMs()).isEqualTo(NOW - 92 * MIN);
    }

    @Test
    @DisplayName("004/FR-011 an unreported partition, or one with no event yet and not idle, keeps the previous watermark")
    void unknownPartitionsHold() {
        long previous = NOW - 50 * MIN;
        assertThat(WatermarkStore.compute(2, of(p(0, NOW, 0, true)), NOW, RULES, previous).watermarkMs()).isEqualTo(previous);
        assertThat(WatermarkStore.compute(2, of(p(0, NOW, 0, true), p(1, null, 0, true)), NOW, RULES, previous)
                .watermarkMs()).isEqualTo(previous);
    }

    @Test
    @DisplayName("004/FR-011 never ahead of wall clock minus lateness (future-dated events) and never backwards")
    void cappedAndMonotonic() {
        Global future = WatermarkStore.compute(1, of(p(0, NOW + 60 * MIN, 0, false)), NOW, RULES, Long.MIN_VALUE);
        assertThat(future.watermarkMs()).isEqualTo(NOW - 2 * MIN);

        long previous = NOW - 10 * MIN;
        Global behind = WatermarkStore.compute(1, of(p(0, NOW - 60 * MIN, 0, false)), NOW, RULES, previous);
        assertThat(behind.watermarkMs()).isEqualTo(previous);
    }
}
