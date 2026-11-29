package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.RelatedLink;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Event and workflow-bundle builders from the original Stage 3 tests, shared by the engine-core scenarios and the
 * engine-store integration tests (published in the engine-core test JAR).
 */
public final class EngineFixtures {

    private EngineFixtures() {
    }

    public static CanonicalEvent domainEvent(
            String entityKey,
            String topic,
            String eventType,
            String orderType,
            String itemType,
            String entityLevel,
            long eventTimeMs) {
        CanonicalEvent ev = new CanonicalEvent();
        ev.setEventId(UUID.randomUUID().toString());
        ev.setEntityKey(entityKey);
        ev.setSourceTopic(topic);
        ev.setEventType(eventType);
        ev.setOrderType(orderType);
        ev.setItemType(itemType);
        ev.setEntityLevel(entityLevel);
        ev.setCustomerId("CUST-4421");
        ev.setAccountType("VIP");
        ev.setChannel("WEB");
        ev.setEventTimeMs(eventTimeMs);
        ev.setIngestTimeMs(eventTimeMs);
        return ev;
    }

    public static CanonicalEvent falloutEvent(
            String entityKey,
            String falloutId,
            String eventType,
            String falloutStatus,
            String failedTemplateId,
            String errorCode,
            String assignedQueue,
            String resolutionAction,
            long eventTimeMs) {
        CanonicalEvent ev = new CanonicalEvent();
        ev.setEventId(UUID.randomUUID().toString());
        ev.setEntityKey(entityKey);
        ev.setSourceTopic("flowable.fallout.events");
        ev.setDomain("FALLOUT");
        ev.setEventType(eventType);
        ev.setFalloutOverlay(true);
        ev.setFalloutId(falloutId);
        ev.setFalloutStatus(falloutStatus);
        ev.setFailedTemplateId(failedTemplateId);
        ev.setFailedActivityId("task_payment_auth");
        ev.setErrorCode(errorCode);
        ev.setAssignedQueue(assignedQueue);
        ev.setResolutionAction(resolutionAction);
        ev.setProcessInstanceId("proc-flt-" + falloutId);
        ev.setParentProcessInstanceId("proc-parent-88412");
        ev.setEventTimeMs(eventTimeMs);
        ev.setIngestTimeMs(eventTimeMs);
        return ev;
    }

    public static String buildTestBundle(
            int version,
            String fraudDisplayName,
            String fraudWarn,
            String fraudJeop,
            String fraudMax,
            String payWarn,
            String payJeop,
            String payMax) {
        return "{\n"
                + "  \"bundleVersion\": " + version + ",\n"
                + "  \"orderFamilies\": [\n"
                + "    {\"orderType\": \"SALES_UPGRADE\", \"orderFamily\": \"UPGRADES_TRADEIN\"},\n"
                + "    {\"orderType\": \"SUPP_PAYMENT_UPDATE\", \"orderFamily\": \"CHANGE_CANCEL\"}\n"
                + "  ],\n"
                + "  \"templates\": [\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_ORDER_RECEIVED\", \"version\": 1, \"defaultDisplayName\": \"Order Received\", \"domain\": \"ORDER\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_ORDER_RECEIVED\", \"domain\": \"ORDER\",\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.order.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"IN\", \"values\": [\"ORDER_SUBMITTED\", \"CHANGE_ORDER_CREATED\"]}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.order.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"IN\", \"values\": [\"ORDER_SUBMITTED\", \"CHANGE_ORDER_CREATED\"]}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"1s\", \"expected\": \"5s\", \"warning\": \"2m\", \"jeopardy\": \"5m\", \"hardMax\": \"15m\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_FRAUD_CHECK\", \"version\": 1, \"defaultDisplayName\": \"Fraud Validation\", \"domain\": \"FRAUD\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_FRAUD_CHECK\", \"domain\": \"FRAUD\",\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.fraud.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"FRAUD_CHECK_STARTED\"}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.fraud.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"FRAUD_CHECK_APPROVED\"}}],\n"
                + "        \"failTriggers\": [{\"sourceTopic\": \"domain.fraud.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"FRAUD_CHECK_REJECTED\"}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"50ms\", \"expected\": \"100ms\", \"warning\": \"" + fraudWarn + "\", \"jeopardy\": \"" + fraudJeop + "\", \"hardMax\": \"" + fraudMax + "\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_PAYMENT_AUTH\", \"version\": 1, \"defaultDisplayName\": \"Payment Authorization\", \"domain\": \"PAYMENT\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_PAYMENT_AUTH\", \"domain\": \"PAYMENT\", \"pausableByChangeOrder\": true,\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.payment.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"PAYMENT_AUTH_STARTED\"}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.payment.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"IN\", \"values\": [\"PAYMENT_AUTH_CAPTURED\", \"PAYMENT_REAUTH_CAPTURED\"]}}],\n"
                + "        \"failTriggers\": [{\"sourceTopic\": \"domain.payment.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"PAYMENT_AUTH_DECLINED\"}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"50ms\", \"expected\": \"100ms\", \"warning\": \"" + payWarn + "\", \"jeopardy\": \"" + payJeop + "\", \"hardMax\": \"" + payMax + "\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_FULFILLMENT_SHIP\", \"version\": 1, \"defaultDisplayName\": \"Fulfillment & Shipping\", \"domain\": \"FULFILLMENT\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_FULFILLMENT_SHIP\", \"domain\": \"FULFILLMENT\",\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.fulfillment.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"WAREHOUSE_PICK_STARTED\"}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.fulfillment.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"SHIPMENT_DELIVERED\"}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"1m\", \"expected\": \"24h\", \"warning\": \"48h\", \"jeopardy\": \"72h\", \"hardMax\": \"7d\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_ESIM_ACTIVATION\", \"version\": 1, \"defaultDisplayName\": \"Device Activation\", \"domain\": \"PROVISIONING\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_ESIM_ACTIVATION\", \"domain\": \"PROVISIONING\",\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.provisioning.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"ESIM_DOWNLOAD_STARTED\"}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.provisioning.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"ESIM_ACTIVATED\"}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"10s\", \"expected\": \"3m\", \"warning\": \"10m\", \"jeopardy\": \"20m\", \"hardMax\": \"2h\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_BILLING_SYNC\", \"version\": 1, \"defaultDisplayName\": \"Billing Updates\", \"domain\": \"BILLING\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_BILLING_SYNC\", \"domain\": \"BILLING\",\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.billing.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"BILLING_SYNC_STARTED\"}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.billing.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"EQ\", \"value\": \"BILLING_SYNC_COMPLETED\"}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"5s\", \"expected\": \"2m\", \"warning\": \"15m\", \"jeopardy\": \"30m\", \"hardMax\": \"6h\"}\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"templateId\": \"TMPL_ORDER_CLOSED\", \"version\": 1, \"defaultDisplayName\": \"Order Closed\", \"domain\": \"ORDER\",\n"
                + "      \"definition\": {\n"
                + "        \"templateId\": \"TMPL_ORDER_CLOSED\", \"domain\": \"ORDER\", \"terminalMilestone\": true,\n"
                + "        \"startTriggers\": [{\"sourceTopic\": \"domain.order.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"IN\", \"values\": [\"ORDER_COMPLETED\", \"CHANGE_ORDER_COMPLETED\"]}}],\n"
                + "        \"completeTriggers\": [{\"sourceTopic\": \"domain.order.events\", \"predicate\": {\"path\": \"$.eventType\", \"op\": \"IN\", \"values\": [\"ORDER_COMPLETED\", \"CHANGE_ORDER_COMPLETED\"]}}],\n"
                + "        \"defaultSla\": {\"mode\": \"STATIC\", \"hardMin\": \"1s\", \"expected\": \"30s\", \"warning\": \"5m\", \"jeopardy\": \"10m\", \"hardMax\": \"1h\"}\n"
                + "      }\n"
                + "    }\n"
                + "  ],\n"
                + "  \"blueprints\": [\n"
                + "    {\n"
                + "      \"blueprintId\": \"bp-sales-iphone-upgrade\", \"version\": " + version + ", \"entityLevel\": \"ORDER_ITEM\",\n"
                + "      \"orderType\": \"SALES_UPGRADE\", \"itemType\": \"HANDSET_SHIP_TO_HOME\", \"active\": true,\n"
                + "      \"definition\": {\n"
                + "        \"blueprintId\": \"bp-sales-iphone-upgrade\", \"version\": " + version + ", \"orderFamily\": \"UPGRADES_TRADEIN\",\n"
                + "        \"orderType\": \"SALES_UPGRADE\", \"itemType\": \"HANDSET_SHIP_TO_HOME\", \"entityLevel\": \"ORDER_ITEM\",\n"
                + "        \"steps\": [\n"
                + "          {\"stepId\": \"S1\", \"useTemplate\": \"TMPL_ORDER_RECEIVED\", \"displayName\": \"iPhone Upgrade Order Placed\"},\n"
                + "          {\"stepId\": \"S2\", \"useTemplate\": \"TMPL_FRAUD_CHECK\", \"displayName\": \"" + fraudDisplayName + "\", \"slaOverride\": {\"mode\": \"STATIC\", \"hardMin\": \"50ms\", \"expected\": \"100ms\", \"warning\": \"" + fraudWarn + "\", \"jeopardy\": \"" + fraudJeop + "\", \"hardMax\": \"" + fraudMax + "\"}},\n"
                + "          {\"stepId\": \"S3\", \"useTemplate\": \"TMPL_PAYMENT_AUTH\", \"displayName\": \"Tax & Down-Payment Capture\", \"slaOverride\": {\"mode\": \"STATIC\", \"hardMin\": \"50ms\", \"expected\": \"100ms\", \"warning\": \"" + payWarn + "\", \"jeopardy\": \"" + payJeop + "\", \"hardMax\": \"" + payMax + "\"}},\n"
                + "          {\"stepId\": \"S4\", \"useTemplate\": \"TMPL_FULFILLMENT_SHIP\", \"displayName\": \"iPhone Ship-to-Home Delivery\"},\n"
                + "          {\"stepId\": \"S5\", \"useTemplate\": \"TMPL_ESIM_ACTIVATION\", \"displayName\": \"iPhone eSIM Activation\"},\n"
                + "          {\"stepId\": \"S6\", \"useTemplate\": \"TMPL_BILLING_SYNC\", \"displayName\": \"EIP Financing & Plan Billing Sync\"},\n"
                + "          {\"stepId\": \"S7\", \"useTemplate\": \"TMPL_ORDER_CLOSED\", \"displayName\": \"Upgrade Order Closed\"}\n"
                + "        ]\n"
                + "      }\n"
                + "    },\n"
                + "    {\n"
                + "      \"blueprintId\": \"bp-supp-payment-update\", \"version\": 1, \"entityLevel\": \"CHANGE_ORDER\",\n"
                + "      \"orderType\": \"SUPP_PAYMENT_UPDATE\", \"itemType\": \"CHANGE_ORDER\", \"active\": true,\n"
                + "      \"definition\": {\n"
                + "        \"blueprintId\": \"bp-supp-payment-update\", \"version\": 1, \"orderFamily\": \"CHANGE_CANCEL\",\n"
                + "        \"orderType\": \"SUPP_PAYMENT_UPDATE\", \"itemType\": \"CHANGE_ORDER\", \"entityLevel\": \"CHANGE_ORDER\",\n"
                + "        \"crossOrderPolicies\": [\n"
                + "          {\"triggerPhase\": \"ON_ENTITY_STARTED\", \"action\": \"PAUSE_PARENT_MILESTONE\", \"targetRelationship\": \"CHANGE_ORDER_OF\", \"targetTemplateId\": \"TMPL_PAYMENT_AUTH\", \"reason\": \"Payment change order started\"},\n"
                + "          {\"triggerPhase\": \"ON_ENTITY_COMPLETED\", \"action\": \"RESUME_PARENT_MILESTONE\", \"targetRelationship\": \"CHANGE_ORDER_OF\", \"targetTemplateId\": \"TMPL_PAYMENT_AUTH\", \"reason\": \"Payment change order completed\"}\n"
                + "        ],\n"
                + "        \"steps\": [\n"
                + "          {\"stepId\": \"C1\", \"useTemplate\": \"TMPL_ORDER_RECEIVED\", \"displayName\": \"Payment Amendment Requested\"},\n"
                + "          {\"stepId\": \"C2\", \"useTemplate\": \"TMPL_PAYMENT_AUTH\", \"displayName\": \"Replacement Card Re-Authorization\"},\n"
                + "          {\"stepId\": \"C3\", \"useTemplate\": \"TMPL_ORDER_CLOSED\", \"displayName\": \"Change Order Applied & Parent Resumed\"}\n"
                + "        ]\n"
                + "      }\n"
                + "    }\n"
                + "  ]\n"
                + "}";
    }
}
