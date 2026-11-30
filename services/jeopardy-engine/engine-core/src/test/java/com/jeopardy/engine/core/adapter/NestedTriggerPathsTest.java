package com.jeopardy.engine.core.adapter;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.TriggerSpec;
import com.jeopardy.engine.core.engine.TriggerPaths;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milestone triggers on nested JSON work across the processor/engine split: the processor resolves the workflows'
 * nested paths from the source event, and the engine, which never receives the payload, matches on those values.
 */
class NestedTriggerPathsTest {

    static final String BUNDLE = """
            {"bundleVersion": 7,
             "adapters": [{"adapterId": "orders", "sourceTopic": "domain.order.events", "definition": {
                "adapterId": "orders", "sourceTopic": "domain.order.events", "domain": "ORDER",
                "redactPaths": ["$.order.payment.cardNumber"],
                "commonFields": {"eventIdPath": "$.eventId", "eventTimePath": "$.eventTime", "eventTypePath": "$.eventType"},
                "emitRules": [
                  {"ruleId": "order", "entityLevel": "ORDER", "entityKeyTemplate": "{$.order.orderId}",
                   "orderTypePath": "$.order.orderType", "itemTypeLiteral": "ROOT_ORDER"},
                  {"ruleId": "items", "forEach": "$.order.lineItems[*]", "entityLevel": "ORDER_ITEM",
                   "entityKeyTemplate": "{$.order.orderId}:{$.item.lineItemId}", "orderTypePath": "$.order.orderType",
                   "itemTypePath": "$.item.itemType", "statusPath": "$.item.status"}]}}],
             "templates": [{"templateId": "TMPL_X", "definition": {"triggers": {
                "start":   {"predicate": {"path": "$.eventType", "op": "EQ", "value": "ORDER_UPDATED"}},
                "shipped": {"predicate": {"path": "@.shipment.carrierStatus", "op": "EQ", "value": "DELIVERED"}},
                "alias":   {"predicate": {"path": "$.item.shipment.carrierStatus", "op": "EQ", "value": "DELIVERED"}},
                "declined":{"predicate": {"path": "$.order.payment.authStatus", "op": "EQ", "value": "DECLINED"}},
                "card":    {"predicate": {"path": "$.order.payment.cardNumber", "op": "EXISTS"}}}}}]}
            """;

    static final String EVENT = """
            {"eventId": "e-1", "eventTime": "2026-11-30T10:00:00Z", "eventType": "ORDER_UPDATED",
             "order": {"orderId": "ORD-1", "orderType": "SALES",
                       "payment": {"authStatus": "DECLINED", "cardNumber": "4111111111111111"},
                       "lineItems": [
                         {"lineItemId": "ITM-1", "itemType": "PHONE",  "status": "OPEN", "shipment": {"carrierStatus": "IN_TRANSIT"}},
                         {"lineItemId": "ITM-2", "itemType": "CASE",   "status": "OPEN", "shipment": {"carrierStatus": "DELIVERED"}}]}}
            """;

    /** As the engine receives them: through the journey topic's JSON, without the payload. */
    static Map<String, CanonicalEvent> eventsAfterTheTopic() {
        CompiledAdapterRegistry registry = CompiledAdapterRegistry.fromBundleJson(BUNDLE);
        AdapterEvaluationResult r = registry.evaluate(new RawKafkaMessage("domain.order.events", EVENT, 0L, 0, 1L));
        return r.getCanonicalEvents().stream()
                .map(e -> CanonicalEventCodec.fromJson(CanonicalEventCodec.toJson(e)))
                .collect(Collectors.toMap(CanonicalEvent::getEntityKey, e -> e));
    }

    static TriggerSpec trigger(String path, String op, String value) {
        return new TriggerSpec(null, null, null, null, null, path, op, value == null ? Set.of() : Set.of(value));
    }

    @Test
    @DisplayName("003/FR-043 004/FR-044 a nested trigger path matches in the engine although the payload is not on the topic")
    void nestedPathMatchesWithoutPayload() {
        Map<String, CanonicalEvent> events = eventsAfterTheTopic();
        CanonicalEvent order = events.get("ORD-1");
        assertThat(order.getRawPayloadJson()).as("the payload never reaches the engine").isNull();
        assertThat(trigger("$.order.payment.authStatus", "EQ", "DECLINED").matches(order)).isTrue();
        assertThat(trigger("$.order.payment.authStatus", "EQ", "APPROVED").matches(order)).isFalse();
        assertThat(trigger("$.eventType", "EQ", "ORDER_UPDATED").matches(order)).isTrue();
    }

    @Test
    @DisplayName("003/FR-043 an item-relative trigger (@. or $.item.) sees its own line item, not the first one")
    void itemRelativePathsSeeTheirOwnItem() {
        Map<String, CanonicalEvent> events = eventsAfterTheTopic();
        for (String path : List.of("@.shipment.carrierStatus", "$.item.shipment.carrierStatus")) {
            assertThat(trigger(path, "EQ", "DELIVERED").matches(events.get("ORD-1:ITM-2"))).as(path).isTrue();
            assertThat(trigger(path, "EQ", "DELIVERED").matches(events.get("ORD-1:ITM-1"))).as(path).isFalse();
        }
    }

    @Test
    @DisplayName("003/FR-043 a trigger on a redacted path carries the redaction marker, never the value")
    void redactedPathsNeverLeak() {
        CanonicalEvent order = eventsAfterTheTopic().get("ORD-1");
        String json = CanonicalEventCodec.toJson(order);
        assertThat(json).doesNotContain("4111111111111111");
        assertThat(order.getMatchFields()).containsEntry("$.order.payment.cardNumber", CompiledAdapterRegistry.REDACTED_MARKER);
        assertThat(order.getMatchFields()).doesNotContainKey("$.eventType"); // standard fields are not duplicated
    }

    @Test
    @DisplayName("004/FR-044 publish-time check: a malformed trigger path is reported, valid ones are not")
    void pathValidation() {
        assertThat(TriggerPaths.problem("$.order.payment.authStatus")).isNull();
        assertThat(TriggerPaths.problem("@.shipment.carrierStatus")).isNull();
        assertThat(TriggerPaths.problem("dimensions.sku")).isNull();
        assertThat(TriggerPaths.problem("$.order[?(@.x ==")).contains("not a valid JSONPath");
        assertThat(TriggerPaths.problem(" ")).isNotNull();
    }
}
