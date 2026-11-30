package com.jeopardy.engine.store.replay;

import com.jeopardy.engine.core.engine.EngineResult;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.EntityMutation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rebuilds a journey from its stored canonical events (spec 006, FR-002): an empty state per entity, the events in
 * event-time order through the same {@link JourneyEngine} functions as live processing, and SLA timers fired in event
 * time (a timer due before the next event fires first; after the last event, timers due up to the watermark fire).
 * Pure: reads nothing and writes nothing.
 */
public final class JourneyReplayer {

    /** The rebuilt journey: snapshots per entity, every mutation in order, and the effects of each event. */
    public record Rebuilt(Map<String, JourneySnapshot> entities, List<EntityMutation> mutations,
                          Map<String, List<EntityMutation>> effectsByEventId) {
    }

    /** Safety stop for a timer that keeps re-registering itself at the same instant. */
    private static final int MAX_TIMER_FIRINGS = 100_000;

    private final JourneyEngine engine;

    /** @param engine built from the latest published bundle: fresh entities pin its active workflow versions */
    public JourneyReplayer(JourneyEngine engine) {
        this.engine = engine;
    }

    /**
     * @param events      the journey's stored events, already in event-time order
     * @param watermarkMs the engine's current global event-time watermark: timers due at or before it fire
     * @param nowMs       wall-clock now; alerts found by a replay are older than the stale threshold and never paged
     */
    public Rebuilt rebuild(List<CanonicalEvent> events, long watermarkMs, long nowMs) {
        Map<String, JourneySnapshot> entities = new LinkedHashMap<>();
        List<EntityMutation> mutations = new ArrayList<>();
        Map<String, List<EntityMutation>> effects = new LinkedHashMap<>();
        int[] firings = {0};
        for (CanonicalEvent e : events) {
            fireTimersUpTo(entities, e.getEventTimeMs(), nowMs, mutations, firings);
            JourneySnapshot snap = entities.computeIfAbsent(e.getEntityKey(), k -> new JourneySnapshot());
            EngineResult r = engine.onEvent(snap, e, nowMs);
            mutations.addAll(r.mutations());
            effects.put(e.getEventId(), r.mutations());
        }
        fireTimersUpTo(entities, watermarkMs, nowMs, mutations, firings);
        return new Rebuilt(entities, mutations, effects);
    }

    private void fireTimersUpTo(Map<String, JourneySnapshot> entities, long upToMs, long nowMs,
                                List<EntityMutation> out, int[] firings) {
        while (true) {
            String nextEntity = null;
            long nextDue = Long.MAX_VALUE;
            for (Map.Entry<String, JourneySnapshot> en : entities.entrySet()) {
                var view = en.getValue().timers().view();
                if (!view.isEmpty() && view.firstKey() < nextDue) {
                    nextDue = view.firstKey();
                    nextEntity = en.getKey();
                }
            }
            if (nextEntity == null || nextDue > upToMs) {
                return;
            }
            if (++firings[0] > MAX_TIMER_FIRINGS) {
                throw new IllegalStateException("replay stopped: more than " + MAX_TIMER_FIRINGS + " timer firings");
            }
            JourneySnapshot snap = entities.get(nextEntity);
            EngineResult r = engine.onTimer(snap, nextDue, nowMs);
            snap.timers().remove(nextDue); // consumed, as the live timer scheduler does
            out.addAll(r.mutations());
        }
    }
}
