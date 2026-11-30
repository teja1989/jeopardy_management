package com.jeopardy.engine.core.adapter;

import com.jeopardy.engine.core.model.CanonicalEvent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic event ids for the events one source record produced (spec 003, FR-011).
 *
 * <ul>
 *   <li>Base: the payload's event id, otherwise the record's source position {@code topic:partition:offset}.</li>
 *   <li>One event: the base. Several: {@code base|entityKey}, and {@code |2}, {@code |3}... for repeats of an entity.</li>
 * </ul>
 * The same record always yields the same ids, so a redelivered batch is recognised downstream (the engine dedupes on
 * the id). Ids never depend on batch boundaries, processing order or time.
 */
public final class EventIds {

    private EventIds() {
    }

    public static String position(String topic, int partition, long offset) {
        return topic + ":" + partition + ":" + offset;
    }

    /** Assigns ids in place, in the adapter's emit order. */
    public static void assign(List<CanonicalEvent> events, String topic, int partition, long offset) {
        if (events == null || events.isEmpty()) {
            return;
        }
        String base = events.get(0).getEventId();
        if (base == null || base.isBlank()) {
            base = position(topic, partition, offset);
        }
        if (events.size() == 1) {
            events.get(0).setEventId(base);
            return;
        }
        Map<String, Integer> seen = new HashMap<>();
        for (CanonicalEvent ev : events) {
            String entity = ev.getEntityKey() == null || ev.getEntityKey().isBlank()
                    ? (ev.getProcessInstanceId() == null ? "-" : "pid=" + ev.getProcessInstanceId())
                    : ev.getEntityKey();
            int n = seen.merge(entity, 1, Integer::sum);
            ev.setEventId(base + "|" + entity + (n > 1 ? "|" + n : ""));
        }
    }
}
