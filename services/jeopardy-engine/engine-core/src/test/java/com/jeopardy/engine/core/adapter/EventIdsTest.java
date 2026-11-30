package com.jeopardy.engine.core.adapter;

import com.jeopardy.engine.core.model.CanonicalEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EventIdsTest {

    private static CanonicalEvent ev(String id, String entityKey) {
        CanonicalEvent e = new CanonicalEvent();
        e.setEventId(id);
        e.setEntityKey(entityKey);
        return e;
    }

    private static List<String> ids(List<CanonicalEvent> events) {
        return events.stream().map(CanonicalEvent::getEventId).toList();
    }

    @Test
    @DisplayName("003/FR-011 one event keeps the payload's id; without one it gets the source position")
    void singleEvent() {
        List<CanonicalEvent> a = new ArrayList<>(List.of(ev("evt-1", "ORD-1")));
        EventIds.assign(a, "t", 3, 42);
        assertThat(ids(a)).containsExactly("evt-1");

        List<CanonicalEvent> b = new ArrayList<>(List.of(ev(null, "ORD-1")));
        EventIds.assign(b, "t", 3, 42);
        assertThat(ids(b)).containsExactly("t:3:42");
    }

    @Test
    @DisplayName("003/FR-011 a fan-out gets one distinct, deterministic id per entity, repeats numbered")
    void fanOut() {
        List<CanonicalEvent> events = new ArrayList<>(List.of(
                ev("evt-1", "ORD-1"), ev("evt-1", "ORD-1:L1"), ev("evt-1", "ORD-1:L2"), ev("evt-1", "ORD-1:L1")));
        EventIds.assign(events, "t", 0, 7);
        assertThat(ids(events)).containsExactly("evt-1|ORD-1", "evt-1|ORD-1:L1", "evt-1|ORD-1:L2", "evt-1|ORD-1:L1|2");

        List<CanonicalEvent> again = new ArrayList<>(List.of(
                ev("evt-1", "ORD-1"), ev("evt-1", "ORD-1:L1"), ev("evt-1", "ORD-1:L2"), ev("evt-1", "ORD-1:L1")));
        EventIds.assign(again, "t", 9, 999);
        assertThat(ids(again)).as("independent of where the record was read").isEqualTo(ids(events));
    }
}
