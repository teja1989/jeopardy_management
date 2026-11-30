package com.jeopardy.engineapp.time;

import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.jeopardy.engine.store.TimerStore;
import com.jeopardy.engineapp.consume.EngineHandle;
import com.jeopardy.engineapp.ops.EngineMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.List;

/**
 * Fires SLA timers that are due behind the global watermark (spec 004, FR-012). Claims are leased, so several
 * instances never fire the same timer; a timer whose journey fails is left for its lease to expire and tried again.
 */
public final class TimerScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(TimerScheduler.class);
    /** At most this many claim rounds per run, so one run can't starve the other scheduled tasks. */
    private static final int MAX_ROUNDS = 20;

    private final WatermarkTracker watermark;
    private final TimerStore timers;
    private final EngineHandle engine;
    private final EngineMetrics metrics;
    private final Clock clock;
    private final String owner;
    private final long leaseMs;
    private final int batchSize;

    public TimerScheduler(WatermarkTracker watermark, TimerStore timers, EngineHandle engine, EngineMetrics metrics,
                          Clock clock, String owner, long leaseMs, int batchSize) {
        this.watermark = watermark;
        this.timers = timers;
        this.engine = engine;
        this.metrics = metrics;
        this.clock = clock;
        this.owner = owner;
        this.leaseMs = leaseMs;
        this.batchSize = batchSize;
    }

    /** @return timers fired in this run */
    public int runOnce() {
        long wm = watermark.advance();
        if (wm == Long.MIN_VALUE || !engine.sync()) {
            return 0;
        }
        int fired = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            List<TimerStore.ClaimedTimer> due = timers.claimDue(wm, clock.millis(), owner, leaseMs, batchSize);
            for (TimerStore.ClaimedTimer t : due) {
                try {
                    JourneyUnitOfWork.Outcome o = engine.uow().applyTimer(t, clock.millis());
                    metrics.timers(o.status() == JourneyUnitOfWork.Status.APPLIED ? "fired" : "lost-claim", 1);
                    fired++;
                } catch (RuntimeException e) {
                    metrics.timers("failed", 1);
                    LOG.warn("Timer {} failed, retried after its lease: {}", t.id(), e.toString());
                }
            }
            if (due.size() < batchSize) {
                break;
            }
        }
        return fired;
    }
}
