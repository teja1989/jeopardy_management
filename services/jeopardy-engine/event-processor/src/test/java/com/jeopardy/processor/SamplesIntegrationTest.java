package com.jeopardy.processor;

import com.fasterxml.jackson.databind.JsonNode;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.lanes.LaneDefinition.Mode;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** SC-001: the synthetic samples through the real processor on real Kafka and MongoDB. */
class SamplesIntegrationTest {

    @Test
    @DisplayName("003/SC-001 every synthetic sample yields exactly its golden canonical events, keyed by journey (003/FR-010, 003/FR-011, 003/FR-012, 003/FR-013, 003/FR-015, 003/FR-016, 003/FR-017, 003/FR-033)")
    void samplesMatchGoldenFiles() throws Exception {
        List<JsonNode> samples = Stack.samples();
        try (Stack.Ns ns = new Stack.Ns()) {
            ns.publishBundle(1);
            // One partition per lane so the samples are processed in file order (the grandchild needs its parents).
            ns.lane("orders", "domain.order.events", Mode.LIVE, 1);
            ns.lane("flowable", "flowable.activity.events", Mode.LIVE, 1);
            ns.lane("fulfilment", "domain.fulfillment.events", Mode.LIVE, 1);
            ns.start();

            List<Map<String, String>> expected = new ArrayList<>();
            for (JsonNode s : samples) {
                ns.produce(s.get("topic").asText(), Stack.payloadOf(s));
                s.get("expected").forEach(e -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    e.fields().forEachRemaining(f -> m.put(f.getKey(), f.getValue().asText()));
                    m.remove("resolution");
                    expected.add(m);
                });
                if (!s.get("expected").isEmpty()) {
                    // wait for this sample before the next, so cross-topic order matches the file order
                    int want = expected.size();
                    Stack.await(Duration.ofSeconds(30), () -> ns.journeyEvents(want, Duration.ofSeconds(2)).size() >= want,
                            s.get("description").asText());
                }
            }

            List<ConsumerRecord<String, String>> published = ns.journeyEvents(expected.size(), Duration.ofSeconds(10));
            List<Map<String, String>> actual = new ArrayList<>();
            for (ConsumerRecord<String, String> r : published) {
                CanonicalEvent ev = CanonicalEventCodec.fromJson(r.value());
                Map<String, String> m = new LinkedHashMap<>();
                m.put("eventId", ev.getEventId());
                m.put("journeyKey", r.key());
                m.put("entityKey", ev.getEntityKey());
                m.put("entityLevel", ev.getEntityLevel());
                m.put("eventType", ev.getEventType());
                if (ev.getSemanticLevel() != null && !ev.getSemanticLevel().equals(ev.getEntityLevel())) {
                    m.put("semanticLevel", ev.getSemanticLevel());
                }
                actual.add(m);
                assertThat(r.value()).as("compact: no raw payload").doesNotContain("rawPayloadJson").doesNotContain("123-45-6789");
                assertThat(new String(r.headers().lastHeader("jeopardy.event.id").value(), StandardCharsets.UTF_8))
                        .isEqualTo(ev.getEventId());
                assertThat(r.headers().lastHeader("jeopardy.source.offset")).isNotNull();
            }
            assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
            assertThat(published).as("each exactly once on a clean run").hasSize(expected.size());

            // 003/FR-017: the malformed sample is parked with position, size and hash only.
            Document letter = ns.db.getCollection("dead_letters").find(new Document("stage", "PARSE")).first();
            assertThat(letter).isNotNull();
            assertThat(letter.getString("status")).isEqualTo("PARKED");
            assertThat(letter.get("details", Document.class).getString("sha256")).hasSize(64);
            assertThat(letter.toJson()).doesNotContain("leak@example.com");
        }
    }
}
