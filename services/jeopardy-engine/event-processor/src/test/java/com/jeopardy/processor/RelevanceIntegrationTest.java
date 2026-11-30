package com.jeopardy.processor;

import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.lanes.LaneDefinition.Mode;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 003/FR-019, FR-018 on real Kafka and MongoDB: an ENFORCE lane sends the engine only what a workflow needs; untracked
 * tasks still register their process (so later events find their order) and refresh the order's last activity; a
 * fallout in an untracked task always goes through. A MEASURE lane sends everything and counts.
 */
class RelevanceIntegrationTest {

    private static String flowable(String id, String type, String pdk, String pid, String parent, String activity,
                                   String orderId, String itemId) {
        return "{\"eventId\":\"" + id + "\",\"eventTime\":\"2026-11-29T10:00:00Z\",\"eventType\":\"" + type + "\","
                + "\"processDefinitionKey\":\"" + pdk + "\",\"processInstanceId\":\"" + pid + "\","
                + (parent == null ? "" : "\"parentProcessInstanceId\":\"" + parent + "\",")
                + "\"activityId\":\"" + activity + "\",\"activityType\":\"serviceTask\",\"variables\":{"
                + (orderId == null ? "\"carrier\":\"UPS\"" : "\"orderId\":\"" + orderId + "\",\"orderType\":\"SALES_UPGRADE\","
                + "\"accountId\":\"ACC-77\",\"accountType\":\"CONSUMER\"" + (itemId == null ? "" : ",\"orderItemId\":\"" + itemId
                + "\",\"itemType\":\"HANDSET_SHIP_TO_HOME\""))
                + "}}";
    }

    @Test
    @DisplayName("003/FR-019 an ENFORCE lane drops untracked tasks but keeps triggers and fallouts; registrations and last activity survive (003/FR-018)")
    void enforceSendsOnlyWhatWorkflowsNeed() throws Exception {
        try (Stack.Ns ns = new Stack.Ns()) {
            ns.publishBundle(1);
            ns.lane("flowable", "flowable.activity.events", Mode.LIVE, 1, Map.of("relevance", "ENFORCE"));
            ns.lane("fallouts", "flowable.fallout.events", Mode.LIVE, 1, Map.of("relevance", "ENFORCE"));
            ns.start();

            // untracked, but carries the business key and registers the order's process
            ns.produce("flowable.activity.events", flowable("rel-1", "ACTIVITY_STARTED", "salesOrderBpmn", "pi-sales-r1", null,
                    "validateOrder", "ORD-R1", null));
            // untracked item task: registers the item's process
            ns.produce("flowable.activity.events", flowable("rel-2", "ACTIVITY_COMPLETED", "itemShipSubBpmn", "pi-ship-r1",
                    "pi-sales-r1", "pickAndPack", "ORD-R1", "L1"));
            // untracked grandchild without a business key: found through the registrations above, then dropped
            ns.produce("flowable.activity.events", flowable("rel-3", "ACTIVITY_COMPLETED", "warehouseLabelSubBpmn", "pi-label-r1",
                    "pi-ship-r1", "printLabel", null, null));
            // a configured milestone task (Order Payment Capture completes on task_payment_auth)
            ns.produce("flowable.activity.events", flowable("rel-4", "ACTIVITY_COMPLETED", "salesOrderBpmn", "pi-sales-r1", null,
                    "task_payment_auth", "ORD-R1", null));
            // a fallout raised in a task no workflow tracks
            ns.produce("flowable.fallout.events", "{\"eventId\":\"rel-5\",\"eventType\":\"FALLOUT_OPENED\","
                    + "\"eventTime\":\"2026-11-29T10:05:00Z\",\"processInstanceId\":\"pi-fallout-r1\","
                    + "\"processDefinitionKey\":\"falloutManagementBpmn\",\"variables\":{\"failedOrderId\":\"ORD-R1\","
                    + "\"failedOrderItemId\":\"L1\",\"falloutId\":\"FLT-R1\",\"failedActivityId\":\"task_reserve_inventory\","
                    + "\"errorCode\":\"INVENTORY_LOCK_TIMEOUT\",\"severity\":\"HIGH\",\"assignedQueue\":\"FULFILLMENT_L2\","
                    + "\"accountId\":\"ACC-77\",\"accountType\":\"CONSUMER\"}}");

            Stack.await(Duration.ofSeconds(30), () -> {
                Document s = ns.db.getCollection("lane_stats").find(new Document("_id", "flowable")).first();
                return s != null && s.get("counters", Document.class).get("records", Number.class) != null
                        && s.get("counters", Document.class).get("records", Number.class).intValue() >= 4;
            }, "flowable lane processed");
            Stack.await(Duration.ofSeconds(30), () -> ns.journeyEvents(2, Duration.ofSeconds(2)).size() >= 2, "two events published");
            List<ConsumerRecord<String, String>> published = ns.journeyEvents(2, Duration.ofSeconds(3));
            List<String> ids = published.stream().map(r -> CanonicalEventCodec.fromJson(r.value()).getEventId()).toList();
            assertThat(ids).as("only the trigger and the fallout reach the engine")
                    .anyMatch(i -> i.startsWith("rel-4")).anyMatch(i -> i.startsWith("rel-5"))
                    .noneMatch(i -> i.startsWith("rel-1") || i.startsWith("rel-2") || i.startsWith("rel-3"));

            Document counters = ns.db.getCollection("lane_stats").find(new Document("_id", "flowable")).first()
                    .get("counters", Document.class);
            assertThat(counters.get("untrackedDropped", Number.class).intValue()).isEqualTo(3);
            assertThat(counters.get("needed", Number.class).intValue()).isEqualTo(1);
            assertThat(ns.db.getCollection("dead_letters").countDocuments()).as("nothing parked").isZero();
            assertThat(ns.db.getCollection("process_registry").countDocuments(new Document("_id", "pi-ship-r1")))
                    .as("the untracked task still registered its process").isEqualTo(1);
            Document itemActivity = ns.db.getCollection("entity_activity").find(new Document("_id", "ORD-R1:L1")).first();
            assertThat(itemActivity).as("the item's last activity is kept").isNotNull();
            assertThat(itemActivity.getString("journeyKey")).isEqualTo("ORD-R1");
            assertThat(ns.db.getCollection("entity_activity").countDocuments(new Document("_id", "ORD-R1"))).isEqualTo(1);

            // 003/FR-051: this hour's counts for the tracking-break alarms, per step trigger and per lane
            Document step = ns.db.getCollection("flow_stats").find(new Document("kind", "STEP")
                    .append("key", "TMPL_PAYMENT_AUTH|COMPLETE")).first();
            assertThat(step).as("the payment step's complete trigger was counted").isNotNull();
            assertThat(step.get("n", Number.class).intValue()).isEqualTo(1);
            Document laneFlow = ns.db.getCollection("flow_stats").find(new Document("kind", "LANE").append("key", "flowable")).first();
            assertThat(laneFlow.get("needed", Number.class).intValue()).isEqualTo(1);
            assertThat(laneFlow.get("untracked", Number.class).intValue()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("003/FR-019 a MEASURE lane (the default) sends everything and counts what ENFORCE would drop")
    void measureCountsAndSendsEverything() throws Exception {
        try (Stack.Ns ns = new Stack.Ns()) {
            ns.publishBundle(1);
            ns.lane("flowable", "flowable.activity.events", Mode.LIVE, 1);
            ns.start();
            ns.produce("flowable.activity.events", flowable("m-1", "ACTIVITY_STARTED", "salesOrderBpmn", "pi-sales-m1", null,
                    "validateOrder", "ORD-M1", null));
            ns.produce("flowable.activity.events", flowable("m-2", "ACTIVITY_COMPLETED", "salesOrderBpmn", "pi-sales-m1", null,
                    "task_payment_auth", "ORD-M1", null));
            Stack.await(Duration.ofSeconds(30), () -> ns.journeyEvents(2, Duration.ofSeconds(2)).size() >= 2, "both published");
            Document counters = ns.db.getCollection("lane_stats").find(new Document("_id", "flowable")).first()
                    .get("counters", Document.class);
            assertThat(counters.get("untracked", Number.class).intValue()).isEqualTo(1);
            assertThat(counters.get("needed", Number.class).intValue()).isEqualTo(1);
            assertThat(counters.get("untrackedDropped")).isNull();
            assertThat(ns.db.getCollection("entity_activity").countDocuments()).isZero();
        }
    }
}
