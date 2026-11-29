package com.jeopardy.engine.core.engine;

/**
 * Everything the engine needs to know about one entity between inputs: its state (null before the first event) and
 * its active timers. The engine mutates the snapshot in place; the caller persists it (spec 004) or keeps it in
 * memory (tests, replay).
 */
public final class JourneySnapshot {

    private EntityState state;
    private final TimerTable timers;

    public JourneySnapshot() {
        this(null, new TimerTable());
    }

    public JourneySnapshot(EntityState state, TimerTable timers) {
        this.state = state;
        this.timers = timers != null ? timers : new TimerTable();
    }

    public EntityState state() {
        return state;
    }

    void setState(EntityState state) {
        this.state = state;
    }

    public TimerTable timers() {
        return timers;
    }
}
