package com.jeopardy.console.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.console.admin.dto.DryRunRequest;
import com.jeopardy.console.admin.dto.DryRunRequest.MilestonePredicate;
import com.jeopardy.console.admin.dto.DryRunResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The Studio dry-run answers exactly as production would for nested and item-relative trigger paths. */
class DryRunTriggerParityTest {

    static final String EVENT = """
            {"eventType": "ORDER_UPDATED",
             "order": {"orderId": "ORD-1", "payment": {"authStatus": "DECLINED"},
                       "lineItems": [{"lineItemId": "ITM-1", "shipment": {"carrierStatus": "IN_TRANSIT"}},
                                     {"lineItemId": "ITM-2", "shipment": {"carrierStatus": "DELIVERED"}}]}}
            """;

    static MilestonePredicate pred(String id, String path, String op, String value) {
        return new MilestonePredicate(id, id, "COMPLETE", path, op, value, null);
    }

    @Test
    @DisplayName("003/FR-043 dry-run: @. paths are tested per line item, $. paths on the event, with the engine's matcher")
    void dryRunMatchesProduction() throws Exception {
        ObjectMapper json = new ObjectMapper();
        DryRunResponse r = new ConfigDryRunService(json).evaluate(new DryRunRequest(json.readTree(EVENT), null,
                "$.order.lineItems[*]", List.of(), List.of(), List.of(
                        pred("delivered", "@.shipment.carrierStatus", "EQ", "delivered"), // engine compares case-insensitively
                        pred("declined", "$.order.payment.authStatus", "EQ", "DECLINED"),
                        pred("started", "$.eventType", "EQ", "ORDER_UPDATED"),
                        pred("broken", "$.order[?(@.x ==", "EQ", "x")), null));
        List<Map<String, Object>> hits = r.matchedMilestones();
        assertThat(hits).extracting(h -> h.get("templateId")).containsExactlyInAnyOrder("delivered", "declined", "started");
        assertThat(hits).filteredOn(h -> h.get("templateId").equals("delivered")).singleElement()
                .satisfies(h -> assertThat(h.get("itemIndex")).isEqualTo(1));
        assertThat(r.warnings()).anyMatch(w -> w.contains("not a valid JSONPath") && w.contains("refused at publish"));
    }
}
