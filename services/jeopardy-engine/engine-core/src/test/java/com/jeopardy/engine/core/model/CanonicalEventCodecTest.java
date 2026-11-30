package com.jeopardy.engine.core.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CanonicalEventCodecTest {

    @Test
    @DisplayName("003/FR-015 the wire format drops the raw payload and nulls, and round-trips every field")
    void compactRoundTrip() {
        CanonicalEvent e = new CanonicalEvent();
        e.setEventId("evt-1|ORD-1:L1");
        e.setEntityKey("ORD-1:L1");
        e.setEntityLevel("ORDER_ITEM");
        e.setEventTimeMs(1_760_000_000_000L);
        e.setSourceTopic("domain.order.events");
        e.setDimensions(Map.of("priority_tier", "GOLD"));
        e.setRelatedLinks(List.of(new RelatedLink("ORD-1", "CHILD_OF", null)));
        e.setRawPayloadJson("{\"order\":{\"huge\":true}}");

        String json = CanonicalEventCodec.toJson(e);
        assertThat(json).doesNotContain("rawPayloadJson").doesNotContain("huge").doesNotContain("null");
        assertThat(e.getRawPayloadJson()).as("the event itself is not modified").isNotNull();

        CanonicalEvent back = CanonicalEventCodec.fromJson(json);
        assertThat(CanonicalEventCodec.toJson(back)).isEqualTo(json);
        assertThat(back.getDimensions()).containsEntry("priority_tier", "GOLD");
        assertThat(back.getRelatedLinks()).hasSize(1);
        assertThat(CanonicalEventCodec.fromJson(json.replace("{", "{\"futureField\":1,"))).as("tolerant reader").isNotNull();
    }
}
