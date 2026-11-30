package com.jeopardy.engineapp.time;

import com.jeopardy.engine.store.engine.WatermarkStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.function.IntSupplier;

/**
 * Computes and stores the global watermark of the journey topic (spec 004, FR-011). Any instance may run it: the stored
 * value only moves forward.
 */
public final class WatermarkTracker {

    private static final Logger LOG = LoggerFactory.getLogger(WatermarkTracker.class);
    private static final long PARTITION_COUNT_TTL_MS = 60_000;

    private final WatermarkStore store;
    private final String topic;
    private final WatermarkStore.Rules rules;
    private final IntSupplier partitionCount;
    private final Clock clock;
    private volatile WatermarkStore.Global last;
    private int partitions = -1;
    private long partitionsReadAt;

    public WatermarkTracker(WatermarkStore store, String topic, WatermarkStore.Rules rules, IntSupplier partitionCount,
                            Clock clock) {
        this.store = store;
        this.topic = topic;
        this.rules = rules;
        this.partitionCount = partitionCount;
        this.clock = clock;
    }

    /** Recomputes, stores and returns the global watermark (epoch ms). */
    public synchronized long advance() {
        long now = clock.millis();
        if (partitions < 0 || now - partitionsReadAt > PARTITION_COUNT_TTL_MS) {
            int n = partitionCount.getAsInt();
            if (n > 0) {
                partitions = n;
                partitionsReadAt = now;
            }
        }
        long previous = store.global(topic).orElse(Long.MIN_VALUE);
        if (partitions <= 0) {
            last = new WatermarkStore.Global(previous, 0, 0, null, "journey topic not found");
            return previous;
        }
        WatermarkStore.Global g = WatermarkStore.compute(partitions, store.partitions(topic), now, rules, previous);
        long stored = g.watermarkMs() == Long.MIN_VALUE ? previous : store.saveGlobal(topic, g.watermarkMs(), now);
        WatermarkStore.Global before = last;
        last = new WatermarkStore.Global(stored, g.partitions(), g.idle(), g.holdingPartition(), g.reason());
        if (before == null || !before.reason().equals(g.reason())) {
            LOG.info("Watermark of {}: {}", topic, g.reason());
        }
        return stored;
    }

    /** The last computation (null before the first). */
    public WatermarkStore.Global last() {
        return last;
    }

    /** Wall clock minus watermark in ms; NaN before the first computation. */
    public double lagMs() {
        WatermarkStore.Global g = last;
        return g == null || g.watermarkMs() == Long.MIN_VALUE ? Double.NaN : clock.millis() - g.watermarkMs();
    }
}
