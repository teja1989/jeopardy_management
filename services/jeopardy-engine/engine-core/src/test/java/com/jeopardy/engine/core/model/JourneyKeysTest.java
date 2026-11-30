package com.jeopardy.engine.core.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JourneyKeysTest {

    private static CanonicalEvent ev(String entityKey, String journeyId) {
        CanonicalEvent e = new CanonicalEvent();
        e.setEntityKey(entityKey);
        e.setJourneyId(journeyId);
        return e;
    }

    @Test
    @DisplayName("003/FR-012 an order and its items share the order's journey key")
    void orderAndItemsShareJourney() {
        assertThat(JourneyKeys.of(ev("ORD-1", null))).isEqualTo("ORD-1");
        assertThat(JourneyKeys.of(ev("ORD-1:L1", null))).isEqualTo("ORD-1");
        assertThat(JourneyKeys.of(ev("ORD-1:L1:SUB", null))).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("003/FR-012 a companion order keeps its own journey key on every topic, with or without a journey id")
    void companionIsStableAcrossTopics() {
        assertThat(JourneyKeys.of(ev("TI-9", "JRN-ORD-1"))).isEqualTo("TI-9");
        assertThat(JourneyKeys.of(ev("TI-9", null))).isEqualTo("TI-9");
    }

    @Test
    @DisplayName("003/FR-012 no entity key means no journey key yet (needs correlation)")
    void blankNeedsCorrelation() {
        assertThat(JourneyKeys.of(ev(null, "JRN-ORD-1"))).isNull();
        assertThat(JourneyKeys.of(ev("  ", null))).isNull();
        assertThat(JourneyKeys.of(null)).isNull();
    }
}
