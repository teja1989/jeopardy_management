package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.core.model.RelatedLink;
import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.jeopardy.engine.core.engine.EngineFixtures.buildTestBundle;
import static com.jeopardy.engine.core.engine.EngineFixtures.domainEvent;
import static com.jeopardy.engine.core.engine.EngineFixtures.falloutEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Journey engine scenarios, ported from the Flink Stage 3 MiniCluster tests with the same inputs and assertions
 * (spec 002, SC-001). {@link #runEngine} reproduces the MiniCluster semantics in memory: events and config bundles
 * interleaved by delay, explicit watermarks fire due timers in deadline order, and the end of the stream fires every
 * remaining timer (Flink's final watermark).
 */
@org.junit.jupiter.api.DisplayName("002/SC-001 the 17 Flink Stage 3 scenarios, unchanged inputs and assertions, pass on the pure engine (002/FR-005)")
class JourneyEngineScenarioTest {
    // Event and bundle builders live in EngineFixtures (shared with engine-store tests).


    // =========================================================================
    // Test 1: Full iPhone 18 Pro Upgrade Lifecycle (S1 -> S7)
    // =========================================================================

    @Test
    void fullIphone18UpgradeLifecycleVerifiesCustomDisplayNamesAndEventTimeDurations() throws Exception {
        String bundleV1 = buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");
        long t0 = 1_760_000_000_000L;

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 16_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 20_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.payment.events", "PAYMENT_AUTH_CAPTURED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 32_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.fulfillment.events", "WAREHOUSE_PICK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 40_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.fulfillment.events", "SHIPMENT_DELIVERED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 140_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.provisioning.events", "ESIM_DOWNLOAD_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 150_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.provisioning.events", "ESIM_ACTIVATED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 210_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.billing.events", "BILLING_SYNC_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 220_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.billing.events", "BILLING_SYNC_COMPLETED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 250_000)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.order.events", "ORDER_COMPLETED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 260_000))
        );

        RunResult res = runMiniCluster(bundleV1, Collections.emptyList(), events);

        Map<String, EntityMutation> completedByStep = res.mutations.stream()
                .filter(m -> "COMPLETED".equals(m.getMilestoneStatus()) && m.getMilestoneId() != null)
                .collect(Collectors.toMap(EntityMutation::getMilestoneId, m -> m, (a, b) -> b));

        assertEquals(7, completedByStep.size(), "All 7 milestones S1..S7 should reach COMPLETED");
        assertEquals("iPhone Upgrade Order Placed", completedByStep.get("S1").getDisplayName());
        assertEquals("TMPL_ORDER_RECEIVED", completedByStep.get("S1").getTemplateId());

        assertEquals("Identity & Device Fraud Check", completedByStep.get("S2").getDisplayName());
        assertEquals("TMPL_FRAUD_CHECK", completedByStep.get("S2").getTemplateId());
        assertEquals(15_000L, completedByStep.get("S2").getDurationMs());

        assertEquals("Tax & Down-Payment Capture", completedByStep.get("S3").getDisplayName());
        assertEquals("TMPL_PAYMENT_AUTH", completedByStep.get("S3").getTemplateId());
        assertEquals(12_000L, completedByStep.get("S3").getDurationMs());

        assertEquals("iPhone Ship-to-Home Delivery", completedByStep.get("S4").getDisplayName());
        assertEquals("TMPL_FULFILLMENT_SHIP", completedByStep.get("S4").getTemplateId());
        assertEquals(100_000L, completedByStep.get("S4").getDurationMs());

        assertEquals("iPhone eSIM Activation", completedByStep.get("S5").getDisplayName());
        assertEquals("TMPL_ESIM_ACTIVATION", completedByStep.get("S5").getTemplateId());
        assertEquals(60_000L, completedByStep.get("S5").getDurationMs());

        assertEquals("EIP Financing & Plan Billing Sync", completedByStep.get("S6").getDisplayName());
        assertEquals("TMPL_BILLING_SYNC", completedByStep.get("S6").getTemplateId());
        assertEquals(30_000L, completedByStep.get("S6").getDurationMs());

        EntityMutation finalStep = completedByStep.get("S7");
        assertEquals("Upgrade Order Closed", finalStep.getDisplayName());
        assertEquals("TMPL_ORDER_CLOSED", finalStep.getTemplateId());
        assertEquals("COMPLETED", finalStep.getEntityStatus());
        assertEquals("UPGRADES_TRADEIN", finalStep.getOrderFamily());
        assertEquals(Long.valueOf(t0 + 260_000), finalStep.getClosedAtMs());
    }

    // =========================================================================
    // Test 2: Blueprint Version Pinning on Mid-Flight v2 Config Broadcast
    // =========================================================================

    @Test
    @org.junit.jupiter.api.DisplayName("002/FR-007 a config reload keeps in-flight entities on their pinned workflow version; new ones use the new version")
    void blueprintVersionPinningProtectsMidFlightEntitiesWhileNewEntitiesUseV2() throws Exception {
        String bundleV1 = buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");
        String bundleV2 = buildTestBundle(2, "v2 Enhanced AI Fraud Screening", "3m", "10m", "2h", "3m", "10m", "12h");
        long t0 = 1_760_000_100_000L;

        List<TimedString> broadcasts = Collections.singletonList(new TimedString(200, bundleV2));
        List<TimedEvent> events = Arrays.asList(
                // Entity 1 starts BEFORE v2 broadcasts -> must stay pinned on v1
                new TimedEvent(0, domainEvent("ORD-V1:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                // Wait until after v2 broadcast is applied
                new TimedEvent(500, domainEvent("ORD-V1:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10_000)),
                // Entity 2 arrives AFTER v2 broadcast -> must pin v2
                new TimedEvent(0, domainEvent("ORD-V2:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 11_000)),
                new TimedEvent(0, domainEvent("ORD-V2:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 12_000))
        );

        RunResult res = runMiniCluster(bundleV1, broadcasts, events);

        EntityMutation v1Fraud = res.mutations.stream()
                .filter(m -> "ORD-V1:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId()))
                .findFirst().orElse(null);
        EntityMutation v2Fraud = res.mutations.stream()
                .filter(m -> "ORD-V2:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId()))
                .findFirst().orElse(null);

        assertNotNull(v1Fraud, "ORD-V1 S2 mutation should exist");
        assertEquals(1, v1Fraud.getBlueprintVersion(), "Mid-flight entity must remain pinned on v1");
        assertEquals("Identity & Device Fraud Check", v1Fraud.getDisplayName());

        assertNotNull(v2Fraud, "ORD-V2 S2 mutation should exist");
        assertEquals(2, v2Fraud.getBlueprintVersion(), "New entity created after broadcast must pin v2");
        assertEquals("v2 Enhanced AI Fraud Screening", v2Fraud.getDisplayName());
    }

    // =========================================================================
    // Test 3: Event-Time SLA Warning -> Jeopardy -> Breach & O(1) Cancel
    // =========================================================================

    @Test
    void eventTimeSlaTimersFireWarningJeopardyBreachAndCancelOnCompletion() throws Exception {
        // Fraud SLA: warn 2m, jeopardy 4m, breach 6m (event time)
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_200_000L;

        List<TimedEvent> events = Arrays.asList(
                // ORD-SLOW starts S2 at t0+10ms and only completes at t0+11m -> must escalate before completing
                new TimedEvent(0, domainEvent("ORD-SLOW:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-SLOW:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                // ORD-FAST starts S2 and completes after 30s (before the 2m warning) -> ZERO alerts
                new TimedEvent(0, domainEvent("ORD-FAST:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-FAST:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                new TimedEvent(0, domainEvent("ORD-FAST:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 30_000)),
                // Event time passes all three deadlines
                TimedEvent.watermark(t0 + 10 * 60_000L),
                // Only now does ORD-SLOW complete. The 1s pause lets the config stream's periodic (200ms)
                // max-watermark reach Stage 3 first; in production the job has been running for days.
                new TimedEvent(1_000, domainEvent("ORD-SLOW:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 11 * 60_000L))
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> slow = res.mutations.stream()
                .filter(m -> "ORD-SLOW:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId()))
                .collect(Collectors.toList());
        List<String> slowAlerts = slow.stream()
                .filter(EntityMutation::isHasJeopardyAlert)
                .map(EntityMutation::getMilestoneStatus)
                .collect(Collectors.toList());
        assertEquals(Arrays.asList("WARNING", "JEOPARDY", "BREACHED"), slowAlerts,
                "ORD-SLOW should escalate WARNING -> JEOPARDY -> BREACHED once event time passes each deadline");
        // The breach must be emitted BEFORE the late completion: proves timers fire mid-stream on the watermark
        // (i.e. the config broadcast stream does not hold the watermark back).
        assertEquals("COMPLETED", slow.get(slow.size() - 1).getMilestoneStatus());
        assertEquals(Long.valueOf(t0 + 10 + 6 * 60_000L), slow.get(0).getSlaBreachAtMs(),
                "Breach deadline must be start event time + SLA, independent of processing time");

        List<EntityMutation> fastAlerts = res.mutations.stream()
                .filter(m -> "ORD-FAST:ITM-1".equals(m.getEntityKey()) && m.isHasJeopardyAlert())
                .collect(Collectors.toList());
        assertTrue(fastAlerts.isEmpty(), "Completed milestone must cancel obsolete SLA timers");
    }

    @Test
    void consumerLagDoesNotCauseFalseBreachWhenCompletionIsWithinSla() throws Exception {
        // Fraud SLA warn 120ms / jeopardy 240ms / breach 360ms in EVENT time.
        // Under the old processing-time timers, the 800ms real delivery delay below fired all three
        // alerts even though the business completed the step 50ms after starting it.
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "120ms", "240ms", "360ms", "5m", "10m", "1h");
        long t0 = 1_760_000_250_000L;

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-LAG:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-LAG:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                // Simulated consumer lag: completion (event time t0+60ms) is delivered 800ms of wall clock later
                new TimedEvent(800, domainEvent("ORD-LAG:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 60))
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        long alerts = res.mutations.stream()
                .filter(m -> "ORD-LAG:ITM-1".equals(m.getEntityKey()) && m.isHasJeopardyAlert())
                .count();
        assertEquals(0, alerts, "A completion delayed in Kafka must not be overtaken by a false SLA alert");
        EntityMutation done = res.mutations.stream()
                .filter(m -> "S2".equals(m.getMilestoneId()) && "COMPLETED".equals(m.getMilestoneStatus()))
                .findFirst().orElseThrow();
        assertEquals(50L, done.getDurationMs());
    }

    @Test
    void completeArrivingBeforeStartIsCorrectedWhenStartArrives() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_260_000L;

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-OOO:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                // Out of order: APPROVED (t0+46s) reaches the engine before STARTED (t0+1s)
                new TimedEvent(0, domainEvent("ORD-OOO:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 46_000)),
                new TimedEvent(0, domainEvent("ORD-OOO:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000))
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> s2 = res.mutations.stream()
                .filter(m -> "ORD-OOO:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId()))
                .collect(Collectors.toList());
        EntityMutation last = s2.get(s2.size() - 1);
        assertEquals("COMPLETED", last.getMilestoneStatus());
        assertEquals(Long.valueOf(t0 + 1_000), last.getStartedAtMs(), "Start must be back-filled from the late start event");
        assertEquals(45_000L, last.getDurationMs(), "Duration must be complete - start, not 0");
        assertTrue(last.isEmitTelemetry(), "Corrected duration must be re-sent to ClickHouse telemetry");
        assertTrue(s2.stream().noneMatch(EntityMutation::isHasJeopardyAlert));
    }

    @Test
    void lateStartAfterFailureReanchorsSlaDeadlines() throws Exception {
        // Fraud breach at 6m. A failure event arrives first (t0+5m), the real start (t0+1s) afterwards.
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_270_000L;

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-FAIL:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-FAIL:ITM-1", "domain.fraud.events", "FRAUD_CHECK_REJECTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 5 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-FAIL:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                TimedEvent.watermark(t0 + 7 * 60_000L)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        EntityMutation breach = res.mutations.stream()
                .filter(m -> "ORD-FAIL:ITM-1".equals(m.getEntityKey())
                        && "S2".equals(m.getMilestoneId())
                        && "SLA_BREACHED".equals(m.getAlertReasonCode()))
                .findFirst().orElse(null);
        assertNotNull(breach, "Re-anchored milestone must still breach at start + 6m");
        assertEquals(Long.valueOf(t0 + 1_000), breach.getStartedAtMs());
        assertEquals(Long.valueOf(t0 + 1_000 + 6 * 60_000L), breach.getSlaBreachAtMs());
    }

    @Test
    void staleAlertsDetectedDuringCatchUpAreRecordedButNotPaged() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long now = System.currentTimeMillis();
        long old = now - 3 * 60 * 60_000L;   // replaying events from 3 hours ago
        long fresh = now - 7 * 60_000L;      // live: deadlines passed only ~1 minute ago

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-OLD:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", old)),
                new TimedEvent(0, domainEvent("ORD-OLD:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", old + 10)),
                new TimedEvent(0, domainEvent("ORD-NEW:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", fresh)),
                new TimedEvent(0, domainEvent("ORD-NEW:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", fresh + 10)),
                TimedEvent.watermark(now - 30_000L)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events,
                JourneyEngine.DEFAULT_POST_FALLOUT_GRACE_MS,
                JourneyEngine.DEFAULT_STALE_ALERT_THRESHOLD_MS);

        List<EntityMutation> oldBreaches = res.mutations.stream()
                .filter(m -> "ORD-OLD:ITM-1".equals(m.getEntityKey()) && "SLA_BREACHED".equals(m.getAlertReasonCode()))
                .collect(Collectors.toList());
        assertEquals(1, oldBreaches.size(), "Late breach must still be recorded");
        EntityMutation oldBreach = oldBreaches.get(0);
        assertTrue(oldBreach.isHasJeopardyAlert(), "Case / status is still recorded");
        assertTrue(oldBreach.isAlertPagingSuppressed(), "3h-old breach must not page Teams");
        assertFalse(oldBreach.shouldPage());
        assertTrue(oldBreach.getAttributes().get(JourneyEngine.ATTR_ALERT_PAGING_SUPPRESSED)
                .startsWith("STALE_LATE_DETECTION"));

        EntityMutation newBreach = res.mutations.stream()
                .filter(m -> "ORD-NEW:ITM-1".equals(m.getEntityKey()) && "SLA_BREACHED".equals(m.getAlertReasonCode()))
                .findFirst().orElseThrow();
        assertTrue(newBreach.shouldPage(), "Breach detected ~1 minute after its deadline must page");
    }

    // =========================================================================
    // Test 4: Cross-Order PAUSE_SLA_CLOCK / RESUME_SLA_CLOCK from CHG-10294
    // =========================================================================

    @Test
    void crossOrderChangeOrderEmitsAndHonorsPauseAndResumeSlaClock() throws Exception {
        // Payment SLA (event time): warn 40s, jeopardy 50s, breach 60s
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "40s", "50s", "60s");
        long t0 = 1_760_000_300_000L;

        // Part A: CHG-10294 starts & completes -> emits PAUSE_SLA_CLOCK & RESUME_SLA_CLOCK side outputs
        CanonicalEvent chgStart = domainEvent(
                "CHG-10294", "domain.order.events", "CHANGE_ORDER_CREATED",
                "SUPP_PAYMENT_UPDATE", "CHANGE_ORDER", "ORDER", t0 + 10_000);
        chgStart.setSemanticLevel("CHANGE_ORDER");
        chgStart.setRelatedLinks(Collections.singletonList(
                new RelatedLink("ORD-88412:ITM-1", "CHANGE_ORDER_OF", "PAUSE_PARENT")));

        CanonicalEvent chgComplete = domainEvent(
                "CHG-10294", "domain.order.events", "CHANGE_ORDER_COMPLETED",
                "SUPP_PAYMENT_UPDATE", "CHANGE_ORDER", "ORDER", t0 + 70_000);
        chgComplete.setSemanticLevel("CHANGE_ORDER");

        // Part B: Parent ORD-88412:ITM-1 receives PAUSE before 200ms timer, waits 350ms with zero alerts, then RESUME + complete
        CanonicalEvent pauseSignal = new CanonicalEvent();
        pauseSignal.setEntityKey("ORD-88412:ITM-1");
        pauseSignal.setSourceTopic("jeopardy.cross-order.signals");
        pauseSignal.setEventType(JourneyEngine.EVENT_CROSS_ORDER_PAUSE);
        pauseSignal.setFailedTemplateId("TMPL_PAYMENT_AUTH");
        pauseSignal.setEventTimeMs(t0 + 10_000);

        CanonicalEvent resumeSignal = new CanonicalEvent();
        resumeSignal.setEntityKey("ORD-88412:ITM-1");
        resumeSignal.setSourceTopic("jeopardy.cross-order.signals");
        resumeSignal.setEventType(JourneyEngine.EVENT_CROSS_ORDER_RESUME);
        resumeSignal.setFailedTemplateId("TMPL_PAYMENT_AUTH");
        resumeSignal.setEventTimeMs(t0 + 70_000); // 60s paused

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 5_000)),
                // Positive control: identical SLA, never paused -> must breach at t0+65s
                new TimedEvent(0, domainEvent("ORD-UNPAUSED:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-UNPAUSED:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 5_000)),
                new TimedEvent(0, chgStart),
                new TimedEvent(20, pauseSignal),
                // Event time passes all ORIGINAL deadlines (t0+45s/55s/65s) while PAUSED -> no alert may fire
                TimedEvent.watermark(t0 + 69_000),
                new TimedEvent(50, chgComplete),
                new TimedEvent(0, resumeSignal),
                // 5s used before pause + 25s after resume = 30s active < 40s warning -> still no alert
                new TimedEvent(20, domainEvent("ORD-88412:ITM-1", "domain.payment.events", "PAYMENT_AUTH_CAPTURED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 95_000))
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        // Verify side-output CrossOrderSignals emitted by CHG-10294
        assertEquals(2, res.signals.size(), "CHG-10294 should emit PAUSE and RESUME cross-order signals");
        assertEquals("ORD-88412:ITM-1", res.signals.get(0).getTargetEntityKey());
        assertEquals("CHG-10294", res.signals.get(0).getSourceEntityKey());
        assertEquals("PAUSE_SLA_CLOCK", res.signals.get(0).getAction());
        assertEquals("TMPL_PAYMENT_AUTH", res.signals.get(0).getTargetTemplateId());
        assertEquals("RESUME_SLA_CLOCK", res.signals.get(1).getAction());

        // Verify ZERO false SLA alerts fired on ORD-88412:ITM-1 while paused
        long falseAlerts = res.mutations.stream()
                .filter(m -> "ORD-88412:ITM-1".equals(m.getEntityKey()) && m.isHasJeopardyAlert())
                .count();
        assertEquals(0, falseAlerts, "Paused milestone must NOT fire SLA alerts");

        boolean controlBreached = res.mutations.stream()
                .anyMatch(m -> "ORD-UNPAUSED:ITM-1".equals(m.getEntityKey())
                        && "SLA_BREACHED".equals(m.getAlertReasonCode()));
        assertTrue(controlBreached, "Unpaused control order with the same SLA must breach");

        // Verify pausedDurationMs == 60_000 and effective durationMs == (95_000 - 5_000 - 60_000) == 30_000
        EntityMutation completedPayment = res.mutations.stream()
                .filter(m -> "ORD-88412:ITM-1".equals(m.getEntityKey())
                        && "S3".equals(m.getMilestoneId())
                        && "COMPLETED".equals(m.getMilestoneStatus()))
                .findFirst().orElse(null);
        assertNotNull(completedPayment);
        assertEquals(60_000L, completedPayment.getPausedDurationMs());
        assertEquals(30_000L, completedPayment.getDurationMs());

        // Journey role stamping for the analytics split (ADR-013)
        assertEquals("CUSTOMER", completedPayment.getJourneyRole());
        assertEquals("ORD-88412", completedPayment.getAnchorOrderId());
        EntityMutation chg = res.mutations.stream()
                .filter(m -> "CHG-10294".equals(m.getEntityKey()))
                .findFirst().orElseThrow();
        assertEquals("COMPANION", chg.getJourneyRole(), "Change order linked to ORD-88412 is companion workload");
        assertEquals("ORD-88412", chg.getAnchorOrderId());
    }

    // =========================================================================
    // Test 5: Fallout Management BPMN Overlay (OPEN -> IN_QUEUE -> RESOLVED)
    // =========================================================================

    @Test
    void falloutOverlayTracksLifecycleComputesExactMttrAndRecoversStatus() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_400_000L;

        CanonicalEvent fltOpen = falloutEvent("ORD-88412:ITM-1", "FLT-9001", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t0 + 10_000);
        CanonicalEvent fltQueue = falloutEvent("ORD-88412:ITM-1", "FLT-9001", "FALLOUT_IN_QUEUE", "IN_QUEUE", "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t0 + 25_000);
        CanonicalEvent fltResolved = falloutEvent("ORD-88412:ITM-1", "FLT-9001", "FALLOUT_RESOLVED", "RESOLVED", "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", "RETRY_SUCCEEDED", t0 + 70_000);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-88412:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 2_000)),
                new TimedEvent(0, fltOpen),
                new TimedEvent(0, fltQueue),
                new TimedEvent(0, fltResolved)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> falloutMutations = res.mutations.stream()
                .filter(EntityMutation::isHasFalloutUpdate)
                .collect(Collectors.toList());

        assertEquals(3, falloutMutations.size());

        EntityMutation opened = falloutMutations.get(0);
        assertEquals("FLT-9001", opened.getFalloutId());
        assertEquals("OPEN", opened.getFalloutStatus());
        assertEquals("S3", opened.getMilestoneId());
        assertEquals("TMPL_PAYMENT_AUTH", opened.getTemplateId());
        assertEquals("IN_FALLOUT", opened.getEntityStatus());
        assertEquals("IN_FALLOUT", opened.getMilestoneStatus());
        assertTrue(opened.isHasActiveFallout());
        assertTrue(opened.isHasJeopardyAlert());

        EntityMutation inQueue = falloutMutations.get(1);
        assertEquals("IN_QUEUE", inQueue.getFalloutStatus());
        assertEquals("BILLING_OPS_L2", inQueue.getAssignedQueue());
        assertTrue(inQueue.isHasActiveFallout());

        EntityMutation resolved = falloutMutations.get(2);
        assertEquals("RESOLVED", resolved.getFalloutStatus());
        assertEquals("RETRY_SUCCEEDED", resolved.getResolutionAction());
        assertEquals(60_000L, resolved.getFalloutMttrMs(), "MTTR must equal resolvedAt - openedAt (60s)");
        assertFalse(resolved.isHasActiveFallout(), "Active fallout flag must clear upon resolution");
        assertEquals("IN_PROGRESS", resolved.getEntityStatus(), "Entity should recover from IN_FALLOUT");
        assertEquals("IN_PROGRESS", resolved.getMilestoneStatus(), "Milestone should recover from IN_FALLOUT");
        assertEquals("AWAITING_PROGRESS", resolved.getAttributes().get("fallout_recovery_state"));
    }

    @Test
    void postFalloutWatchdogAlertsOnStallAndClearsWhenOrderMovesForward() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_500_000L;

        // Entity A: Fallout resolved with RETRY, but NO forward event arrives -> POST_FALLOUT_STALL alert must fire!
        CanonicalEvent stallOrder = domainEvent("ORD-STALL:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0);
        stallOrder.setChannel(null); // Verify missing channel is NOT defaulted to fake "WEB"
        stallOrder.setAccountType(null);
        CanonicalEvent stallStart = domainEvent("ORD-STALL:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000);
        stallStart.setChannel(null);
        stallStart.setAccountType(null);

        // Entity B: Fallout resolved with RETRY, and PAYMENT_AUTH_CAPTURED arrives quickly -> RECOVERED, ZERO stall alert!
        CanonicalEvent recoverOrder = domainEvent("ORD-RECOVER:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, stallOrder),
                new TimedEvent(0, stallStart),
                new TimedEvent(0, falloutEvent("ORD-STALL:ITM-1", "FLT-STALL", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS", null, t0 + 5_000)),
                new TimedEvent(0, falloutEvent("ORD-STALL:ITM-1", "FLT-STALL", "FALLOUT_RESOLVED", "RESOLVED", "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS", "RETRY_ACTIVITY", t0 + 15_000)),

                new TimedEvent(0, recoverOrder),
                new TimedEvent(0, domainEvent("ORD-RECOVER:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                new TimedEvent(0, falloutEvent("ORD-RECOVER:ITM-1", "FLT-REC", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS", null, t0 + 5_000)),
                new TimedEvent(0, falloutEvent("ORD-RECOVER:ITM-1", "FLT-REC", "FALLOUT_RESOLVED", "RESOLVED", "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS", "RETRY_ACTIVITY", t0 + 15_000)),
                new TimedEvent(0, domainEvent("ORD-RECOVER:ITM-1", "domain.payment.events", "PAYMENT_AUTH_CAPTURED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 25_000)),
                // Event time passes the 60s post-fallout grace window (resolved at t0+15s -> watchdog t0+75s)
                TimedEvent.watermark(t0 + 2 * 60_000L)
        );

        RunResult res = runMiniClusterWithGrace(bundle, Collections.emptyList(), events, 60_000L);

        // Verify null channel is preserved (no invented "WEB" default)
        EntityMutation firstStall = res.mutations.stream()
                .filter(m -> "ORD-STALL:ITM-1".equals(m.getEntityKey()))
                .findFirst().orElseThrow();
        assertEquals(null, firstStall.getChannel(), "Missing channel must stay null, never default to WEB");

        // Verify POST_FALLOUT_STALL fired for ORD-STALL
        EntityMutation stallAlert = res.mutations.stream()
                .filter(m -> "ORD-STALL:ITM-1".equals(m.getEntityKey())
                        && "POST_FALLOUT_STALL".equals(m.getAlertReasonCode()))
                .findFirst().orElse(null);
        assertNotNull(stallAlert, "Stalled order after fallout resolution must trigger POST_FALLOUT_STALL alert");
        assertEquals("JEOPARDY", stallAlert.getMilestoneStatus());
        assertEquals("STALLED", stallAlert.getAttributes().get("fallout_recovery_state"));

        // Verify ORD-RECOVER marked RECOVERED with ZERO POST_FALLOUT_STALL alert
        long recoverStallAlerts = res.mutations.stream()
                .filter(m -> "ORD-RECOVER:ITM-1".equals(m.getEntityKey())
                        && "POST_FALLOUT_STALL".equals(m.getAlertReasonCode()))
                .count();
        assertEquals(0, recoverStallAlerts, "Recovered order must cancel post-fallout watchdog");

        EntityMutation recovered = res.mutations.stream()
                .filter(m -> "ORD-RECOVER:ITM-1".equals(m.getEntityKey())
                        && "S3".equals(m.getMilestoneId())
                        && "COMPLETED".equals(m.getMilestoneStatus()))
                .findFirst().orElse(null);
        assertNotNull(recovered);
        assertEquals("RECOVERED", recovered.getAttributes().get("fallout_recovery_state"));
    }

    @Test
    void deepNestedJsonPathTriggerMatchesRedactedSignalPayload() {
        CompiledBlueprintRegistry.TriggerSpec trigger = new CompiledBlueprintRegistry.TriggerSpec(
                "domain.provisioning.events",
                null,
                null,
                null,
                null,
                "$.provisioning.esim.profileState",
                "EQ",
                Collections.singleton("INSTALLED")
        );

        CanonicalEvent matching = new CanonicalEvent();
        matching.setSourceTopic("domain.provisioning.events");
        matching.setEventType("ESIM_STATUS_UPDATE");
        matching.setRawPayloadJson("{\"eventType\":\"ESIM_STATUS_UPDATE\",\"provisioning\":{\"esim\":{\"profileState\":\"INSTALLED\"}}}");

        CanonicalEvent nonMatching = new CanonicalEvent();
        nonMatching.setSourceTopic("domain.provisioning.events");
        nonMatching.setEventType("ESIM_STATUS_UPDATE");
        nonMatching.setRawPayloadJson("{\"eventType\":\"ESIM_STATUS_UPDATE\",\"provisioning\":{\"esim\":{\"profileState\":\"PENDING\"}}}");

        assertTrue(trigger.matches(matching), "Deep nested JSONPath trigger must match INSTALLED on redacted signal JSON");
        assertFalse(trigger.matches(nonMatching), "Deep nested JSONPath trigger must reject non-matching value");
    }

    // =========================================================================
    // Test 8: Boomerang Repeat Fallout Detection & Out-of-Order Monotonic Guard
    // =========================================================================

    @Test
    void boomerangRepeatFalloutDetectsNewBpmnInstanceAndGuardsOutOfOrderLateEvents() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_600_000L;

        CanonicalEvent attempt1Open = falloutEvent(
                "ORD-BOOM:ITM-1", "F-1001", "FALLOUT_OPENED", "OPEN",
                "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t0 + 10_000);
        CanonicalEvent attempt1Resolved = falloutEvent(
                "ORD-BOOM:ITM-1", "F-1001", "FALLOUT_RESOLVED", "RESOLVED",
                "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", "RETRY_ACTIVITY", t0 + 70_000);
        // Stale out-of-order FALLOUT_IN_QUEUE for F-1001 arriving AFTER resolution
        CanonicalEvent staleInQueue = falloutEvent(
                "ORD-BOOM:ITM-1", "F-1001", "FALLOUT_IN_QUEUE", "IN_QUEUE",
                "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t0 + 30_000);
        // Attempt #2: Brand-new Flowable BPMN instance F-1002 with same TMPL_PAYMENT_AUTH + PAY_GATEWAY_504
        CanonicalEvent attempt2Open = falloutEvent(
                "ORD-BOOM:ITM-1", "F-1002", "FALLOUT_OPENED", "OPEN",
                "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t0 + 190_000);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-BOOM:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-BOOM:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 2_000)),
                new TimedEvent(0, attempt1Open),
                new TimedEvent(0, attempt1Resolved),
                new TimedEvent(0, staleInQueue),
                new TimedEvent(0, attempt2Open)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> falloutMutations = res.mutations.stream()
                .filter(EntityMutation::isHasFalloutUpdate)
                .collect(Collectors.toList());

        assertEquals(4, falloutMutations.size(), "Expected 4 fallout mutations (open, resolve, stale OOO, repeat open)");

        EntityMutation firstResolved = falloutMutations.get(1);
        assertEquals("F-1001", firstResolved.getFalloutId());
        assertEquals("RESOLVED", firstResolved.getFalloutStatus());
        assertEquals(60_000L, firstResolved.getFalloutMttrMs());
        assertEquals(1, firstResolved.getFalloutOccurrenceCount());
        assertFalse(firstResolved.isRepeatFallout());
        assertFalse(firstResolved.isHasActiveFallout());
        assertEquals(60_000L, firstResolved.getTotalEntityFalloutDurationMs());
        assertEquals("1", firstResolved.getAttributes().get("total_fallout_count"));
        assertEquals("0", firstResolved.getAttributes().get("repeat_fallout_count"));
        assertEquals("60000", firstResolved.getAttributes().get("total_fallout_duration_ms"));

        EntityMutation afterStale = falloutMutations.get(2);
        assertEquals("F-1001", afterStale.getFalloutId());
        assertEquals("RESOLVED", afterStale.getFalloutStatus(), "Stale out-of-order IN_QUEUE must NOT regress RESOLVED fallout");
        assertFalse(afterStale.isHasActiveFallout(), "hasActiveFallout must stay false after stale OOO event");
        assertFalse(afterStale.isHasJeopardyAlert(), "Stale OOO event must not raise a new alert");

        EntityMutation boomerang = falloutMutations.get(3);
        assertEquals("F-1002", boomerang.getFalloutId());
        assertEquals("OPEN", boomerang.getFalloutStatus());
        assertTrue(boomerang.isRepeatFallout(), "Second BPMN instance with same signature must be flagged repeatFallout");
        assertEquals(2, boomerang.getFalloutOccurrenceCount());
        assertEquals("F-1001", boomerang.getPreviousFalloutId());
        assertEquals(Long.valueOf(120_000L), boomerang.getTimeSinceLastResolveMs());
        assertEquals("TMPL_PAYMENT_AUTH::PAY_GATEWAY_504", boomerang.getFalloutSignature());
        assertTrue(boomerang.isHasJeopardyAlert(), "Boomerang repeat fallout must raise immediate escalation alert");
        assertEquals("REPEAT_FALLOUT_BOOMERANG", boomerang.getAlertReasonCode());
        assertTrue(boomerang.getAlertMessage().contains("Repeat Fallout #2"));
        assertEquals("2", boomerang.getAttributes().get("total_fallout_count"));
        assertEquals("1", boomerang.getAttributes().get("repeat_fallout_count"));
    }

    // =========================================================================
    // Test 9: Same-BPMN Loop Reopen & Standard Flowable BPMN Event Mapping
    // =========================================================================

    @Test
    void sameBpmnInstanceLoopReopenAndStandardBpmnStatusNormalization() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_700_000L;

        CanonicalEvent procStarted = falloutEvent(
                "ORD-LOOP:ITM-1", "F-2001", "PROCESS_STARTED", null,
                "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS_L2", null, t0 + 10_000);
        CanonicalEvent taskCreated = falloutEvent(
                "ORD-LOOP:ITM-1", "F-2001", "TASK_CREATED", null,
                "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS_L2", null, t0 + 20_000);
        CanonicalEvent procCompleted = falloutEvent(
                "ORD-LOOP:ITM-1", "F-2001", "PROCESS_COMPLETED", null,
                "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS_L2", "RETRY_ACTIVITY", t0 + 50_000);
        // Same BPMN instance loops and reopens genuinely AFTER resolution (t0 + 110s > t0 + 50s)
        CanonicalEvent reopened = falloutEvent(
                "ORD-LOOP:ITM-1", "F-2001", "ACTIVITY_STARTED", null,
                "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS_L2", null, t0 + 110_000);
        CanonicalEvent resolvedAgain = falloutEvent(
                "ORD-LOOP:ITM-1", "F-2001", "PROCESS_COMPLETED", null,
                "TMPL_PAYMENT_AUTH", "PAY_TIMEOUT", "BILLING_OPS_L2", "RETRY_ACTIVITY", t0 + 140_000);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-LOOP:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-LOOP:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 2_000)),
                new TimedEvent(0, procStarted),
                new TimedEvent(0, taskCreated),
                new TimedEvent(0, procCompleted),
                new TimedEvent(0, reopened),
                new TimedEvent(0, resolvedAgain)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> falloutMutations = res.mutations.stream()
                .filter(EntityMutation::isHasFalloutUpdate)
                .collect(Collectors.toList());

        assertEquals(5, falloutMutations.size());
        assertEquals("OPEN", falloutMutations.get(0).getFalloutStatus());
        assertEquals("IN_QUEUE", falloutMutations.get(1).getFalloutStatus());
        assertEquals("RESOLVED", falloutMutations.get(2).getFalloutStatus());
        assertEquals(40_000L, falloutMutations.get(2).getFalloutMttrMs());

        EntityMutation loopReopen = falloutMutations.get(3);
        assertEquals("OPEN", loopReopen.getFalloutStatus());
        assertTrue(loopReopen.isRepeatFallout());
        assertEquals(1, loopReopen.getFalloutReopenCount());
        assertEquals(2, loopReopen.getFalloutOccurrenceCount());
        assertEquals("F-2001", loopReopen.getPreviousFalloutId());
        assertEquals(Long.valueOf(60_000L), loopReopen.getTimeSinceLastResolveMs());
        assertEquals("REPEAT_FALLOUT_BOOMERANG", loopReopen.getAlertReasonCode());

        EntityMutation secondResolve = falloutMutations.get(4);
        assertEquals("RESOLVED", secondResolve.getFalloutStatus());
        assertEquals(30_000L, secondResolve.getFalloutMttrMs());
        assertEquals(70_000L, secondResolve.getTotalEntityFalloutDurationMs());
    }

    // =========================================================================
    // Test 10: Companion Order JourneyId Stitching When Arriving Before Parent
    // =========================================================================

    @Test
    void companionOrderDerivesParentJourneyIdEvenWhenArrivingBeforeParent() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "1h", "5m", "10m", "1h");
        long t0 = 1_760_000_800_000L;

        CanonicalEvent insuranceCompanion = domainEvent(
                "INS-77301", "domain.order.events", "ORDER_SUBMITTED",
                "INTERNAL_PROMO_PROVISIONING", "FREE_DEVICE_INSURANCE", "ORDER", t0);
        insuranceCompanion.setSemanticLevel("INTERNAL_PROMO");
        insuranceCompanion.setJourneyId(null);
        insuranceCompanion.setParentEntityKey(null);
        insuranceCompanion.setRelatedLinks(Collections.singletonList(
                new RelatedLink("ORD-99001", "TRIGGERED_BY_ORDER", "INDEPENDENT")));

        CanonicalEvent parentOrderArrivingLater = domainEvent(
                "ORD-99001", "domain.order.events", "ORDER_SUBMITTED",
                "SALES_UPGRADE", "ROOT_ORDER", "ORDER", t0 + 5_000);
        parentOrderArrivingLater.setJourneyId(null);
        parentOrderArrivingLater.setParentEntityKey(null);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, insuranceCompanion),
                new TimedEvent(0, parentOrderArrivingLater)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        EntityMutation companionMutation = res.mutations.stream()
                .filter(m -> "INS-77301".equals(m.getEntityKey()))
                .findFirst().orElse(null);
        EntityMutation parentMutation = res.mutations.stream()
                .filter(m -> "ORD-99001".equals(m.getEntityKey()))
                .findFirst().orElse(null);

        assertNotNull(companionMutation, "Companion order mutation should be emitted");
        assertEquals("JRN-ORD-99001", companionMutation.getJourneyId(),
                "Companion order with TRIGGERED_BY_ORDER -> ORD-99001 must derive JRN-ORD-99001 even before parent arrives");
        assertNotNull(parentMutation, "Parent order mutation should be emitted");
        assertEquals("JRN-ORD-99001", parentMutation.getJourneyId(),
                "Parent order must share the exact same JRN-ORD-99001 journeyId");
    }

    @Test
    void zeroConfigDomainExceptionAutoCapturesDedupsAutoResolvesAndDetectsBoomerang() throws Exception {
        // Strip all failTriggers from the test bundle to prove zero per-milestone failure config is needed!
        String zeroFailConfigBundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "30m", "5m", "10m", "1h")
                .replaceAll("\"failTriggers\":\\s*\\[[^\\]]*\\]", "\"failTriggers\": []");
        long t0 = 1_760_000_500_000L;

        CanonicalEvent fraudFail1 = domainEvent("ORD-AUTO:ITM-1", "domain.fraud.events", "FRAUD_PROVIDER_FAILED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 2_000);
        fraudFail1.setDomain("FRAUD");
        fraudFail1.setDomainException(true);
        fraudFail1.setExceptionSource("DOMAIN_EXCEPTION");
        fraudFail1.setErrorCode("ERR_FRAUD_503");

        // Duplicate while active -> must dedup in place (no duplicate falloutId, no second alert)
        CanonicalEvent fraudFailDup = domainEvent("ORD-AUTO:ITM-1", "domain.fraud.events", "FRAUD_PROVIDER_FAILED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 3_000);
        fraudFailDup.setDomain("FRAUD");
        fraudFailDup.setDomainException(true);
        fraudFailDup.setExceptionSource("DOMAIN_EXCEPTION");
        fraudFailDup.setErrorCode("ERR_FRAUD_503");

        // Workflow advances to S3 -> S2 domain exception auto-resolves with exact MTTR
        CanonicalEvent payStart = domainEvent("ORD-AUTO:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 12_000);
        payStart.setDomain("PAYMENT");

        // Same Fraud failure recurs AFTER auto-recovery -> must trigger Case A Boomerang!
        CanonicalEvent fraudFailBoomerang = domainEvent("ORD-AUTO:ITM-1", "domain.fraud.events", "FRAUD_PROVIDER_FAILED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 20_000);
        fraudFailBoomerang.setDomain("FRAUD");
        fraudFailBoomerang.setDomainException(true);
        fraudFailBoomerang.setExceptionSource("DOMAIN_EXCEPTION");
        fraudFailBoomerang.setErrorCode("ERR_FRAUD_503");

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-AUTO:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-AUTO:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                new TimedEvent(0, fraudFail1),
                new TimedEvent(0, fraudFailDup),
                new TimedEvent(0, payStart),
                new TimedEvent(0, fraudFailBoomerang)
        );

        RunResult res = runMiniCluster(zeroFailConfigBundle, Collections.emptyList(), events);

        List<EntityMutation> falloutUpdates = res.mutations.stream()
                .filter(EntityMutation::isHasFalloutUpdate)
                .toList();
        // 1) open EXC-ORD-AUTO:ITM-1-1, 2) deduped update (same id, no alert), 3) auto-resolved, 4) boomerang EXC-ORD-AUTO:ITM-1-2
        assertEquals(4, falloutUpdates.size());

        EntityMutation firstOpen = falloutUpdates.get(0);
        assertEquals("EXC-ORD-AUTO:ITM-1-1", firstOpen.getFalloutId());
        assertEquals("S2", firstOpen.getMilestoneId(), "Domain-aware attribution must pin FRAUD failure to S2");
        assertEquals("DOMAIN_EXCEPTION", firstOpen.getFalloutSource());
        assertEquals("OPEN", firstOpen.getFalloutStatus());
        assertTrue(firstOpen.isHasJeopardyAlert());
        assertFalse(firstOpen.isRepeatFallout());

        EntityMutation deduped = falloutUpdates.get(1);
        assertEquals("EXC-ORD-AUTO:ITM-1-1", deduped.getFalloutId(), "Duplicate active domain exception must dedup to same falloutId");
        assertFalse(deduped.isHasJeopardyAlert(), "Deduped duplicate must not fire a second alert");

        EntityMutation autoResolved = falloutUpdates.get(2);
        assertEquals("EXC-ORD-AUTO:ITM-1-1", autoResolved.getFalloutId());
        assertEquals("RESOLVED", autoResolved.getFalloutStatus());
        assertEquals("AUTO_RECOVERED", autoResolved.getResolutionAction());
        assertEquals(10_000L, autoResolved.getFalloutMttrMs());

        EntityMutation boomerang = falloutUpdates.get(3);
        assertEquals("EXC-ORD-AUTO:ITM-1-2", boomerang.getFalloutId());
        assertTrue(boomerang.isRepeatFallout(), "Recurrence after auto-recovery must be flagged as Repeat/Boomerang");
        assertEquals(2, boomerang.getFalloutOccurrenceCount());
        assertEquals("EXC-ORD-AUTO:ITM-1-1", boomerang.getPreviousFalloutId());
        assertEquals("REPEAT_FALLOUT_BOOMERANG", boomerang.getAlertReasonCode());
        assertTrue(boomerang.isHasJeopardyAlert());
    }

    @Test
    void domainExceptionCoalescesIntoFlowableFalloutBpmnWithoutDoubleCountOrFalseBoomerang() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "30m", "5m", "10m", "1h");
        long t0 = 1_760_000_600_000L;

        CanonicalEvent payDomainFail = domainEvent("ORD-COAL:ITM-1", "domain.payment.events", "PAYMENT_AUTH_DECLINED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 2_000);
        payDomainFail.setDomain("PAYMENT");
        payDomainFail.setDomainException(true);
        payDomainFail.setExceptionSource("DOMAIN_EXCEPTION");
        payDomainFail.setErrorCode("ERR_PAY_GATEWAY_503");

        CanonicalEvent bpmnFalloutOpen = new CanonicalEvent();
        bpmnFalloutOpen.setEventId("ev-flt-coal-open");
        bpmnFalloutOpen.setEntityKey("ORD-COAL:ITM-1");
        bpmnFalloutOpen.setEntityLevel("ORDER_ITEM");
        bpmnFalloutOpen.setSourceTopic("flowable.fallout.events");
        bpmnFalloutOpen.setDomain("FALLOUT");
        bpmnFalloutOpen.setEventType("FALLOUT_OPENED");
        bpmnFalloutOpen.setFalloutOverlay(true);
        bpmnFalloutOpen.setExceptionSource("FALLOUT_BPMN");
        bpmnFalloutOpen.setFalloutId("F-COAL-9950");
        bpmnFalloutOpen.setFalloutStatus("OPEN");
        bpmnFalloutOpen.setFailedTemplateId("TMPL_PAYMENT_AUTH");
        bpmnFalloutOpen.setErrorCode("ERR_PAY_GATEWAY_503");
        bpmnFalloutOpen.setAssignedQueue("PAYMENT_OPS");
        bpmnFalloutOpen.setEventTimeMs(t0 + 5_000);

        CanonicalEvent bpmnFalloutResolve = new CanonicalEvent();
        bpmnFalloutResolve.setEventId("ev-flt-coal-res");
        bpmnFalloutResolve.setEntityKey("ORD-COAL:ITM-1");
        bpmnFalloutResolve.setEntityLevel("ORDER_ITEM");
        bpmnFalloutResolve.setSourceTopic("flowable.fallout.events");
        bpmnFalloutResolve.setDomain("FALLOUT");
        bpmnFalloutResolve.setEventType("FALLOUT_RESOLVED");
        bpmnFalloutResolve.setFalloutOverlay(true);
        bpmnFalloutResolve.setExceptionSource("FALLOUT_BPMN");
        bpmnFalloutResolve.setFalloutId("F-COAL-9950");
        bpmnFalloutResolve.setFalloutStatus("RESOLVED");
        bpmnFalloutResolve.setFailedTemplateId("TMPL_PAYMENT_AUTH");
        bpmnFalloutResolve.setErrorCode("ERR_PAY_GATEWAY_503");
        bpmnFalloutResolve.setResolutionAction("RETRY_SUCCESS");
        bpmnFalloutResolve.setEventTimeMs(t0 + 12_000);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-COAL:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-COAL:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                new TimedEvent(0, payDomainFail),
                new TimedEvent(0, bpmnFalloutOpen),
                new TimedEvent(0, bpmnFalloutResolve)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> falloutUpdates = res.mutations.stream()
                .filter(EntityMutation::isHasFalloutUpdate)
                .toList();

        // 1) EXC-ORD-COAL:ITM-1-1 OPEN, 2) EXC-ORD-COAL:ITM-1-1 CANCELLED (COALESCED_TO_BPMN:F-COAL-9950),
        // 3) F-COAL-9950 OPEN (no duplicate alert, no false boomerang, openedAt=t0+2s), 4) F-COAL-9950 RESOLVED (MTTR=10s)
        assertEquals(4, falloutUpdates.size());

        EntityMutation coalescedClose = falloutUpdates.get(1);
        assertEquals("EXC-ORD-COAL:ITM-1-1", coalescedClose.getFalloutId());
        assertEquals("CANCELLED", coalescedClose.getFalloutStatus());
        assertEquals("COALESCED_TO_BPMN:F-COAL-9950", coalescedClose.getResolutionAction());
        assertEquals("FALLOUT_COALESCED", coalescedClose.getDeltaEventType());
        assertFalse(coalescedClose.isHasJeopardyAlert());

        EntityMutation promotedBpmn = falloutUpdates.get(2);
        assertEquals("F-COAL-9950", promotedBpmn.getFalloutId());
        assertEquals("FALLOUT_BPMN", promotedBpmn.getFalloutSource());
        assertEquals(Long.valueOf(t0 + 2_000), promotedBpmn.getFalloutOpenedAtMs(),
                "Promoted BPMN fallout must inherit earlier domain failure timestamp for true MTTR");
        assertFalse(promotedBpmn.isRepeatFallout(), "Coalescing must NEVER trigger a false boomerang");
        assertEquals(1, promotedBpmn.getFalloutOccurrenceCount());
        assertFalse(promotedBpmn.isHasJeopardyAlert(), "Coalesced BPMN must not double-page");
        assertEquals("1", promotedBpmn.getAttributes().get("total_fallout_count"),
                "Coalesced pair must count as 1 total fallout, not 2");

        EntityMutation resolvedBpmn = falloutUpdates.get(3);
        assertEquals("F-COAL-9950", resolvedBpmn.getFalloutId());
        assertEquals("RESOLVED", resolvedBpmn.getFalloutStatus());
        assertEquals(10_000L, resolvedBpmn.getFalloutMttrMs(),
                "True MTTR must span from initial domain exception (t0+2s) to BPMN resolve (t0+12s)");
    }

    @Test
    void lifecycleCancelClosesEntityCleanlyWithoutCreatingOperationalFallout() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "5m", "10m", "30m", "5m", "10m", "1h");
        long t0 = 1_760_000_700_000L;

        CanonicalEvent cancelEv = domainEvent("ORD-CXL:ITM-1", "domain.order.events", "ORDER_CANCELLED",
                "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 5_000);
        cancelEv.setLifecycleCancel(true);

        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-CXL:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-CXL:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 1_000)),
                new TimedEvent(0, cancelEv),
                TimedEvent.watermark(t0 + 60 * 60_000L)
        );

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        EntityMutation last = res.mutations.get(res.mutations.size() - 1);
        assertEquals("CANCELLED", last.getEntityStatus());
        assertFalse(last.isHasActiveFallout());
        assertTrue(res.mutations.stream().noneMatch(EntityMutation::isHasFalloutUpdate),
                "Entity cancellation must never create an operational fallout");
        assertTrue(res.mutations.stream().noneMatch(EntityMutation::isHasJeopardyAlert),
                "Cancelled entity must cancel all pending SLA timers and raise zero alerts");
    }

    // =========================================================================
    // Helpers & MiniCluster Runner
    // =========================================================================

    private static RunResult runMiniCluster(
            String initialBundle,
            List<TimedString> broadcastUpdates,
            List<TimedEvent> timedEvents) {
        return runMiniClusterWithGrace(
                initialBundle, broadcastUpdates, timedEvents, JourneyEngine.DEFAULT_POST_FALLOUT_GRACE_MS);
    }

    private static RunResult runMiniClusterWithGrace(
            String initialBundle,
            List<TimedString> broadcastUpdates,
            List<TimedEvent> timedEvents,
            long postFalloutGraceMs) {
        // Historical test timestamps: disable stale-alert suppression unless a test asks for it.
        return runMiniCluster(initialBundle, broadcastUpdates, timedEvents, postFalloutGraceMs, Long.MAX_VALUE);
    }

    private static RunResult runMiniCluster(
            String initialBundle,
            List<TimedString> broadcastUpdates,
            List<TimedEvent> timedEvents,
            long postFalloutGraceMs,
            long staleAlertThresholdMs) {
        return runEngine(initialBundle, broadcastUpdates, timedEvents, postFalloutGraceMs, staleAlertThresholdMs);
    }

    /**
     * In-memory equivalent of the former MiniCluster job (parallelism 1, keyed by entity key):
     * <ul>
     *   <li>events and bundles are merged by their cumulative delays (a bundle due at the same time goes first);</li>
     *   <li>{@code TimedEvent.watermark(ts)} fires every timer with deadline &lt;= ts, in deadline order, including
     *       timers registered while firing;</li>
     *   <li>the end of the event stream fires all remaining timers (Flink emits a final MAX watermark).</li>
     * </ul>
     * Wall-clock time is the real clock, as in the MiniCluster (it only affects stale-alert paging).
     */
    private static RunResult runEngine(
            String initialBundle,
            List<TimedString> broadcastUpdates,
            List<TimedEvent> timedEvents,
            long postFalloutGraceMs,
            long staleAlertThresholdMs) {
        JourneyEngine engine = new JourneyEngine(initialBundle, new OnnxEtaPredictor(null), postFalloutGraceMs, staleAlertThresholdMs);
        Map<String, JourneySnapshot> snapshots = new java.util.LinkedHashMap<>();
        List<EntityMutation> mutations = new ArrayList<>();
        List<CrossOrderSignal> signals = new ArrayList<>();

        List<long[]> order = new ArrayList<>(); // [time, kind (0 = bundle, 1 = event), index]
        long t = 0;
        for (int i = 0; i < broadcastUpdates.size(); i++) {
            t += broadcastUpdates.get(i).delayMs;
            order.add(new long[] {t, 0, i});
        }
        t = 0;
        for (int i = 0; i < timedEvents.size(); i++) {
            t += timedEvents.get(i).delayMs;
            order.add(new long[] {t, 1, i});
        }
        order.sort(java.util.Comparator.<long[]>comparingLong(o -> o[0]).thenComparingLong(o -> o[1]).thenComparingLong(o -> o[2]));

        for (long[] o : order) {
            if (o[1] == 0) {
                engine.updateBundle(broadcastUpdates.get((int) o[2]).value);
                continue;
            }
            TimedEvent te = timedEvents.get((int) o[2]);
            if (te.event != null) {
                JourneySnapshot snap = snapshots.computeIfAbsent(te.event.getEntityKey(), k -> new JourneySnapshot());
                EngineResult r = engine.onEvent(snap, te.event, System.currentTimeMillis());
                mutations.addAll(r.mutations());
                signals.addAll(r.signals());
            }
            if (te.watermark != null) {
                fireTimers(engine, snapshots, te.watermark, mutations, signals);
            }
        }
        fireTimers(engine, snapshots, Long.MAX_VALUE, mutations, signals);
        return new RunResult(mutations, signals);
    }

    private static void fireTimers(JourneyEngine engine, Map<String, JourneySnapshot> snapshots, long watermark,
                                   List<EntityMutation> mutations, List<CrossOrderSignal> signals) {
        for (int guard = 0; guard < 100_000; guard++) {
            String dueKey = null;
            long dueTs = Long.MAX_VALUE;
            for (Map.Entry<String, JourneySnapshot> e : snapshots.entrySet()) {
                if (e.getValue().timers().isEmpty()) {
                    continue;
                }
                long first = e.getValue().timers().view().firstKey();
                if (first <= watermark && first < dueTs) {
                    dueTs = first;
                    dueKey = e.getKey();
                }
            }
            if (dueKey == null) {
                return;
            }
            JourneySnapshot snap = snapshots.get(dueKey);
            EngineResult r = engine.onTimer(snap, dueTs, System.currentTimeMillis());
            // A fired timer is always consumed, even when the engine ignores it (as Flink's timer service does).
            snap.timers().remove(dueTs);
            mutations.addAll(r.mutations());
            signals.addAll(r.signals());
        }
        throw new IllegalStateException("timer loop did not settle");
    }

    private static class RunResult {
        final List<EntityMutation> mutations;
        final List<CrossOrderSignal> signals;

        RunResult(List<EntityMutation> mutations, List<CrossOrderSignal> signals) {
            this.mutations = mutations;
            this.signals = signals;
        }
    }

    private static class TimedEvent implements Serializable {
        private static final long serialVersionUID = 1L;
        final long delayMs;
        final CanonicalEvent event;
        final Long watermark;

        TimedEvent(long delayMs, CanonicalEvent event) {
            this(delayMs, event, null);
        }

        private TimedEvent(long delayMs, CanonicalEvent event, Long watermark) {
            this.delayMs = delayMs;
            this.event = event;
            this.watermark = watermark;
        }

        /** Advances event time: SLA timers with deadline <= ts fire. */
        static TimedEvent watermark(long ts) {
            return new TimedEvent(0, null, ts);
        }
    }

    private static class TimedString implements Serializable {
        private static final long serialVersionUID = 1L;
        final long delayMs;
        final String value;

        TimedString(long delayMs, String value) {
            this.delayMs = delayMs;
            this.value = value;
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/FR-045 a close event before the steps it depends on are done keeps the entity open with its SLA timers, and applies when the last of them completes")
    void earlyCloseEventDoesNotCloseEntityOrCancelTimers() throws Exception {
        // Fraud SLA: warn 2m, jeopardy 4m, breach 6m (event time)
        // as in the shipped workflows, the closing step depends on the steps before it
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h")
                .replace("{\"stepId\": \"S7\", \"useTemplate\": \"TMPL_ORDER_CLOSED\",",
                        "{\"stepId\": \"S7\", \"dependsOn\": [\"S2\", \"S3\", \"S4\", \"S5\", \"S6\"], \"useTemplate\": \"TMPL_ORDER_CLOSED\",");
        org.junit.jupiter.api.Assertions.assertTrue(bundle.contains("\"dependsOn\": [\"S2\""), "test bundle patched");
        long t0 = 1_760_000_900_000L;
        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                // the parent order reports completion while this item is still in its fraud check
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.order.events", "ORDER_COMPLETED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 30_000)),
                TimedEvent.watermark(t0 + 10 * 60_000L),
                new TimedEvent(1_000, domainEvent("ORD-EARLY:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 11 * 60_000L)),
                // the remaining steps finish later; the held-back close applies when the last one completes
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 12 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.payment.events", "PAYMENT_AUTH_CAPTURED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 12 * 60_000L + 20_000)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.fulfillment.events", "WAREHOUSE_PICK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 13 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.fulfillment.events", "SHIPMENT_DELIVERED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 14 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.provisioning.events", "ESIM_DOWNLOAD_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 15 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.provisioning.events", "ESIM_ACTIVATED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 16 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.billing.events", "BILLING_SYNC_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 17 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-EARLY:ITM-1", "domain.billing.events", "BILLING_SYNC_COMPLETED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 18 * 60_000L)));

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);

        List<EntityMutation> item = res.mutations.stream().filter(m -> "ORD-EARLY:ITM-1".equals(m.getEntityKey())).collect(Collectors.toList());
        List<EntityMutation> beforeBilling = item.stream().filter(m -> m.getLastEventTimeMs() < t0 + 18 * 60_000L).collect(Collectors.toList());
        assertTrue(beforeBilling.stream().noneMatch(m -> "COMPLETED".equals(m.getEntityStatus())),
                "the item stays open while S2..S6 are not all done");
        EntityMutation close = item.stream().filter(m -> "S7".equals(m.getMilestoneId()) && "COMPLETED".equals(m.getMilestoneStatus()))
                .findFirst().orElseThrow(() -> new AssertionError("the held-back close must apply once billing completes"));
        assertEquals("COMPLETED", close.getEntityStatus());
        assertEquals(Long.valueOf(t0 + 18 * 60_000L), close.getCompletedAtMs(),
                "closed when its last step (billing) completed, not when ORDER_COMPLETED arrived");
        assertTrue(item.stream().anyMatch(m -> "S2".equals(m.getMilestoneId()) && m.isHasJeopardyAlert() && "BREACHED".equals(m.getMilestoneStatus())),
                "the fraud check's SLA timers must still fire after the early close event");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/SC-005 a milestone completed after its deadline is breached and completed late, nobody paged, whether the completion or the breach timer comes first; an open one stays breached and open (004/FR-046)")
    void breachOutcomeIsKeptAndIndependentOfArrivalOrder() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_300_000L;
        List<TimedEvent> events = new java.util.ArrayList<>();
        for (String o : List.of("ORD-TIMER", "ORD-LATE", "ORD-OK", "ORD-OPEN")) {
            events.add(new TimedEvent(0, domainEvent(o + ":ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)));
            events.add(new TimedEvent(0, domainEvent(o + ":ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)));
        }
        // completions that arrive while the watermark is still before their deadline (t0+10+6m)
        events.add(new TimedEvent(0, domainEvent("ORD-LATE:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 8 * 60_000L)));
        events.add(new TimedEvent(0, domainEvent("ORD-OK:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 5 * 60_000L)));
        events.add(TimedEvent.watermark(t0 + 10 * 60_000L)); // ORD-TIMER and ORD-OPEN breach by their timers
        events.add(new TimedEvent(1_000, domainEvent("ORD-TIMER:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 11 * 60_000L)));
        events.add(TimedEvent.watermark(t0 + 30 * 60_000L));

        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);
        java.util.function.Function<String, List<EntityMutation>> s2 = o -> res.mutations.stream()
                .filter(m -> (o + ":ITM-1").equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId())).collect(Collectors.toList());
        long deadline = t0 + 10 + 6 * 60_000L;

        EntityMutation timerDone = last(s2.apply("ORD-TIMER"));
        assertEquals("COMPLETED", timerDone.getMilestoneStatus());
        assertTrue(timerDone.isMilestoneBreached(), "the breach stays after completion");
        assertEquals(Long.valueOf(deadline), timerDone.getBreachedAtMs());
        assertEquals(1, s2.apply("ORD-TIMER").stream().filter(EntityMutation::shouldPage).filter(m -> "BREACHED".equals(m.getMilestoneStatus())).count());

        List<EntityMutation> late = s2.apply("ORD-LATE");
        EntityMutation lateDone = last(late);
        assertEquals("COMPLETED", lateDone.getMilestoneStatus());
        assertTrue(lateDone.isMilestoneBreached(), "completed 2 minutes after the deadline: breached, though no timer fired");
        assertTrue(lateDone.isHasJeopardyAlert(), "recorded as a case for audit");
        assertEquals(JourneyEngine.REASON_COMPLETED_AFTER_BREACH, lateDone.getAlertReasonCode());
        assertTrue(late.stream().noneMatch(EntityMutation::shouldPage), "nobody is paged for work that is already done");
        assertTrue(late.stream().noneMatch(m -> "BREACHED".equals(m.getMilestoneStatus())), "the timer was cancelled by the completion");

        EntityMutation ok = last(s2.apply("ORD-OK"));
        assertTrue(!ok.isMilestoneBreached() && !ok.isHasJeopardyAlert(), "completed in time");

        EntityMutation open = last(s2.apply("ORD-OPEN"));
        assertEquals("BREACHED", open.getMilestoneStatus());
        assertTrue(open.isMilestoneBreached());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/FR-047 an earlier completion arriving after a later one moves the completion back without a second analytics row, and re-judges the breach")
    void movedBackCompletionWritesNoSecondRowAndClearsALateBreach() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_400_000L;
        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-MB:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-MB:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                // a lagging topic delivers the later completion (after the deadline) first, then the real, earlier one
                new TimedEvent(0, domainEvent("ORD-MB:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 8 * 60_000L)),
                new TimedEvent(0, domainEvent("ORD-MB:ITM-1", "domain.fraud.events", "FRAUD_CHECK_APPROVED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 3 * 60_000L)));
        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);
        List<EntityMutation> s2 = res.mutations.stream()
                .filter(m -> "ORD-MB:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId())).collect(Collectors.toList());
        assertEquals(1, s2.stream().filter(m -> m.isEmitTelemetry() && "COMPLETED".equals(m.getMilestoneStatus())).count(),
                "one completion row for one completion");
        EntityMutation fin = last(s2);
        assertEquals(Long.valueOf(t0 + 3 * 60_000L), fin.getCompletedAtMs());
        assertTrue(!fin.isMilestoneBreached(), "it really completed in time");
    }

    private static EntityMutation last(List<EntityMutation> ms) {
        assertTrue(!ms.isEmpty(), "no mutations");
        return ms.get(ms.size() - 1);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/FR-046 a breached milestone stays BREACHED when a fallout on it is resolved and when the post-fallout watchdog fires (the stall is still raised)")
    void breachSurvivesFalloutResolutionAndWatchdog() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_500_000L;
        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-FB:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-FB:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                TimedEvent.watermark(t0 + 10 * 60_000L), // breach at t0+10+6m
                new TimedEvent(500, EngineFixtures.falloutEvent("ORD-FB:ITM-1", "FLT-FB", "FALLOUT_OPENED", "OPEN", "TMPL_FRAUD_CHECK",
                        "FRAUD_API_DOWN", "FRAUD_L2", null, t0 + 11 * 60_000L)),
                new TimedEvent(0, EngineFixtures.falloutEvent("ORD-FB:ITM-1", "FLT-FB", "FALLOUT_RESOLVED", "RESOLVED", "TMPL_FRAUD_CHECK",
                        "FRAUD_API_DOWN", "FRAUD_L2", "RETRY_SUCCEEDED", t0 + 12 * 60_000L)),
                TimedEvent.watermark(t0 + 6 * 3_600_000L)); // past the post-fallout grace: the watchdog fires
        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);
        List<EntityMutation> s2 = res.mutations.stream()
                .filter(m -> "ORD-FB:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId())).collect(Collectors.toList());
        assertTrue(s2.stream().anyMatch(m -> "BREACHED".equals(m.getMilestoneStatus())), "it breached first");
        assertTrue(s2.stream().anyMatch(m -> "POST_FALLOUT_STALL".equals(m.getAlertReasonCode())), "the stall is still raised");
        EntityMutation fin = last(s2);
        assertEquals("BREACHED", fin.getMilestoneStatus(), "resolving a fallout does not undo a missed deadline");
        assertTrue(fin.isMilestoneBreached());
        assertTrue(s2.stream().filter(m -> !"BREACHED".equals(m.getMilestoneStatus()) && m.getStartedAtMs() != null
                && m.getAlertReasonCode() == null && m.isMilestoneBreached()).noneMatch(m -> "JEOPARDY".equals(m.getMilestoneStatus())),
                "never downgraded to JEOPARDY once breached");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/FR-048 a fallout is shown on the milestone being waited on: its own task's milestone only while open, else the step in progress; the reason is recorded")
    void falloutIsPlacedOnTheMilestoneBeingWaitedOn() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_600_000L;
        CanonicalEvent doneTask = EngineFixtures.falloutEvent("ORD-PL:ITM-1", "FLT-DONE", "FALLOUT_OPENED", "OPEN", "TMPL_ORDER_RECEIVED",
                "LATE_ORDER_FIX", "ORDER_L2", null, t0 + 20_000);
        CanonicalEvent unknownTask = EngineFixtures.falloutEvent("ORD-PL:ITM-1", "FLT-UNKNOWN", "FALLOUT_OPENED", "OPEN", null,
                "INVENTORY_DOWN", "FULFILMENT_L2", null, t0 + 30_000);
        unknownTask.setFailedActivityId("task_reserve_inventory");
        CanonicalEvent ownTask = EngineFixtures.falloutEvent("ORD-PL:ITM-1", "FLT-OWN", "FALLOUT_OPENED", "OPEN", "TMPL_FRAUD_CHECK",
                "FRAUD_API_DOWN", "FRAUD_L2", null, t0 + 40_000);
        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-PL:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-PL:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10_000)),
                new TimedEvent(0, doneTask), new TimedEvent(0, unknownTask), new TimedEvent(0, ownTask));
        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);
        java.util.function.Function<String, EntityMutation> fallout = id -> res.mutations.stream()
                .filter(m -> id.equals(m.getFalloutId())).findFirst().orElseThrow(() -> new AssertionError("no mutation for " + id));
        assertEquals("S2", fallout.apply("FLT-DONE").getMilestoneId(), "a failure in a task already completed is shown at the step being waited on");
        assertEquals(JourneyEngine.PLACED_WAITING, fallout.apply("FLT-DONE").getFalloutPlacedBy());
        assertEquals("S2", fallout.apply("FLT-UNKNOWN").getMilestoneId(), "a task that is no milestone is shown at the step being waited on");
        assertEquals("task_reserve_inventory", fallout.apply("FLT-UNKNOWN").getFailedActivityId(), "the failed task is kept");
        assertEquals(JourneyEngine.PLACED_TASK_MATCH, fallout.apply("FLT-OWN").getFalloutPlacedBy());
        assertEquals("S2", fallout.apply("FLT-OWN").getMilestoneId());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("004/FR-049 a warning that passes while the milestone is in fallout is kept: resolving the fallout returns it to at risk, not on track")
    void atRiskSurvivesAFallout() throws Exception {
        String bundle = buildTestBundle(1, "Identity & Device Fraud Check", "2m", "4m", "6m", "5m", "10m", "1h");
        long t0 = 1_760_000_700_000L;
        List<TimedEvent> events = Arrays.asList(
                new TimedEvent(0, domainEvent("ORD-AR:ITM-1", "domain.order.events", "ORDER_SUBMITTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0)),
                new TimedEvent(0, domainEvent("ORD-AR:ITM-1", "domain.fraud.events", "FRAUD_CHECK_STARTED", "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", t0 + 10)),
                new TimedEvent(0, EngineFixtures.falloutEvent("ORD-AR:ITM-1", "FLT-AR", "FALLOUT_OPENED", "OPEN", "TMPL_FRAUD_CHECK",
                        "FRAUD_API_DOWN", "FRAUD_L2", null, t0 + 60_000L)),
                TimedEvent.watermark(t0 + 3 * 60_000L), // the 2 min warning passes while in fallout
                new TimedEvent(500, EngineFixtures.falloutEvent("ORD-AR:ITM-1", "FLT-AR", "FALLOUT_RESOLVED", "RESOLVED", "TMPL_FRAUD_CHECK",
                        "FRAUD_API_DOWN", "FRAUD_L2", "RETRY_SUCCEEDED", t0 + 3 * 60_000L + 30_000L)));
        RunResult res = runMiniCluster(bundle, Collections.emptyList(), events);
        List<EntityMutation> s2 = res.mutations.stream()
                .filter(m -> "ORD-AR:ITM-1".equals(m.getEntityKey()) && "S2".equals(m.getMilestoneId())).collect(Collectors.toList());
        assertTrue(s2.stream().anyMatch(m -> "IN_FALLOUT".equals(m.getMilestoneStatus())), "it was in fallout");
        EntityMutation resolved = s2.stream().filter(m -> "FLT-AR".equals(m.getFalloutId()) && "RESOLVED".equals(m.getFalloutStatus()))
                .findFirst().orElseThrow(() -> new AssertionError("no resolve mutation"));
        assertEquals("WARNING", resolved.getMilestoneStatus(), "the warning that passed during the fallout is not lost");
    }
}
