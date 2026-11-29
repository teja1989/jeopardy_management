package com.jeopardy.engine.core.engine;

import java.util.Collections;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Active SLA timers of one entity: deadline (event time, ms) to a comma-separated list of {@code LEVEL:stepId}
 * entries. This is part of the entity's persisted state; the engine store projects it into {@code sla_timers}.
 */
public final class TimerTable {

    private final TreeMap<Long, String> entries;

    public TimerTable() {
        this(new TreeMap<>());
    }

    public TimerTable(java.util.Map<Long, String> initial) {
        this.entries = new TreeMap<>(initial);
    }

    public String get(Long ts) {
        return entries.get(ts);
    }

    public void put(Long ts, String value) {
        entries.put(ts, value);
    }

    public void remove(Long ts) {
        entries.remove(ts);
    }

    public boolean contains(Long ts) {
        return entries.containsKey(ts);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Read-only view, ordered by deadline. */
    public NavigableMap<Long, String> view() {
        return Collections.unmodifiableNavigableMap(entries);
    }

    public TimerTable copy() {
        return new TimerTable(entries);
    }
}
