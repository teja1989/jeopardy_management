package com.jeopardy.engine.store.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The shipped order adapter (config/adapters/order-domain.yaml) on the 5-item scenario's real order payloads. */
class ShippedOrderAdapterTest {

    static final Path REPO = Path.of("../../..");
    static final ObjectMapper JSON = new ObjectMapper();

    static List<String> keysFor(CompiledAdapterRegistry registry, String eventType) throws Exception {
        ObjectNode order = null;
        for (var e : JSON.readTree(REPO.resolve("samples/scenarios/sales-5-items-tradein.json").toFile()).get("events")) {
            if (e.get("payload").get("eventType").asText().equals("ORDER_SUBMITTED")) {
                order = (ObjectNode) e.get("payload").deepCopy();
            }
        }
        order.put("eventType", eventType).put("eventId", "x-" + eventType).put("eventTime", "2026-11-01T00:00:00Z");
        return registry.evaluate(new RawKafkaMessage("domain.order.events", order.toString(), 0L, 0, 1L))
                .getCanonicalEvents().stream().map(CanonicalEvent::getEntityKey).toList();
    }

    @Test
    @DisplayName("003/FR-044 the sales order's ORDER_COMPLETED reaches the order and its items but not its 60-day trade-ins; ORDER_CANCELLED still voids them")
    void orderCompletionDoesNotReachTradeIns() throws Exception {
        CompiledAdapterRegistry registry = CompiledAdapterRegistry.fromBundleJson(
                ConfigBundleBuilder.build(REPO.resolve("config"), 1, "test").json());
        assertThat(keysFor(registry, "ORDER_SUBMITTED")).hasSize(11).contains("TI-E2E-5001-1");
        List<String> completed = keysFor(registry, "ORDER_COMPLETED");
        assertThat(completed).hasSize(6).contains("ORD-E2E-5001", "ORD-E2E-5001:L5").noneMatch(k -> k.startsWith("TI-"));
        assertThat(keysFor(registry, "ORDER_CANCELLED")).hasSize(11).contains("TI-E2E-5001-5");
    }
}
