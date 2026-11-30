package com.jeopardy.engineapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineFixtures;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.core.model.RelatedLink;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.JourneyStore;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The engine on real Kafka and MongoDB, fed canonical events directly on the journey topic. */
class JourneyEngineIntegrationTest {

    /** Fraud check: warning 3 min, jeopardy 10 min, breach 2 h (same bundle as the engine-store tests). */
    static final String BUNDLE = EngineFixtures.buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MIN = 60_000;

    static CanonicalEvent ev(String entityKey, String topic, String type, long eventTime, String id) {
        CanonicalEvent e = EngineFixtures.domainEvent(entityKey, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", eventTime);
        e.setEventId(id);
        return e;
    }

    @Test
    @DisplayName("004/SC-002 a 3-hour backlog: no false breach for milestones completed in time, the real breach recorded and not paged (004/FR-002, 004/FR-003, 004/FR-010, 004/FR-011, 004/FR-012, 004/FR-013, 004/FR-023, 004/FR-030)")
    void backlogProducesNoFalseBreach() throws Exception {
        try (EngineStack.Ns ns = new EngineStack.Ns(6)) {
            ns.publishBundle(BUNDLE);
            long t = System.currentTimeMillis() - 180 * MIN;
            int produced = 0;
            List<String> inTime = new ArrayList<>();
            // Positive control: a fraud check that starts at t and never completes really breaches at t + 2 h.
            ns.send("BKL-X", 0, ev("BKL-X:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t - 10, "BKL-X#0"));
            ns.send("BKL-X", 0, ev("BKL-X:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", t - 5, "BKL-X#1"));
            produced += 2;
            for (int p = 0; p < ns.partitions; p++) {
                // Three journeys per partition start their fraud check at t, then 150 other orders arrive over the
                // next 99 minutes, then the fraud checks are approved at t + 100 min: before their 2 h breach.
                for (int j = 0; j < 3; j++) {
                    String jk = "BKL-" + p + "-" + j;
                    inTime.add(jk);
                    ns.send(jk, p, ev(jk + ":ITM-1", "domain.order.events", "ORDER_SUBMITTED", t + j, jk + "#0"));
                    ns.send(jk, p, ev(jk + ":ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", t + 1_000 + j, jk + "#1"));
                    produced += 2;
                }
                for (int k = 0; k < 150; k++) {
                    String fk = "FILL-" + p + "-" + k;
                    ns.send(fk, p, ev(fk + ":ITM-1", "domain.order.events", "ORDER_SUBMITTED", t + 2_000 + k * 39_000L, fk + "#0"));
                    produced++;
                }
                for (int j = 0; j < 3; j++) {
                    String jk = "BKL-" + p + "-" + j;
                    ns.send(jk, p, ev(jk + ":ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", t + 100 * MIN + j, jk + "#2"));
                    produced++;
                }
            }
            ns.flush();

            // The engine starts with the whole backlog waiting, reading small batches.
            ns.startEngine(Duration.ofSeconds(3), 25);
            int total = produced;
            EngineStack.await(Duration.ofSeconds(120),
                    () -> ns.db.getCollection("journey_events").countDocuments() == total, "the backlog applied");
            EngineStack.await(Duration.ofSeconds(60), () -> ns.db.getCollection("jeopardy_cases")
                    .countDocuments(new Document("journeyKey", "BKL-X").append("severity", "BREACHED")) == 1,
                    "the control's breach");

            Document breach = ns.db.getCollection("jeopardy_cases")
                    .find(new Document("journeyKey", "BKL-X").append("severity", "BREACHED")).first();
            assertThat(breach.getBoolean("paged")).as("detected long after the fact: recorded, not paged").isFalse();
            assertThat(ns.db.getCollection("jeopardy_cases").countDocuments(new Document("journeyKey", new Document("$in", inTime))
                    .append("severity", "BREACHED"))).as("no false breach").isZero();

            CompiledBlueprintRegistry registry = CompiledBlueprintRegistry.parse(BUNDLE);
            JourneyStore journeys = new JourneyStore(ns.db);
            for (String jk : inTime) {
                EntityState s = journeys.load(null, jk, registry).entity(jk + ":ITM-1").state();
                assertThat(s.getMilestones().values()).as(jk).noneMatch(m -> "BREACHED".equals(m.getStatus()));
                assertThat(s.getMilestones().get("S2").getStatus()).as(jk).isEqualTo("COMPLETED");
            }
            // Watermark documents exist for every partition; nothing pages during a backlog (all alerts are stale).
            assertThat(ns.db.getCollection("watermarks").countDocuments(new Document("partition", new Document("$exists", true))))
                    .isEqualTo(ns.partitions);
            List<ConsumerRecord<String, String>> notes = ns.notifications(Duration.ofSeconds(5), 1);
            assertThat(notes).isNotEmpty();
            // Live updates for the alerting milestones are there (their eventType is JEOPARDY_ALERT, as in Flink), but no
            // paging alert (opsAlert true): every one of them is hours old.
            assertThat(notes).anyMatch(r -> r.value().contains("\"eventType\":\"JEOPARDY_ALERT\""));
            assertThat(notes).noneMatch(r -> r.value().contains("\"opsAlert\":true"));
            assertThat(ns.db.getCollection("outbox").countDocuments(new Document("type", "ANALYTICS"))).isPositive();
        }
    }

    @Test
    @DisplayName("004/SC-003 a change order's cross-order signal reaches its customer order's journey and pauses the payment step (004/FR-031, 004/FR-033)")
    void crossOrderSignalReachesTargetJourney() {
        try (EngineStack.Ns ns = new EngineStack.Ns(3)) {
            ns.publishBundle(BUNDLE);
            long t = System.currentTimeMillis() - 10 * MIN;
            ns.send("ORD-S1", 0, ev("ORD-S1:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, "S1#0"));
            ns.send("ORD-S1", 0, ev("ORD-S1:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", t + 5_000, "S1#1"));
            CanonicalEvent chg = EngineFixtures.domainEvent("CHG-S1", "domain.order.events", "CHANGE_ORDER_CREATED",
                    "SUPP_PAYMENT_UPDATE", "CHANGE_ORDER", "ORDER", t + 10_000);
            chg.setEventId("CHG-S1#0");
            chg.setSemanticLevel("CHANGE_ORDER");
            chg.setRelatedLinks(List.of(new RelatedLink("ORD-S1:ITM-1", "CHANGE_ORDER_OF", "PAUSE_PARENT")));
            ns.flush();
            ns.startEngine(Duration.ofMinutes(5), 200);
            EngineStack.await(Duration.ofSeconds(60), () -> ns.db.getCollection("journey_events").countDocuments() == 2,
                    "the customer order applied");
            ns.send("CHG-S1", 1, chg);
            ns.flush();

            EngineStack.await(Duration.ofSeconds(60), () -> ns.db.getCollection("journey_events")
                    .countDocuments(new Document("journeyKey", "ORD-S1").append("_id", new Document("$regex", "^xo:"))) == 1,
                    "the signal applied on the customer order's journey");
            EntityState target = new JourneyStore(ns.db).load(null, "ORD-S1", CompiledBlueprintRegistry.parse(BUNDLE))
                    .entity("ORD-S1:ITM-1").state();
            assertThat(target.getMilestones().get("S3").getStatus()).isEqualTo("PAUSED");
            assertThat(ns.db.getCollection("outbox").countDocuments(new Document("type", "CROSS_ORDER_SIGNAL")
                    .append("state", "SENT"))).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("004/SC-004 fallouts are routed by rule, else to the default team; the console's team change survives later events (004/FR-020, 004/FR-021, 004/FR-022, 004/FR-032)")
    void falloutsAreRouted() throws Exception {
        try (EngineStack.Ns ns = new EngineStack.Ns(3)) {
            ns.publishBundle(BUNDLE);
            ns.db.getCollection("teams").insertOne(new Document("_id", "PAYMENTS_L3").append("active", true));
            ns.db.getCollection("routing_rules").insertOne(new Document("templateId", "TMPL_PAYMENT_AUTH")
                    .append("errorCode", "PAY_GATEWAY_504").append("teamId", "PAYMENTS_L3"));
            long t = System.currentTimeMillis() - 10 * MIN;
            for (String o : List.of("ORD-F1", "ORD-F2")) {
                ns.send(o, 0, ev(o + ":ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, o + "#0"));
                ns.send(o, 0, ev(o + ":ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", t + 1_000, o + "#1"));
            }
            CanonicalEvent f1 = EngineFixtures.falloutEvent("ORD-F1:ITM-1", "FLT-1", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH",
                    "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t + 5_000);
            f1.setEventId("ORD-F1#2");
            CanonicalEvent f2 = EngineFixtures.falloutEvent("ORD-F2:ITM-1", "FLT-2", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH",
                    "SOMETHING_ELSE", null, null, t + 5_000);
            f2.setEventId("ORD-F2#2");
            ns.send("ORD-F1", 0, f1);
            ns.send("ORD-F2", 0, f2);
            ns.flush();
            ns.startEngine(Duration.ofMinutes(5), 200);

            EngineStack.await(Duration.ofSeconds(60), () -> ns.db.getCollection("fallouts").countDocuments() == 2, "two fallouts");
            Document routed = ns.db.getCollection("fallouts").find(new Document("falloutId", "FLT-1")).first();
            assertThat(routed.getString("team")).isEqualTo("PAYMENTS_L3");
            assertThat(routed.getString("routedBy")).isEqualTo("RULE");
            assertThat(routed.getString("status")).isEqualTo("OPEN");
            assertThat(routed.getString("errorCode")).isEqualTo("PAY_GATEWAY_504");
            Document fallback = ns.db.getCollection("fallouts").find(new Document("falloutId", "FLT-2")).first();
            assertThat(fallback.getString("team")).isEqualTo("UNASSIGNED");
            assertThat(fallback.getString("routedBy")).isEqualTo("DEFAULT");

            // The console moves FLT-1; Flowable later resolves it. The move survives, the status follows Flowable.
            ns.db.getCollection("fallouts").updateOne(new Document("falloutId", "FLT-1"),
                    new Document("$set", new Document("team", "BILLING_OPS_L1")));
            CanonicalEvent resolved = EngineFixtures.falloutEvent("ORD-F1:ITM-1", "FLT-1", "FALLOUT_RESOLVED", "RESOLVED",
                    "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", "RETRY_SUCCEEDED", t + 60_000);
            resolved.setEventId("ORD-F1#3");
            ns.send("ORD-F1", 0, resolved);
            ns.flush();
            EngineStack.await(Duration.ofSeconds(60), () -> "RESOLVED".equals(ns.db.getCollection("fallouts")
                    .find(new Document("falloutId", "FLT-1")).first().getString("status")), "FLT-1 resolved");
            Document after = ns.db.getCollection("fallouts").find(new Document("falloutId", "FLT-1")).first();
            assertThat(after.getString("team")).isEqualTo("BILLING_OPS_L1");
            assertThat(after.getDate("resolvedAt")).isNotNull();

            // Live updates in Flink's format, keyed by entity key.
            List<ConsumerRecord<String, String>> notes = ns.notifications(Duration.ofSeconds(10), 4);
            ConsumerRecord<String, String> first = notes.stream().filter(r -> "ORD-F1:ITM-1".equals(r.key())).findFirst().orElseThrow();
            JsonNode n = JSON.readTree(first.value());
            List<String> fields = new ArrayList<>();
            n.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactly("eventType", "customerId", "entityKey", "journeyId", "orderFamily", "orderType",
                    "status", "jeopardySeverity", "severity", "hasActiveFallout", "milestoneId", "templateId", "displayName",
                    "milestoneStatus", "falloutId", "falloutStatus", "timestamp");
        }
    }

    @Test
    @DisplayName("004/FR-004 a bad record is parked and its partition keeps moving; 004/FR-005 a retrying letter is applied and resolved")
    void badRecordsAreParkedAndRetried() {
        try (EngineStack.Ns ns = new EngineStack.Ns(1)) {
            ns.publishBundle(BUNDLE);
            long t = System.currentTimeMillis() - 10 * MIN;
            RawRecords.send(ns, "ORD-D1", "{not json");
            RawRecords.send(ns, null, CanonicalEventCodec.toJson(ev("ORD-D2:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, "D2#0")));
            ns.send("ORD-D3", 0, ev("ORD-D3:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, "D3#0"));
            // An event parked earlier (for example while its workflow version was missing), now applicable.
            new DeadLetterStore(ns.db).park(new DeadLetterStore.DeadLetter("retry-1", DeadLetterStore.Stage.PROCESSING,
                    "UnknownWorkflowVersionException", ns.journeyTopic, 0, 999, null, "D4#0", new Date(t + 60 * MIN), null,
                    CanonicalEventCodec.toJson(ev("ORD-D4:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, "D4#0")),
                    java.util.Map.of("journeyKey", "ORD-D4")), new Date());
            ns.flush();
            ns.startEngine(Duration.ofMinutes(5), 200);

            EngineStack.await(Duration.ofSeconds(60), () -> ns.db.getCollection("journey_events").countDocuments() == 2,
                    "the good record and the retried letter applied");
            assertThat(ns.db.getCollection("journey_events").find().map(d -> d.getString("_id")).into(new ArrayList<>()))
                    .containsExactlyInAnyOrder("D3#0", "D4#0");
            assertThat(ns.db.getCollection("dead_letters").countDocuments(new Document("stage", "PROCESSING")
                    .append("status", "PARKED"))).as("undecodable and keyless records, not retryable").isEqualTo(2);
            EngineStack.await(Duration.ofSeconds(10), () -> "RESOLVED".equals(ns.db.getCollection("dead_letters")
                    .find(new Document("_id", "retry-1")).first().getString("status")), "the retried letter resolved");
        }
    }

    /** Raw records on the journey topic (bad ones the processor would never send). */
    static final class RawRecords {
        static void send(EngineStack.Ns ns, String key, String value) {
            java.util.Properties p = new java.util.Properties();
            p.put("bootstrap.servers", EngineStack.KAFKA.getBootstrapServers());
            p.put("key.serializer", org.apache.kafka.common.serialization.StringSerializer.class.getName());
            p.put("value.serializer", org.apache.kafka.common.serialization.StringSerializer.class.getName());
            try (var producer = new org.apache.kafka.clients.producer.KafkaProducer<String, String>(p)) {
                producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(ns.journeyTopic, 0, key, value));
            }
        }
    }
}
