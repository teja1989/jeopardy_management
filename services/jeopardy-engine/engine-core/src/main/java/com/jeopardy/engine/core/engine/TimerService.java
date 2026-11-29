package com.jeopardy.engine.core.engine;

/**
 * Event-time timers for one journey entity, as the engine sees them (spec 002, FR-006).
 *
 * <p>The engine registers and deletes timers by event-time timestamp; it never sleeps or reads a clock to decide SLA
 * outcomes. {@link #currentProcessingTime()} is wall-clock time supplied by the caller and is used for exactly one
 * thing: deciding whether an alert is too stale to page (constitution IV).
 */
public interface TimerService {
    long currentProcessingTime();

    void registerEventTimeTimer(long timestampMs);

    void deleteEventTimeTimer(long timestampMs);
}
