package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.BlueprintSpec;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.CrossOrderPolicySpec;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.StepSpec;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.TemplateSpec;
import com.jeopardy.engine.core.engine.EntityState.FalloutState;
import com.jeopardy.engine.core.engine.EntityState.MilestoneState;
import com.jeopardy.engine.core.engine.OnnxEtaPredictor.EtaPrediction;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.core.model.JourneyRoles;
import com.jeopardy.engine.core.model.RelatedLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The journey engine: milestone DAG, fallout overlay, cross-order SLA signals, ETA scoring and event-time SLA timers
 * for one tracked entity at a time (spec 002, FR-005..FR-009).
 *
 * <p>Ported from the Flink Stage 3 operator with the same method bodies. Flink's keyed state, timer service, collector
 * and config broadcast are replaced by plain inputs and outputs: the caller passes a {@link JourneySnapshot} (state +
 * timers) and gets an {@link EngineResult}. There is no I/O on the processing path and no clock read for SLA logic;
 * wall-clock time is a parameter used only for the stale-alert paging rule. Live processing (spec 004) and replay
 * (spec 006) call the same methods, so a replay produces exactly what live processing would.
 *
 * <p>One instance per thread: an instance is not safe for concurrent calls.
 */
public final class JourneyEngine {
    private static final Logger LOG = LoggerFactory.getLogger(JourneyEngine.class);

    public static final String ACTIVE_BUNDLE_KEY = "active-bundle";
    public static final String EVENT_CROSS_ORDER_PAUSE = "CROSS_ORDER_PAUSE_SLA";
    public static final String EVENT_CROSS_ORDER_RESUME = "CROSS_ORDER_RESUME_SLA";
    public static final String EVENT_CROSS_ORDER_CANCEL = "CROSS_ORDER_CANCEL_ENTITY";
    public static final long DEFAULT_POST_FALLOUT_GRACE_MS = 15L * 60L * 1000L;
    /** Alerts detected later than this after the fact are recorded but not paged. */
    public static final long DEFAULT_STALE_ALERT_THRESHOLD_MS = 30L * 60L * 1000L;
    public static final String ATTR_ALERT_PAGING_SUPPRESSED = "alert_paging_suppressed";

    private static final Set<String> PARENT_LINK_TYPES = Set.of(
            "TRIGGERED_BY_ORDER",
            "TRIGGERED_BY_ITEM",
            "BUNDLED_FEATURE",
            "BUNDLED_LINE_ITEM",
            "CHANGE_ORDER_OF",
            "CHILD_WORK_ORDER",
            "CHILD_ITEM_OF");

    private final long postFalloutGraceMs;
    private final long staleAlertThresholdMs;
    private final OnnxEtaPredictor etaPredictor;
    private CompiledBlueprintRegistry cachedRegistry;
    private String lastBundleJson;

    // Bound to the snapshot of the current call only (see bind()).
    private EntityStateHolder entityState;
    private TimerTable activeTimersState;

    public JourneyEngine(String initialBundleJson) {
        this(initialBundleJson, new OnnxEtaPredictor(null), DEFAULT_POST_FALLOUT_GRACE_MS, DEFAULT_STALE_ALERT_THRESHOLD_MS);
    }

    /**
     * @param etaPredictor          ETA scorer (loads its model once, at construction, outside the processing path)
     * @param staleAlertThresholdMs alerts whose triggering moment is older than this relative to the supplied
     *                              wall-clock time are recorded but not paged; {@link Long#MAX_VALUE} always pages
     */
    public JourneyEngine(
            String initialBundleJson,
            OnnxEtaPredictor etaPredictor,
            long postFalloutGraceMs,
            long staleAlertThresholdMs) {
        this.etaPredictor = etaPredictor != null ? etaPredictor : new OnnxEtaPredictor(null);
        this.postFalloutGraceMs = postFalloutGraceMs > 0 ? postFalloutGraceMs : DEFAULT_POST_FALLOUT_GRACE_MS;
        this.staleAlertThresholdMs = staleAlertThresholdMs > 0 ? staleAlertThresholdMs : DEFAULT_STALE_ALERT_THRESHOLD_MS;
        this.cachedRegistry = CompiledBlueprintRegistry.parse(initialBundleJson);
        this.lastBundleJson = initialBundleJson;
    }

    /** Hot-reloads the workflow bundle. Entities already started stay pinned to their version. */
    public void updateBundle(String bundleJson) {
        if (bundleJson == null || bundleJson.isBlank()) {
            return;
        }
        refreshRegistry(bundleJson);
        LOG.info("Journey engine hot-reloaded config bundle v{}", cachedRegistry.getBundleVersion());
    }

    public CompiledBlueprintRegistry registry() {
        return cachedRegistry;
    }

    /** Applies one canonical event to the entity in {@code snapshot} (mutated in place). */
    public EngineResult onEvent(JourneySnapshot snapshot, CanonicalEvent event, long nowMs) {
        EngineContext ctx = bind(snapshot, nowMs);
        List<EntityMutation> out = new ArrayList<>();
        try {
            processElement(event, ctx, out::add);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("journey engine failed on event " + (event != null ? event.getEventId() : null), e);
        } finally {
            unbind(snapshot);
        }
        return ctx.result(out);
    }

    /** Fires the SLA timer at {@code timerTs} (event time) for the entity in {@code snapshot}. */
    public EngineResult onTimer(JourneySnapshot snapshot, long timerTs, long nowMs) {
        EngineContext ctx = bind(snapshot, nowMs);
        List<EntityMutation> out = new ArrayList<>();
        try {
            onTimer(timerTs, ctx, out::add);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("journey engine failed on timer " + timerTs, e);
        } finally {
            unbind(snapshot);
        }
        return ctx.result(out);
    }

    public void close() {
        etaPredictor.close();
    }

    private EngineContext bind(JourneySnapshot snapshot, long nowMs) {
        this.entityState = new EntityStateHolder(snapshot.state());
        this.activeTimersState = snapshot.timers();
        return new EngineContext(nowMs, entityState);
    }

    private void unbind(JourneySnapshot snapshot) {
        snapshot.setState(entityState.value());
        this.entityState = null;
        this.activeTimersState = null;
    }

    /** Stand-in for Flink's keyed ValueState of the current entity. */
    private static final class EntityStateHolder {
        private EntityState value;
        private boolean written;

        EntityStateHolder(EntityState initial) {
            this.value = initial;
        }

        EntityState value() {
            return value;
        }

        void update(EntityState v) {
            this.value = v;
            this.written = true;
        }
    }

    /** Per-call context: timers, wall clock for paging, and cross-order signal output. */
    private static final class EngineContext implements TimerService {
        private final long nowMs;
        private final EntityStateHolder holder;
        private final List<CrossOrderSignal> signals = new ArrayList<>();
        private final java.util.TreeSet<Long> registered = new java.util.TreeSet<>();
        private final java.util.TreeSet<Long> deleted = new java.util.TreeSet<>();

        EngineContext(long nowMs, EntityStateHolder holder) {
            this.nowMs = nowMs;
            this.holder = holder;
        }

        TimerService timerService() {
            return this;
        }

        void outputSignal(CrossOrderSignal signal) {
            signals.add(signal);
        }

        @Override
        public long currentProcessingTime() {
            return nowMs;
        }

        @Override
        public void registerEventTimeTimer(long timestampMs) {
            deleted.remove(timestampMs);
            registered.add(timestampMs);
        }

        @Override
        public void deleteEventTimeTimer(long timestampMs) {
            registered.remove(timestampMs);
            deleted.add(timestampMs);
        }

        EngineResult result(List<EntityMutation> out) {
            return new EngineResult(List.copyOf(out), List.copyOf(signals),
                    java.util.Collections.unmodifiableSortedSet(registered),
                    java.util.Collections.unmodifiableSortedSet(deleted), holder.written);
        }
    }

    private void processElement(
            CanonicalEvent event,
            EngineContext ctx,
            Collector<EntityMutation> out) throws Exception {
        if (event == null || event.getEntityKey() == null || event.getEntityKey().isBlank()) {
            return;
        }

        CompiledBlueprintRegistry registry = currentRegistry(ctx);
        // Wall clock is used ONLY to decide whether an alert is too stale to page.
        // All SLA deadlines and durations are computed in event time.
        long nowProcTime = ctx.timerService().currentProcessingTime();
        long eventTimeMs = event.getEventTimeMs() > 0
                ? event.getEventTimeMs()
                : (event.getIngestTimeMs() > 0 ? event.getIngestTimeMs() : nowProcTime);
        out = new PagingPolicyCollector(out, eventTimeMs, nowProcTime, staleAlertThresholdMs);
        out = new JourneyRoleCollector(out, registry);

        // 1. Handle incoming Cross-Order SLA Clock Signals first
        if (isCrossOrderEvent(event.getEventType())) {
            handleCrossOrderSignalEvent(event, eventTimeMs, ctx.timerService(), out);
            return;
        }

        // 2. Load or initialize version-pinned EntityState
        EntityState state = entityState.value();
        boolean isNewEntity = (state == null);
        if (isNewEntity) {
            state = initializeEntityState(event, registry, eventTimeMs);
        } else {
            enrichExistingEntity(state, event, registry, eventTimeMs);
        }

        // 2.5 Branch 0: Adapter-classified Entity Lifecycle Cancellation (never an operational fallout)
        if (event.isLifecycleCancel()) {
            handleLifecycleCancel(state, event, eventTimeMs, ctx.timerService(), out);
            entityState.update(state);
            return;
        }

        // 3. Branch A: First-Class Fallout Management BPMN Overlay
        if (event.isFalloutOverlay()) {
            handleFalloutOverlay(state, event, registry, null, "FALLOUT_BPMN", eventTimeMs, ctx.timerService(), out);
            entityState.update(state);
            return;
        }

        // 3.5 Branch A2: Adapter Auto-Detected Domain Exception (Unified Fallout & Boomerang Pipeline - ADR-014)
        if (event.isDomainException()) {
            MilestoneState explicitTarget = findExplicitFailTriggerMilestone(state, event, registry);
            String source = firstNonBlank(event.getExceptionSource(), "DOMAIN_EXCEPTION");
            handleFalloutOverlay(state, event, registry, explicitTarget, source, eventTimeMs, ctx.timerService(), out);
            entityState.update(state);
            return;
        }

        // 4. Branch B: Blueprint Milestone DAG Evaluation
        BlueprintSpec pinnedBp = state.getPinnedBlueprint();
        List<EntityMutation> emitted = new ArrayList<>();
        boolean handledFailureOverride = false;

        if (pinnedBp != null) {
            for (StepSpec step : pinnedBp.getSteps()) {
                TemplateSpec tmpl = registry.getTemplate(step.getTemplateId());
                if (tmpl == null) {
                    continue;
                }
                MilestoneState ms = state.getMilestones().get(step.getStepId());
                if (ms == null) {
                    ms = createPendingMilestone(step);
                    state.getMilestones().put(step.getStepId(), ms);
                }

                boolean matchedFail = CompiledBlueprintRegistry.matchesAnyTrigger(tmpl.getFailTriggers(), event);
                boolean matchedStart = CompiledBlueprintRegistry.matchesAnyTrigger(tmpl.getStartTriggers(), event);
                boolean matchedComplete = CompiledBlueprintRegistry.matchesAnyTrigger(tmpl.getCompleteTriggers(), event);

                if (!matchedFail && !matchedStart && !matchedComplete) {
                    continue;
                }

                // A closing step closes the entity only once every step it depends on is done (spec 004, FR-045):
                // a parent's close event (e.g. the sales order's ORDER_COMPLETED reaching a 60-day trade-in) must not
                // close it early and cancel its SLA timers. The request is kept on the entity for visibility.
                if (step.isTerminalMilestone() && (matchedStart || matchedComplete)
                        && !"COMPLETED".equals(ms.getStatus()) && !dependenciesDone(pinnedBp, state, step)) {
                    // Remembered, not dropped: topics lag each other (e.g. Flowable's PROCESS_COMPLETED before billing's
                    // sync), so the close is applied once the last step it depends on completes.
                    state.getAttributes().put(PENDING_CLOSE_EVENT, firstNonBlank(event.getEventType(), "CLOSE"));
                    String prev = state.getAttributes().get(PENDING_CLOSE_AT);
                    long at = prev == null ? eventTimeMs : Math.min(Long.parseLong(prev), eventTimeMs); // the first close request counts
                    state.getAttributes().put(PENDING_CLOSE_AT, Long.toString(at));
                    continue;
                }

                // Optional per-milestone failTrigger override -> routes through the SAME unified Fallout/Boomerang engine!
                if (matchedFail && !"COMPLETED".equals(ms.getStatus())) {
                    handleFalloutOverlay(
                            state, event, registry, ms, "MILESTONE_OVERRIDE", eventTimeMs, ctx.timerService(), out);
                    handledFailureOverride = true;
                    if (!matchedStart && !matchedComplete) {
                        continue;
                    }
                }

                boolean changed = false;
                boolean emitTelemetry = false;
                boolean lateBreach = false;

                // Start trigger -> PENDING -> IN_PROGRESS (idempotent: never regress COMPLETED)
                if (matchedStart && "PENDING".equals(ms.getStatus())) {
                    ms.setStatus("IN_PROGRESS");
                    ms.setStartedAtMs(eventTimeMs);
                    ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), eventTimeMs));

                    EtaPrediction prediction = etaPredictor.predict(
                            step.getEffectiveSla(),
                            state.getAttributes(),
                            ms.getRetryCount(),
                            eventTimeMs);
                    ms.setHardMinMs(step.getEffectiveSla().getHardMinMs());
                    ms.setHardMaxMs(step.getEffectiveSla().getHardMaxMs());
                    ms.setPredictedP50AtMs(eventTimeMs + prediction.getP50Ms());
                    ms.setPredictedP90AtMs(eventTimeMs + prediction.getP90Ms());
                    ms.setBreachProbability(Math.max(ms.getBreachProbability(), prediction.getBreachProb()));

                    state.setPredictedP50AtMs(ms.getPredictedP50AtMs());
                    state.setPredictedP90AtMs(ms.getPredictedP90AtMs());

                    // Event-time SLA deadlines anchored at the business start time (not when Flink saw it),
                    // so consumer lag, backlog catch-up and replays never shift a deadline.
                    // Skip timers if this same event also completes the milestone.
                    if (!matchedComplete) {
                        registerMilestoneTimers(ms, eventTimeMs, prediction, ctx.timerService());
                    } else {
                        setDeadlines(ms, eventTimeMs, prediction);
                    }
                    markForwardProgressAfterFallout(state, eventTimeMs, ctx.timerService());
                    autoResolveDomainExceptions(state, ms, false, eventTimeMs, out);
                    changed = true;
                } else if (matchedStart
                        && ms.getStartedAtMs() != null
                        && eventTimeMs < ms.getStartedAtMs()
                        && !"CANCELLED".equals(ms.getStatus())
                        && !"SKIPPED".equals(ms.getStatus())) {
                    // Out-of-order: the real start arrived after a later event (complete or fail) already
                    // anchored the milestone. Move the start back and recompute duration / deadlines.
                    rebaseStartTime(ms, step, state, eventTimeMs, ctx.timerService());
                    emitTelemetry = "COMPLETED".equals(ms.getStatus());
                    changed = true;
                }

                // Complete trigger -> COMPLETED (idempotent, Event-Time duration math, O(1) timer cancellation)
                if (matchedComplete && !"COMPLETED".equals(ms.getStatus())) {
                    if (ms.getStartedAtMs() == null) {
                        ms.setStartedAtMs(eventTimeMs);
                    }
                    if (ms.getPausedAtMs() != null) {
                        ms.setPausedDurationMs(
                                ms.getPausedDurationMs() + Math.max(0L, eventTimeMs - ms.getPausedAtMs()));
                        ms.setPausedAtMs(null);
                    }
                    ms.setCompletedAtMs(eventTimeMs);
                    ms.setStatus("COMPLETED");
                    lateBreach = settleOutcome(ms);
                    if (lateBreach) {
                        ensureCaseId(state, ms, eventTimeMs);
                    }
                    long durationMs = Math.max(
                            0L,
                            eventTimeMs - ms.getStartedAtMs() - ms.getPausedDurationMs());
                    ms.setDurationMs(durationMs);
                    ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), eventTimeMs));

                    cancelMilestoneTimers(ms, ctx.timerService());
                    markForwardProgressAfterFallout(state, eventTimeMs, ctx.timerService());
                    autoResolveDomainExceptions(state, ms, true, eventTimeMs, out);

                    if (ms.isTerminalMilestone()) {
                        state.setEntityStatus("COMPLETED");
                        state.setClosedAtMs(eventTimeMs);
                        cancelAllEntityTimers(state, ctx.timerService());
                    }
                    changed = true;
                    emitTelemetry = true;
                } else if (matchedComplete && "COMPLETED".equals(ms.getStatus()) && ms.getCompletedAtMs() != null
                        && eventTimeMs < ms.getCompletedAtMs()) {
                    // Out-of-order: an earlier completion arrived after a later one (topics lag each other). Move the
                    // completion back, never before the start nor, for a closing step, before its dependencies finished.
                    long at = Math.max(eventTimeMs, ms.getStartedAtMs() == null ? eventTimeMs : ms.getStartedAtMs());
                    if (ms.isTerminalMilestone()) {
                        at = Math.max(at, latestDependencyCompletion(pinnedBp, state, step));
                    }
                    if (at < ms.getCompletedAtMs()) {
                        ms.setCompletedAtMs(at);
                        ms.setDurationMs(Math.max(0L, at - (ms.getStartedAtMs() == null ? at : ms.getStartedAtMs())
                                - ms.getPausedDurationMs()));
                        if (ms.isTerminalMilestone() && "COMPLETED".equals(state.getEntityStatus())) {
                            state.setClosedAtMs(at);
                        }
                        settleOutcome(ms); // earlier completion: can only clear a breach, never add one
                        changed = true;
                        // 004/FR-047: the completion was already written to analytics; a second row would count it twice
                        emitTelemetry = false;
                    }
                }

                if (changed) {
                    recomputeEntityRollup(state);
                    EntityMutation mutation = buildMutation(
                            state,
                            ms,
                            emitTelemetry,
                            lateBreach,
                            lateBreach ? REASON_COMPLETED_AFTER_BREACH : null,
                            lateBreach ? completedLateMessage(ms) : null,
                            "MILESTONE_UPDATED",
                            event.getRelatedLinks());
                    if (lateBreach) {
                        mutation.setAlertPagingSuppressed(true); // recorded and audited; the work is done, nobody is paged
                    }
                    emitted.add(mutation);
                }
            }
        }

        // 4.5 A close that arrived before the steps it depends on: apply it now that they are done (spec 004, FR-045)
        if (pinnedBp != null && state.getAttributes().containsKey(PENDING_CLOSE_AT) && !"COMPLETED".equals(state.getEntityStatus())
                && !"CANCELLED".equals(state.getEntityStatus())) {
            EntityMutation closed = applyPendingClose(pinnedBp, state, event, ctx);
            if (closed != null) {
                emitted.add(closed);
            }
        }

        // 5. Cross-Order Policy Emission (e.g., SUPP_PAYMENT_UPDATE pausing/resuming parent order SLA clock)
        CrossOrderSignal emittedSignal = evaluateCrossOrderPolicies(state, eventTimeMs, ctx);

        // 6. Emit mutations (or baseline entity snapshot if new/updated without matching step)
        if (emitted.isEmpty() && !handledFailureOverride) {
            recomputeEntityRollup(state);
            EntityMutation snapshot = buildMutation(
                    state,
                    null,
                    false,
                    false,
                    null,
                    null,
                    isNewEntity ? "ENTITY_CREATED" : "ENTITY_UPDATED",
                    event.getRelatedLinks());
            if (emittedSignal != null) {
                snapshot.setCrossOrderSignal(emittedSignal);
            }
            out.collect(snapshot);
        } else if (!emitted.isEmpty()) {
            if (emittedSignal != null) {
                emitted.get(emitted.size() - 1).setCrossOrderSignal(emittedSignal);
            }
            for (EntityMutation m : emitted) {
                out.collect(m);
            }
        }

        entityState.update(state);
    }

    private void onTimer(
            long timestamp,
            EngineContext ctx,
            Collector<EntityMutation> out) throws Exception {
        // `timestamp` is the event-time SLA deadline; page only if we are detecting it reasonably close to real time.
        out = new PagingPolicyCollector(
                out, timestamp, ctx.timerService().currentProcessingTime(), staleAlertThresholdMs);
        out = new JourneyRoleCollector(out, currentRegistry(ctx));
        String rawEntries = activeTimersState.get(timestamp);
        if (rawEntries == null || rawEntries.isBlank()) {
            return;
        }
        activeTimersState.remove(timestamp);

        EntityState state = entityState.value();
        if (state == null
                || "COMPLETED".equals(state.getEntityStatus())
                || "CANCELLED".equals(state.getEntityStatus())) {
            return;
        }

        boolean stateModified = false;
        String[] entries = rawEntries.split(",");
        for (String entry : entries) {
            int sep = entry.indexOf(':');
            if (sep <= 0 || sep >= entry.length() - 1) {
                continue;
            }
            String level = entry.substring(0, sep);
            String stepId = entry.substring(sep + 1);
            MilestoneState ms = state.getMilestones().get(stepId);
            if (ms == null) {
                continue;
            }
            // Skip completed, cancelled, skipped, or paused milestones
            if ("COMPLETED".equals(ms.getStatus())
                    || "CANCELLED".equals(ms.getStatus())
                    || "SKIPPED".equals(ms.getStatus())
                    || "PAUSED".equals(ms.getStatus())) {
                continue;
            }

            boolean escalated = false;
            String reasonCode = null;
            String alertMsg = null;

            if ("WARN".equals(level) && Long.valueOf(timestamp).equals(ms.getWarningTimerTs())) {
                ms.setWarningTimerTs(null);
                if (ms.getRiskLevel() == null) {
                    ms.setRiskLevel("WARNING"); // 004/FR-049: also while in fallout, so health survives it
                    stateModified = true;
                }
                if ("IN_PROGRESS".equals(ms.getStatus())) {
                    ms.setStatus("WARNING");
                    ms.setBreachProbability(Math.max(0.55, ms.getBreachProbability()));
                    reasonCode = "SLA_WARNING";
                    alertMsg = "Milestone '" + ms.getDisplayName() + "' crossed SLA WARNING threshold";
                    escalated = true;
                }
            } else if ("JEOPARDY".equals(level) && Long.valueOf(timestamp).equals(ms.getJeopardyTimerTs())) {
                ms.setJeopardyTimerTs(null);
                if (!"JEOPARDY".equals(ms.getRiskLevel())) {
                    ms.setRiskLevel("JEOPARDY"); // 004/FR-049
                    stateModified = true;
                }
                if ("IN_PROGRESS".equals(ms.getStatus()) || "WARNING".equals(ms.getStatus())) {
                    ms.setStatus("JEOPARDY");
                    ms.setBreachProbability(Math.max(0.85, ms.getBreachProbability()));
                    reasonCode = "SLA_JEOPARDY";
                    alertMsg = "Milestone '" + ms.getDisplayName() + "' crossed SLA JEOPARDY threshold";
                    escalated = true;
                }
            } else if ("BREACH".equals(level) && Long.valueOf(timestamp).equals(ms.getBreachTimerTs())) {
                ms.setBreachTimerTs(null);
                if (!"BREACHED".equals(ms.getStatus())) {
                    ms.setStatus("BREACHED");
                    ms.setBreached(true);
                    ms.setBreachedAtMs(ms.getSlaBreachAtMs() != null ? ms.getSlaBreachAtMs() : timestamp);
                    ms.setBreachProbability(1.0);
                    reasonCode = "SLA_BREACHED";
                    alertMsg = "Milestone '" + ms.getDisplayName() + "' BREACHED hardMax SLA threshold";
                    escalated = true;
                }
            } else if ("POST_FALLOUT".equals(level) && Long.valueOf(timestamp).equals(ms.getPostFalloutWatchdogTs())) {
                ms.setPostFalloutWatchdogTs(null);
                if (!state.isHasActiveFallout()
                        && !"COMPLETED".equals(ms.getStatus())
                        && !"CANCELLED".equals(ms.getStatus())
                        && !"SKIPPED".equals(ms.getStatus())) {
                    if (!isBreached(ms)) { // already breached: keep BREACHED, still raise the stall
                        ms.setStatus("JEOPARDY");
                    }
                    ms.setLastErrorCode("POST_FALLOUT_STALL");
                    ms.setBreachProbability(Math.max(0.95, ms.getBreachProbability()));
                    state.getAttributes().put("fallout_recovery_state", "STALLED");
                    reasonCode = "POST_FALLOUT_STALL";
                    alertMsg = "Fallout BPMN resolved, but milestone '" + ms.getDisplayName()
                            + "' received no forward progress within recovery grace window";
                    escalated = true;
                }
            }

            if (escalated) {
                long alertTimeMs = Math.max(state.getLastEventTimeMs(), timestamp);
                ms.setLastEventTimeMs(alertTimeMs);
                state.setLastEventTimeMs(alertTimeMs);
                ensureCaseId(state, ms, alertTimeMs);
                recomputeEntityRollup(state);
                EntityMutation mutation = buildMutation(
                        state,
                        ms,
                        true,
                        true,
                        reasonCode,
                        alertMsg,
                        "JEOPARDY_ALERT",
                        null);
                out.collect(mutation);
                stateModified = true;
            }
        }

        if (stateModified) {
            entityState.update(state);
        }
    }

    // =========================================================================
    // Entity Initialization & Enrichment (with Version Pinning)
    // =========================================================================

    private EntityState initializeEntityState(
            CanonicalEvent event,
            CompiledBlueprintRegistry registry,
            long eventTimeMs) {
        EntityState state = new EntityState();
        state.setEntityKey(event.getEntityKey());
        state.setCreatedAtMs(eventTimeMs);
        state.setLastEventTimeMs(eventTimeMs);
        state.setEntityLevel(normalizeEntityLevel(event.getEntityLevel(), event.getSemanticLevel()));
        state.setSemanticLevel(firstNonBlank(event.getSemanticLevel(), state.getEntityLevel()));
        state.setOrderType(firstNonBlank(event.getOrderType(), "UNKNOWN"));
        state.setItemType(event.getItemType());
        state.setParentEntityKey(event.getParentEntityKey());
        state.setCustomerId(event.getCustomerId());
        state.setSubscriberId(event.getSubscriberId());
        state.setAccountType(event.getAccountType());
        state.setChannel(event.getChannel());
        state.setRegion(event.getRegion());
        state.setJourneyId(firstNonBlank(event.getJourneyId(), deriveJourneyId(event)));
        state.setEntityStatus("IN_PROGRESS");
        state.setJeopardySeverity("NONE");

        BlueprintSpec bp = registry.resolveBlueprint(
                event.getOrderType(),
                event.getItemType(),
                state.getEntityLevel(),
                state.getSemanticLevel());
        if (bp != null) {
            // Pin blueprintId, blueprintVersion, and immutable BlueprintSpec at creation time!
            state.setBlueprintId(bp.getBlueprintId());
            state.setBlueprintVersion(bp.getVersion());
            state.setPinnedBlueprint(bp);
            for (StepSpec step : bp.getSteps()) {
                state.getMilestones().put(step.getStepId(), createPendingMilestone(step));
            }
        }

        String family = registry.resolveOrderFamily(state.getOrderType());
        if ("UNKNOWN".equals(family) && bp != null && bp.getOrderFamily() != null) {
            family = bp.getOrderFamily();
        }
        state.setOrderFamily(family);

        mergeAttributesAndLinks(state, event);
        return state;
    }

    private void enrichExistingEntity(
            EntityState state,
            CanonicalEvent event,
            CompiledBlueprintRegistry registry,
            long eventTimeMs) {
        state.setLastEventTimeMs(Math.max(state.getLastEventTimeMs(), eventTimeMs));
        if (isBlank(state.getCustomerId()) && !isBlank(event.getCustomerId())) {
            state.setCustomerId(event.getCustomerId());
        }
        if (isBlank(state.getSubscriberId()) && !isBlank(event.getSubscriberId())) {
            state.setSubscriberId(event.getSubscriberId());
        }
        if (isBlank(state.getParentEntityKey()) && !isBlank(event.getParentEntityKey())) {
            state.setParentEntityKey(event.getParentEntityKey());
        }
        if (isBlank(state.getRegion()) && !isBlank(event.getRegion())) {
            state.setRegion(event.getRegion());
        }
        if (isBlank(state.getChannel()) && !isBlank(event.getChannel())) {
            state.setChannel(event.getChannel());
        }
        if (isBlank(state.getAccountType()) && !isBlank(event.getAccountType())) {
            state.setAccountType(event.getAccountType());
        }
        String selfRoot = extractRootOrderId(state.getEntityKey());
        String selfDerivedJourney = !isBlank(selfRoot) ? "JRN-" + selfRoot : null;
        boolean hasOnlySelfJourney = isBlank(state.getJourneyId())
                || state.getJourneyId().equals(selfRoot)
                || state.getJourneyId().equals(selfDerivedJourney);

        if (!isBlank(event.getJourneyId()) && hasOnlySelfJourney) {
            state.setJourneyId(event.getJourneyId());
        } else {
            String parentLinkedJourney = deriveParentLinkJourneyId(event);
            if (!isBlank(parentLinkedJourney) && hasOnlySelfJourney) {
                state.setJourneyId(parentLinkedJourney);
            } else if (isBlank(state.getJourneyId()) && !isBlank(event.getParentEntityKey())) {
                String parentRoot = extractRootOrderId(event.getParentEntityKey().trim());
                if (!isBlank(parentRoot)) {
                    state.setJourneyId(parentRoot.startsWith("JRN-") ? parentRoot : "JRN-" + parentRoot);
                }
            }
        }
        if (("UNKNOWN".equals(state.getOrderType()) || isBlank(state.getOrderType()))
                && !isBlank(event.getOrderType())) {
            state.setOrderType(event.getOrderType());
            if ("UNKNOWN".equals(state.getOrderFamily())) {
                state.setOrderFamily(registry.resolveOrderFamily(event.getOrderType()));
            }
        }
        if (isBlank(state.getItemType()) && !isBlank(event.getItemType())) {
            state.setItemType(event.getItemType());
        }
        // Only bind a blueprint if none was pinned yet (e.g. out-of-order sub-event arrived before Order Submitted).
        // NEVER overwrite an already pinned blueprintId / blueprintVersion!
        if (state.getPinnedBlueprint() == null) {
            BlueprintSpec bp = registry.resolveBlueprint(
                    state.getOrderType(),
                    state.getItemType(),
                    state.getEntityLevel(),
                    state.getSemanticLevel());
            if (bp != null) {
                state.setBlueprintId(bp.getBlueprintId());
                state.setBlueprintVersion(bp.getVersion());
                state.setPinnedBlueprint(bp);
                for (StepSpec step : bp.getSteps()) {
                    state.getMilestones().putIfAbsent(step.getStepId(), createPendingMilestone(step));
                }
                if ("UNKNOWN".equals(state.getOrderFamily()) && bp.getOrderFamily() != null) {
                    state.setOrderFamily(bp.getOrderFamily());
                }
            }
        }
        mergeAttributesAndLinks(state, event);
    }

    private static void mergeAttributesAndLinks(EntityState state, CanonicalEvent event) {
        if (event.getDimensions() != null && !event.getDimensions().isEmpty()) {
            for (Map.Entry<String, String> e : event.getDimensions().entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isBlank()) {
                    state.getAttributes().put(e.getKey(), e.getValue());
                }
            }
        }
        if (event.getRelatedLinks() != null && !event.getRelatedLinks().isEmpty()) {
            for (RelatedLink link : event.getRelatedLinks()) {
                if (link == null || isBlank(link.getTargetEntityKey())) {
                    continue;
                }
                boolean exists = false;
                for (RelatedLink cur : state.getRelatedLinks()) {
                    if (link.getTargetEntityKey().equals(cur.getTargetEntityKey())
                            && safeStr(link.getRelationshipType()).equals(safeStr(cur.getRelationshipType()))) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    state.getRelatedLinks().add(link);
                }
            }
        }
    }

    // =========================================================================
    // Entity Lifecycle Cancellation & Unified Fallout / Domain Exception Engine (ADR-014)
    // =========================================================================

    private void handleLifecycleCancel(
            EntityState state,
            CanonicalEvent event,
            long eventTimeMs,
            TimerService timerService,
            Collector<EntityMutation> out) throws Exception {
        cancelAllEntityTimers(state, timerService);
        for (MilestoneState ms : state.getMilestones().values()) {
            if (!"COMPLETED".equals(ms.getStatus())) {
                ms.setStatus("CANCELLED");
                ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), eventTimeMs));
            }
        }
        // Close any open domain-synthesized exceptions so active fallout counts stay clean
        for (FalloutState flt : state.getFallouts().values()) {
            if (flt.isActive() && flt.isDomainSynthesized()) {
                flt.setFalloutStatus("CANCELLED");
                flt.setResolutionAction("ENTITY_CANCELLED");
                flt.setResolvedAtMs(eventTimeMs);
                flt.setMttrMs(0L);
                flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
                out.collect(buildFalloutMutation(
                        state, null, flt, false, null, null, "FALLOUT_UPDATED", null));
            }
        }
        boolean anyActiveFallout = false;
        for (FalloutState f : state.getFallouts().values()) {
            if (f.isActive()) {
                anyActiveFallout = true;
                break;
            }
        }
        state.setHasActiveFallout(anyActiveFallout);
        state.setEntityStatus("CANCELLED");
        state.setClosedAtMs(eventTimeMs);
        recomputeEntityRollup(state);
        out.collect(buildMutation(
                state, null, false, false, null, null, "ENTITY_CANCELLED", event.getRelatedLinks()));
    }

    private MilestoneState findExplicitFailTriggerMilestone(
            EntityState state,
            CanonicalEvent event,
            CompiledBlueprintRegistry registry) {
        BlueprintSpec pinnedBp = state.getPinnedBlueprint();
        if (pinnedBp == null || registry == null) {
            return null;
        }
        for (StepSpec step : pinnedBp.getSteps()) {
            TemplateSpec tmpl = registry.getTemplate(step.getTemplateId());
            if (tmpl == null || tmpl.getFailTriggers().isEmpty()) {
                continue;
            }
            if (CompiledBlueprintRegistry.matchesAnyTrigger(tmpl.getFailTriggers(), event)) {
                MilestoneState ms = state.getMilestones().get(step.getStepId());
                if (ms == null) {
                    ms = createPendingMilestone(step);
                    state.getMilestones().put(step.getStepId(), ms);
                }
                return ms;
            }
        }
        return null;
    }

    private void handleFalloutOverlay(
            EntityState state,
            CanonicalEvent event,
            CompiledBlueprintRegistry registry,
            MilestoneState explicitTargetMs,
            String source,
            long eventTimeMs,
            TimerService timerService,
            Collector<EntityMutation> out) throws Exception {
        String effectiveSource = firstNonBlank(source, "FALLOUT_BPMN");
        boolean isDomainOrigin = !"FALLOUT_BPMN".equalsIgnoreCase(effectiveSource);

        Placement placement = explicitTargetMs != null
                ? new Placement(explicitTargetMs, PLACED_TASK_MATCH)
                : findFalloutTargetMilestone(state, event, registry);
        MilestoneState targetMs = placement.milestone();
        String effectiveErrorCode = firstNonBlank(
                event.getErrorCode(),
                isDomainOrigin ? event.getEventType() : null);
        String sig = computeFalloutSignature(targetMs, event, null, effectiveErrorCode);

        // Dedup for Domain Exceptions / Milestone Overrides:
        // If an active fallout (BPMN or domain) with the same signature already exists,
        // merge in place without double-counting, duplicating alerts, or triggering false boomerangs.
        if (isDomainOrigin) {
            FalloutState activeMatch = findActiveMatchingFallout(state, sig, targetMs, effectiveErrorCode, false, eventTimeMs);
            if (activeMatch != null) {
                activeMatch.setLastEventTimeMs(Math.max(activeMatch.getLastEventTimeMs(), eventTimeMs));
                if (targetMs != null) {
                    targetMs.setLastEventTimeMs(Math.max(targetMs.getLastEventTimeMs(), eventTimeMs));
                    targetMs.setRetryCount(Math.max(targetMs.getRetryCount() + 1, event.getRetryCount()));
                    if (!isBlank(effectiveErrorCode)) {
                        targetMs.setLastErrorCode(effectiveErrorCode);
                    }
                }
                recomputeEntityRollup(state);
                out.collect(buildFalloutMutation(
                        state, targetMs, activeMatch, false, null, null, "FALLOUT_UPDATED", event.getRelatedLinks()));
                return;
            }
        }

        String falloutId = isDomainOrigin
                ? "EXC-" + state.getEntityKey() + "-" + (state.getTotalFalloutCount() + 1)
                : firstNonBlank(
                        event.getFalloutId(),
                        event.getProcessInstanceId(),
                        "FLT-" + firstNonBlank(event.getEventId(), String.valueOf(eventTimeMs)));

        String normalizedStatus = isDomainOrigin
                ? "OPEN"
                : normalizeFalloutStatus(event.getFalloutStatus(), event.getEventType());
        boolean incomingResolved = "RESOLVED".equals(normalizedStatus) || "CANCELLED".equals(normalizedStatus);

        FalloutState flt = state.getFallouts().get(falloutId);
        boolean isNewFallout = (flt == null);
        boolean wasActive;
        boolean isBoomerangReopen = false;
        boolean staleAfterResolve = false;
        boolean coalescedFromDomain = false;

        if (isNewFallout) {
            // Coalesce/Promote: when Flowable BPMN fallout arrives while a matching-signature
            // DOMAIN_EXCEPTION is already open, promote it into the authoritative BPMN falloutId
            // (preserving earlier openedAtMs for true-impact MTTR and avoiding double-counting).
            FalloutState coalescedExc = (!isDomainOrigin && !incomingResolved)
                    ? findActiveMatchingFallout(state, sig, targetMs, effectiveErrorCode, true, eventTimeMs)
                    : null;

            flt = new FalloutState();
            flt.setFalloutId(falloutId);
            flt.setExceptionSource(effectiveSource);
            flt.setSignature(sig);

            if (coalescedExc != null) {
                coalescedFromDomain = true;
                flt.setOpenedAtMs(Math.min(coalescedExc.getOpenedAtMs(), eventTimeMs));
                flt.setOccurrenceCount(coalescedExc.getOccurrenceCount());
                flt.setRepeatFallout(coalescedExc.isRepeatFallout());
                flt.setPreviousFalloutId(coalescedExc.getPreviousFalloutId());
                flt.setTimeSinceLastResolveMs(coalescedExc.getTimeSinceLastResolveMs());

                // Close the temporary domain exception row in PostgreSQL so idx_entity_fallouts_active
                // never double-counts it alongside the authoritative BPMN falloutId.
                coalescedExc.setFalloutStatus("CANCELLED");
                coalescedExc.setResolutionAction("COALESCED_TO_BPMN:" + falloutId);
                coalescedExc.setResolvedAtMs(eventTimeMs);
                coalescedExc.setMttrMs(0L);
                coalescedExc.setLastEventTimeMs(Math.max(coalescedExc.getLastEventTimeMs(), eventTimeMs));
                out.collect(buildFalloutMutation(
                        state, targetMs, coalescedExc, false, null, null, "FALLOUT_COALESCED", null));
            } else {
                flt.setOpenedAtMs(eventTimeMs);

                // Case A: New Fallout / Domain Exception matching prior resolved signature (or same errorCode + milestoneId)
                FalloutState latestPrior = null;
                int maxOccurrence = 0;
                for (FalloutState prior : state.getFallouts().values()) {
                    if (!"RESOLVED".equalsIgnoreCase(prior.getFalloutStatus())) {
                        continue;
                    }
                    boolean sigMatch = !isBlank(sig) && sig.equalsIgnoreCase(prior.getSignature());
                    boolean errMsMatch = !isBlank(effectiveErrorCode)
                            && effectiveErrorCode.equalsIgnoreCase(prior.getErrorCode())
                            && targetMs != null
                            && targetMs.getMilestoneId() != null
                            && targetMs.getMilestoneId().equalsIgnoreCase(prior.getMilestoneId());
                    if (!sigMatch && !errMsMatch) {
                        continue;
                    }
                    if (prior.getOccurrenceCount() > maxOccurrence) {
                        maxOccurrence = prior.getOccurrenceCount();
                    }
                    if (latestPrior == null) {
                        latestPrior = prior;
                    } else {
                        long priorResolved = prior.getResolvedAtMs() != null
                                ? prior.getResolvedAtMs()
                                : prior.getLastEventTimeMs();
                        long bestResolved = latestPrior.getResolvedAtMs() != null
                                ? latestPrior.getResolvedAtMs()
                                : latestPrior.getLastEventTimeMs();
                        if (priorResolved > bestResolved
                                || (priorResolved == bestResolved
                                    && prior.getOccurrenceCount() > latestPrior.getOccurrenceCount())) {
                            latestPrior = prior;
                        }
                    }
                }

                if (latestPrior != null) {
                    flt.setOccurrenceCount(Math.max(1, maxOccurrence) + 1);
                    flt.setRepeatFallout(true);
                    flt.setPreviousFalloutId(latestPrior.getFalloutId());
                    if (latestPrior.getResolvedAtMs() != null) {
                        flt.setTimeSinceLastResolveMs(Math.max(0L, eventTimeMs - latestPrior.getResolvedAtMs()));
                    }
                    state.setRepeatFalloutCount(state.getRepeatFalloutCount() + 1);
                    if (!incomingResolved) {
                        isBoomerangReopen = true;
                    }
                }

                state.setTotalFalloutCount(state.getTotalFalloutCount() + 1);
            }

            state.getFallouts().put(falloutId, flt);
            wasActive = !incomingResolved;
        } else {
            wasActive = flt.isActive();
        }

        if (targetMs != null) {
            flt.setMilestoneId(targetMs.getMilestoneId());
            flt.setTemplateId(targetMs.getTemplateId());
            flt.setPlacedBy(placement.placedBy());
        } else if (!isBlank(event.getFailedTemplateId())) {
            flt.setTemplateId(event.getFailedTemplateId());
        }

        if (!isBlank(event.getProcessInstanceId())) {
            flt.setProcessInstanceId(event.getProcessInstanceId());
        }
        if (!isBlank(event.getParentProcessInstanceId())) {
            flt.setParentProcessInstanceId(event.getParentProcessInstanceId());
        }
        String effectiveFailedActivity = firstNonBlank(event.getFailedActivityId(), event.getActivityId());
        if (!isBlank(effectiveFailedActivity)) {
            flt.setFailedActivityId(effectiveFailedActivity);
        }
        if (!isBlank(effectiveErrorCode)) {
            flt.setErrorCode(effectiveErrorCode);
        }
        if (!isBlank(event.getAssignedQueue())) {
            flt.setAssignedQueue(event.getAssignedQueue());
        } else if (isDomainOrigin && isBlank(flt.getAssignedQueue()) && !isBlank(event.getDomain())) {
            flt.setAssignedQueue(event.getDomain().trim().toUpperCase(Locale.ROOT) + "_OPS");
        }
        if (!isBlank(event.getResolutionAction())) {
            flt.setResolutionAction(event.getResolutionAction());
        }
        if (isBlank(flt.getSignature()) || flt.getSignature().endsWith("::UNKNOWN")) {
            flt.setSignature(computeFalloutSignature(targetMs, event, flt, effectiveErrorCode));
        }

        // Out-of-order monotonic guard & Case B (same BPMN instance loops/reopens)
        if (!isNewFallout) {
            boolean alreadyResolvedOrCancelled = !wasActive;
            if (alreadyResolvedOrCancelled && !incomingResolved) {
                if (eventTimeMs < flt.getOpenedAtMs()) {
                    long prevMttr = flt.getMttrMs();
                    flt.setOpenedAtMs(eventTimeMs);
                    if (flt.getResolvedAtMs() != null) {
                        long recomputedMttr = Math.max(0L, flt.getResolvedAtMs() - flt.getOpenedAtMs());
                        flt.setMttrMs(recomputedMttr);
                        if (recomputedMttr != prevMttr) {
                            state.setTotalFalloutDurationMs(
                                    Math.max(0L, state.getTotalFalloutDurationMs() + (recomputedMttr - prevMttr)));
                        }
                    }
                }
                if ("RESOLVED".equalsIgnoreCase(flt.getFalloutStatus())
                        && flt.getResolvedAtMs() != null
                        && eventTimeMs > flt.getResolvedAtMs()
                        && eventTimeMs > flt.getLastEventTimeMs()) {
                    // Case B: Same BPMN instance genuinely reopened after resolution
                    flt.setCumulativeMttrMs(flt.getCumulativeMttrMs() + flt.getMttrMs());
                    flt.setTimeSinceLastResolveMs(Math.max(0L, eventTimeMs - flt.getResolvedAtMs()));
                    flt.setPreviousFalloutId(flt.getFalloutId());
                    flt.setReopenCount(flt.getReopenCount() + 1);
                    flt.setOccurrenceCount(flt.getOccurrenceCount() + 1);
                    flt.setRepeatFallout(true);
                    flt.setResolvedAtMs(null);
                    flt.setMttrMs(0L);
                    flt.setOpenedAtMs(eventTimeMs);
                    flt.setFalloutStatus(normalizedStatus);
                    flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
                    state.setRepeatFalloutCount(state.getRepeatFalloutCount() + 1);
                    isBoomerangReopen = true;
                } else {
                    // CRITICAL GUARD: Stale out-of-order event after RESOLVED/CANCELLED -> do NOT regress!
                    staleAfterResolve = true;
                    flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
                }
            } else if (!incomingResolved) {
                if (eventTimeMs < flt.getOpenedAtMs()) {
                    flt.setOpenedAtMs(eventTimeMs);
                }
                if (eventTimeMs >= flt.getLastEventTimeMs() || isBlank(flt.getFalloutStatus())) {
                    flt.setFalloutStatus(normalizedStatus);
                }
                flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
            } else {
                // Incoming RESOLVED / CANCELLED on an existing fallout
                flt.setFalloutStatus(normalizedStatus);
                flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
                long prevMttr = flt.getMttrMs();
                long resolvedAt = flt.getResolvedAtMs() != null
                        ? Math.max(flt.getResolvedAtMs(), eventTimeMs)
                        : eventTimeMs;
                flt.setResolvedAtMs(resolvedAt);
                long episodeMttr = Math.max(0L, resolvedAt - flt.getOpenedAtMs());
                flt.setMttrMs(episodeMttr);
                if (wasActive) {
                    state.setTotalFalloutDurationMs(state.getTotalFalloutDurationMs() + episodeMttr);
                } else if (episodeMttr != prevMttr) {
                    state.setTotalFalloutDurationMs(
                            Math.max(0L, state.getTotalFalloutDurationMs() + (episodeMttr - prevMttr)));
                }
            }
        } else {
            flt.setFalloutStatus(normalizedStatus);
            flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
            if (incomingResolved) {
                flt.setResolvedAtMs(eventTimeMs);
                long episodeMttr = Math.max(0L, eventTimeMs - flt.getOpenedAtMs());
                flt.setMttrMs(episodeMttr);
                state.setTotalFalloutDurationMs(state.getTotalFalloutDurationMs() + episodeMttr);
            }
        }

        boolean effectiveResolved = !flt.isActive();

        boolean anyActiveFallout = false;
        for (FalloutState f : state.getFallouts().values()) {
            if (f.isActive()) {
                anyActiveFallout = true;
                break;
            }
        }
        state.setHasActiveFallout(anyActiveFallout);

        String actionUpper = flt.getResolutionAction() != null
                ? flt.getResolutionAction().trim().toUpperCase(Locale.ROOT)
                : "";

        if (!staleAfterResolve) {
            if (!effectiveResolved) {
                state.getAttributes().put("fallout_recovery_state", "OPEN");
                if (targetMs != null) {
                    if (targetMs.getStartedAtMs() == null) {
                        // Anchor startedAt so a late out-of-order START event still rebases & re-anchors SLA timers
                        targetMs.setStartedAtMs(eventTimeMs);
                    }
                    if (targetMs.getPostFalloutWatchdogTs() != null) {
                        removeSingleTimer(
                                targetMs.getPostFalloutWatchdogTs(),
                                "POST_FALLOUT:" + targetMs.getMilestoneId(),
                                timerService);
                        targetMs.setPostFalloutWatchdogTs(null);
                    }
                    targetMs.setLastEventTimeMs(Math.max(targetMs.getLastEventTimeMs(), eventTimeMs));
                    if (!isBlank(flt.getErrorCode())) {
                        targetMs.setLastErrorCode(flt.getErrorCode());
                    }
                    if (isDomainOrigin) {
                        targetMs.setRetryCount(Math.max(targetMs.getRetryCount() + 1, event.getRetryCount()));
                    } else if (event.getRetryCount() > targetMs.getRetryCount()) {
                        targetMs.setRetryCount(event.getRetryCount());
                    }
                    if (!"COMPLETED".equals(targetMs.getStatus()) && !"BREACHED".equals(targetMs.getStatus())) {
                        targetMs.setStatus("IN_FALLOUT");
                        targetMs.setBreachProbability(Math.max(0.90, targetMs.getBreachProbability()));
                        ensureCaseId(state, targetMs, eventTimeMs);
                    }
                }
            } else if (!anyActiveFallout) {
                // Fallout BPMN resolved: honor resolutionAction and guard forward progress!
                if (actionUpper.contains("CANCEL_ORDER") || "CANCEL".equals(actionUpper)) {
                    cancelAllEntityTimers(state, timerService);
                    for (MilestoneState ms : state.getMilestones().values()) {
                        if (!"COMPLETED".equals(ms.getStatus())) {
                            ms.setStatus("CANCELLED");
                            ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), eventTimeMs));
                        }
                    }
                    state.setEntityStatus("CANCELLED");
                    state.setClosedAtMs(eventTimeMs);
                    state.getAttributes().put("fallout_recovery_state", "CANCELLED");
                } else if (actionUpper.contains("MANUAL_COMPLETE")
                        || actionUpper.contains("FORCE_COMPLETE")
                        || actionUpper.contains("SKIP_STEP")) {
                    if (targetMs != null && !"COMPLETED".equals(targetMs.getStatus())) {
                        if (targetMs.getStartedAtMs() == null) {
                            targetMs.setStartedAtMs(eventTimeMs);
                        }
                        targetMs.setCompletedAtMs(eventTimeMs);
                        targetMs.setStatus("COMPLETED");
                        settleOutcome(targetMs);
                        targetMs.setDurationMs(Math.max(0L, eventTimeMs - targetMs.getStartedAtMs() - targetMs.getPausedDurationMs()));
                        targetMs.setLastEventTimeMs(Math.max(targetMs.getLastEventTimeMs(), eventTimeMs));
                        cancelMilestoneTimers(targetMs, timerService);
                        if (targetMs.isTerminalMilestone()) {
                            state.setEntityStatus("COMPLETED");
                            state.setClosedAtMs(eventTimeMs);
                            cancelAllEntityTimers(state, timerService);
                        }
                    }
                    state.getAttributes().put("fallout_recovery_state", "RECOVERED");
                    state.getAttributes().put("fallout_recovered_at", java.time.Instant.ofEpochMilli(eventTimeMs).toString());
                } else {
                    // Standard Ops recovery (RETRY / REPROCESS / FIX_DATA):
                    // Reset milestone to IN_PROGRESS and arm Post-Fallout Forward-Progress Watchdog!
                    if (targetMs != null) {
                        targetMs.setLastEventTimeMs(Math.max(targetMs.getLastEventTimeMs(), eventTimeMs));
                        if (!isBlank(flt.getErrorCode())) {
                            targetMs.setLastErrorCode(flt.getErrorCode());
                        }
                        if ("IN_FALLOUT".equals(targetMs.getStatus())
                                || "JEOPARDY".equals(targetMs.getStatus())
                                || "BREACHED".equals(targetMs.getStatus())) {
                            // a resolved fallout does not undo a missed deadline (004/FR-046): the breach timer has
                            // already fired and never fires again
                            targetMs.setStatus(statusAfterFallout(targetMs)); // 004/FR-049: keep breached / at risk
                        }
                        targetMs.setFalloutResolvedAtMs(eventTimeMs);
                        if (!"COMPLETED".equals(targetMs.getStatus()) && !"CANCELLED".equals(targetMs.getStatus())) {
                            if (targetMs.getPostFalloutWatchdogTs() != null) {
                                removeSingleTimer(
                                        targetMs.getPostFalloutWatchdogTs(),
                                        "POST_FALLOUT:" + targetMs.getMilestoneId(),
                                        timerService);
                            }
                            // Event time: grace window measured from when the fallout was resolved.
                            long watchdogTs = eventTimeMs + postFalloutGraceMs;
                            registerSingleTimer(watchdogTs, "POST_FALLOUT:" + targetMs.getMilestoneId(), timerService);
                            targetMs.setPostFalloutWatchdogTs(watchdogTs);
                        }
                    }
                    state.getAttributes().put("fallout_recovery_state", "AWAITING_PROGRESS");
                    state.getAttributes().put("fallout_resolved_at", java.time.Instant.ofEpochMilli(eventTimeMs).toString());
                    if (!isBlank(flt.getResolutionAction())) {
                        state.getAttributes().put("fallout_resolution_action", flt.getResolutionAction());
                    }
                }
            }
        }

        state.getAttributes().put("total_fallout_count", String.valueOf(state.getTotalFalloutCount()));
        state.getAttributes().put("repeat_fallout_count", String.valueOf(state.getRepeatFalloutCount()));
        state.getAttributes().put("total_fallout_duration_ms", String.valueOf(state.getTotalFalloutDurationMs()));

        recomputeEntityRollup(state);

        boolean raiseAlert;
        String alertReason = null;
        String alertMessage = null;
        if (staleAfterResolve || coalescedFromDomain) {
            // Suppress duplicate alert when promoting an already-alerted domain exception into Flowable BPMN
            raiseAlert = false;
        } else if (isBoomerangReopen) {
            raiseAlert = true;
            alertReason = "REPEAT_FALLOUT_BOOMERANG";
            alertMessage = "Repeat Fallout #" + flt.getOccurrenceCount() + ": "
                    + firstNonBlank(flt.getErrorCode(), "UNKNOWN")
                    + " returned on " + state.getEntityKey()
                    + (flt.getPreviousFalloutId() != null ? " after resolving " + flt.getPreviousFalloutId() : "");
        } else if (!effectiveResolved && "OPEN".equals(flt.getFalloutStatus())) {
            raiseAlert = true;
            alertReason = firstNonBlank(flt.getErrorCode(), isDomainOrigin ? "DOMAIN_EXCEPTION" : "FALLOUT_OPENED");
            alertMessage = firstNonBlank(
                    event.getErrorMessage(),
                    (isDomainOrigin ? "Exception " : "Fallout ") + falloutId + " opened on " + state.getEntityKey());
        } else {
            raiseAlert = false;
        }

        out.collect(buildFalloutMutation(
                state,
                targetMs,
                flt,
                raiseAlert,
                alertReason,
                alertMessage,
                "FALLOUT_UPDATED",
                event.getRelatedLinks()));
    }

    private EntityMutation buildFalloutMutation(
            EntityState state,
            MilestoneState targetMs,
            FalloutState flt,
            boolean raiseAlert,
            String alertReason,
            String alertMessage,
            String deltaEventType,
            List<RelatedLink> relatedLinks) {
        EntityMutation mutation = buildMutation(
                state,
                targetMs,
                targetMs != null,
                raiseAlert,
                alertReason,
                alertMessage,
                deltaEventType,
                relatedLinks);

        mutation.setHasFalloutUpdate(true);
        mutation.setFalloutId(flt.getFalloutId());
        mutation.setFalloutProcessInstanceId(flt.getProcessInstanceId());
        mutation.setFalloutParentProcessInstanceId(flt.getParentProcessInstanceId());
        mutation.setFailedActivityId(flt.getFailedActivityId());
        mutation.setFalloutPlacedBy(flt.getPlacedBy() != null ? flt.getPlacedBy() : PLACED_ORDER_LEVEL);
        mutation.setFalloutStatus(flt.getFalloutStatus());
        mutation.setAssignedQueue(flt.getAssignedQueue());
        mutation.setResolutionAction(flt.getResolutionAction());
        mutation.setFalloutOpenedAtMs(flt.getOpenedAtMs());
        mutation.setFalloutResolvedAtMs(flt.getResolvedAtMs());
        mutation.setFalloutMttrMs(flt.getMttrMs());
        mutation.setFalloutOccurrenceCount(flt.getOccurrenceCount());
        mutation.setFalloutReopenCount(flt.getReopenCount());
        mutation.setRepeatFallout(flt.isRepeatFallout());
        mutation.setPreviousFalloutId(flt.getPreviousFalloutId());
        mutation.setTimeSinceLastResolveMs(flt.getTimeSinceLastResolveMs());
        mutation.setFalloutSignature(flt.getSignature());
        mutation.setFalloutSource(firstNonBlank(flt.getExceptionSource(), "FALLOUT_BPMN"));
        mutation.setTotalEntityFalloutDurationMs(state.getTotalFalloutDurationMs());
        if (isBlank(mutation.getTemplateId()) && !isBlank(flt.getTemplateId())) {
            mutation.setTemplateId(flt.getTemplateId());
        }
        if (isBlank(mutation.getLastErrorCode()) && !isBlank(flt.getErrorCode())) {
            mutation.setLastErrorCode(flt.getErrorCode());
        }
        return mutation;
    }

    /**
     * Finds an active fallout on {@code state} matching the incoming signature/milestone/errorCode
     * (used for domain-exception dedup and Domain-to-BPMN coalescing).
     */
    private static FalloutState findActiveMatchingFallout(
            EntityState state,
            String incomingSig,
            MilestoneState targetMs,
            String incomingErrorCode,
            boolean domainSynthesizedOnly,
            long eventTimeMs) {
        for (FalloutState existing : state.getFallouts().values()) {
            if (!existing.isActive()) {
                continue;
            }
            if (domainSynthesizedOnly && !existing.isDomainSynthesized()) {
                continue;
            }
            if (!isBlank(incomingSig) && incomingSig.equalsIgnoreCase(existing.getSignature())) {
                return existing;
            }
            boolean sameMilestone = targetMs != null
                    && targetMs.getMilestoneId() != null
                    && targetMs.getMilestoneId().equalsIgnoreCase(existing.getMilestoneId());
            boolean sameTemplate = targetMs != null
                    && targetMs.getTemplateId() != null
                    && targetMs.getTemplateId().equalsIgnoreCase(existing.getTemplateId());
            boolean sameError = !isBlank(incomingErrorCode)
                    && incomingErrorCode.equalsIgnoreCase(existing.getErrorCode());

            if (sameError && (sameMilestone || sameTemplate || existing.getMilestoneId() == null || targetMs == null)) {
                return existing;
            }
            // When promoting a domain exception to Flowable BPMN within 60s on the exact same step,
            // coalesce even if the domain event used its eventType as fallback errorCode while BPMN carries a richer code.
            if (domainSynthesizedOnly
                    && (sameMilestone || sameTemplate)
                    && Math.abs(eventTimeMs - existing.getOpenedAtMs()) <= 60_000L) {
                return existing;
            }
        }
        return null;
    }

    /**
     * Auto-resolves open domain-synthesized exceptions when the impacted milestone completes
     * or the workflow advances past it in event time (so MTTR is captured accurately and future
     * recurrences trigger Boomerang detection automatically).
     */
    private void autoResolveDomainExceptions(
            EntityState state,
            MilestoneState progressedMs,
            boolean isCompletion,
            long eventTimeMs,
            Collector<EntityMutation> out) {
        if (state.getFallouts().isEmpty() || progressedMs == null) {
            return;
        }
        List<FalloutState> resolvedList = new ArrayList<>();
        for (FalloutState flt : state.getFallouts().values()) {
            if (!flt.isActive() || !flt.isDomainSynthesized()) {
                continue;
            }
            // Event-time guard: an out-of-order earlier START event must NEVER resolve a later failure!
            if (eventTimeMs < flt.getOpenedAtMs()) {
                continue;
            }
            boolean sameStep = progressedMs.getMilestoneId().equals(flt.getMilestoneId());
            boolean entityLevel = flt.getMilestoneId() == null;
            int failedSeq = milestoneSeqOf(state, flt.getMilestoneId());
            boolean passedFailedStep = failedSeq > 0 && progressedMs.getSequenceNo() > failedSeq;
            boolean shouldResolve = (isCompletion && (sameStep || entityLevel || progressedMs.isTerminalMilestone()))
                    || passedFailedStep;
            if (!shouldResolve) {
                continue;
            }
            flt.setFalloutStatus("RESOLVED");
            flt.setResolutionAction("AUTO_RECOVERED");
            flt.setResolvedAtMs(eventTimeMs);
            long episodeMttr = Math.max(0L, eventTimeMs - flt.getOpenedAtMs());
            flt.setMttrMs(episodeMttr);
            flt.setLastEventTimeMs(Math.max(flt.getLastEventTimeMs(), eventTimeMs));
            state.setTotalFalloutDurationMs(state.getTotalFalloutDurationMs() + episodeMttr);
            MilestoneState failedMs = flt.getMilestoneId() != null
                    ? state.getMilestones().get(flt.getMilestoneId())
                    : null;
            if (failedMs != null && "IN_FALLOUT".equals(failedMs.getStatus())) {
                failedMs.setStatus("IN_PROGRESS");
            }
            resolvedList.add(flt);
        }
        if (resolvedList.isEmpty()) {
            return;
        }
        boolean anyActiveFallout = false;
        for (FalloutState f : state.getFallouts().values()) {
            if (f.isActive()) {
                anyActiveFallout = true;
                break;
            }
        }
        state.setHasActiveFallout(anyActiveFallout);
        if (!anyActiveFallout) {
            state.getAttributes().put("fallout_recovery_state", "RECOVERED");
            state.getAttributes().put("fallout_recovered_at", java.time.Instant.ofEpochMilli(eventTimeMs).toString());
        }
        state.getAttributes().put("total_fallout_duration_ms", String.valueOf(state.getTotalFalloutDurationMs()));
        recomputeEntityRollup(state);
        for (FalloutState flt : resolvedList) {
            MilestoneState targetMs = flt.getMilestoneId() != null
                    ? state.getMilestones().get(flt.getMilestoneId())
                    : progressedMs;
            out.collect(buildFalloutMutation(
                    state, targetMs, flt, false, null, null, "FALLOUT_UPDATED", null));
        }
    }

    private static int milestoneSeqOf(EntityState state, String milestoneId) {
        if (isBlank(milestoneId)) {
            return -1;
        }
        MilestoneState ms = state.getMilestones().get(milestoneId);
        return ms != null ? ms.getSequenceNo() : -1;
    }

    /** Where a fallout is shown and why (004/FR-048). */
    record Placement(MilestoneState milestone, String placedBy) {
    }

    public static final String PLACED_TASK_MATCH = "TASK_MATCH";
    public static final String PLACED_WAITING_SAME_TRACK = "WAITING_SAME_TRACK";
    public static final String PLACED_WAITING = "WAITING";
    public static final String PLACED_ORDER_LEVEL = "ORDER_LEVEL";

    /**
     * Places a fallout on a milestone (004/FR-048). A fallout can happen in any task of the workflow, configured as a
     * milestone or not, so it goes on the milestone the order is waiting on:
     * <ol>
     *   <li>the milestone of the failed task (failedTemplateId, or the failed activity through the trigger index), but only
     *       while it is open: a failure in a task already completed is not shown on a done step;</li>
     *   <li>else the milestone being waited on in the same track (domain): started and not done, else the earliest not done;</li>
     *   <li>else the milestone being waited on anywhere, in workflow order: started and not done, else the earliest not done;</li>
     *   <li>else the order or item itself.</li>
     * </ol>
     * Milestones are kept in workflow order, so the choice is deterministic.
     */
    private Placement findFalloutTargetMilestone(EntityState state, CanonicalEvent event, CompiledBlueprintRegistry registry) {
        String template = event.getFailedTemplateId();
        if (isBlank(template)) {
            String actId = firstNonBlank(event.getFailedActivityId(), event.getActivityId());
            template = isBlank(actId) || registry == null ? null : registry.resolveTemplateIdByActivity(actId);
        }
        if (!isBlank(template)) {
            for (MilestoneState ms : state.getMilestones().values()) {
                if (template.equalsIgnoreCase(ms.getTemplateId()) && isOpen(ms)) {
                    return new Placement(ms, PLACED_TASK_MATCH);
                }
            }
        }
        String domain = event.getDomain();
        if (!isBlank(domain) && !"FALLOUT".equalsIgnoreCase(domain) && !"GENERAL".equalsIgnoreCase(domain)) {
            MilestoneState w = waitedOn(state, domain);
            if (w != null) {
                return new Placement(w, PLACED_WAITING_SAME_TRACK);
            }
        }
        MilestoneState w = waitedOn(state, null);
        return w != null ? new Placement(w, PLACED_WAITING) : new Placement(null, PLACED_ORDER_LEVEL);
    }

    private static boolean isOpen(MilestoneState ms) {
        String st = ms.getStatus();
        return !"COMPLETED".equals(st) && !"CANCELLED".equals(st) && !"SKIPPED".equals(st);
    }

    /** The milestone being waited on (optionally in one domain): started and open first, else the earliest open. */
    private static MilestoneState waitedOn(EntityState state, String domain) {
        MilestoneState earliestOpen = null;
        for (MilestoneState ms : state.getMilestones().values()) {
            if (!isOpen(ms) || (domain != null && !domain.equalsIgnoreCase(ms.getDomain()))) {
                continue;
            }
            if (ms.getStartedAtMs() != null) {
                return ms;
            }
            if (earliestOpen == null) {
                earliestOpen = ms;
            }
        }
        return earliestOpen;
    }

    // =========================================================================
    // Cross-Order SLA Clock Signal Handling & Emission
    // =========================================================================

    private void handleCrossOrderSignalEvent(
            CanonicalEvent event,
            long eventTimeMs,
            TimerService timerService,
            Collector<EntityMutation> out) throws Exception {
        EntityState state = entityState.value();
        if (state == null) {
            return;
        }
        state.setLastEventTimeMs(Math.max(state.getLastEventTimeMs(), eventTimeMs));

        String targetTemplateId = firstNonBlank(
                event.getFailedTemplateId(),
                event.getDimensions() != null ? event.getDimensions().get("targetTemplateId") : null);

        if (EVENT_CROSS_ORDER_PAUSE.equalsIgnoreCase(event.getEventType())) {
            MilestoneState target = findTargetMilestoneForSignal(state, targetTemplateId, false);
            if (target != null && !"COMPLETED".equals(target.getStatus()) && !"PAUSED".equals(target.getStatus())) {
                target.setStatusBeforePause(target.getStatus());
                target.setPausedAtMs(eventTimeMs);

                // Save remaining event-time SLA budgets (deadline - pause time) and cancel active timers.
                // A deadline that had already passed at pause time keeps a minimal budget so it fires on resume.
                if (target.getWarningTimerTs() != null) {
                    target.setRemainingWarningMs(Math.max(1L, target.getWarningTimerTs() - eventTimeMs));
                }
                if (target.getJeopardyTimerTs() != null) {
                    target.setRemainingJeopardyMs(Math.max(1L, target.getJeopardyTimerTs() - eventTimeMs));
                }
                if (target.getBreachTimerTs() != null) {
                    target.setRemainingBreachMs(Math.max(1L, target.getBreachTimerTs() - eventTimeMs));
                }
                cancelMilestoneTimers(target, timerService);

                target.setStatus("PAUSED");
                target.setLastEventTimeMs(Math.max(target.getLastEventTimeMs(), eventTimeMs));
                recomputeEntityRollup(state);
                entityState.update(state);

                out.collect(buildMutation(
                        state, target, false, false, null, null, "SLA_CLOCK_PAUSED", null));
            }
        } else if (EVENT_CROSS_ORDER_RESUME.equalsIgnoreCase(event.getEventType())) {
            MilestoneState target = findTargetMilestoneForSignal(state, targetTemplateId, true);
            if (target != null && "PAUSED".equals(target.getStatus())) {
                long pausedDelta = target.getPausedAtMs() != null
                        ? Math.max(0L, eventTimeMs - target.getPausedAtMs())
                        : 0L;
                target.setPausedDurationMs(target.getPausedDurationMs() + pausedDelta);
                target.setPausedAtMs(null);

                String restored = firstNonBlank(target.getStatusBeforePause(), "IN_PROGRESS");
                target.setStatus("PAUSED".equals(restored) ? "IN_PROGRESS" : restored);
                target.setStatusBeforePause(null);
                target.setLastEventTimeMs(Math.max(target.getLastEventTimeMs(), eventTimeMs));

                // Re-arm remaining event-time SLA budgets from the resume time
                if (target.getRemainingWarningMs() != null && target.getRemainingWarningMs() > 0) {
                    long ts = eventTimeMs + target.getRemainingWarningMs();
                    target.setSlaWarningAtMs(ts);
                    registerSingleTimer(ts, "WARN:" + target.getMilestoneId(), timerService);
                    target.setWarningTimerTs(ts);
                    target.setRemainingWarningMs(null);
                }
                if (target.getRemainingJeopardyMs() != null && target.getRemainingJeopardyMs() > 0) {
                    long ts = eventTimeMs + target.getRemainingJeopardyMs();
                    target.setSlaJeopardyAtMs(ts);
                    registerSingleTimer(ts, "JEOPARDY:" + target.getMilestoneId(), timerService);
                    target.setJeopardyTimerTs(ts);
                    target.setRemainingJeopardyMs(null);
                }
                if (target.getRemainingBreachMs() != null && target.getRemainingBreachMs() > 0) {
                    long ts = eventTimeMs + target.getRemainingBreachMs();
                    target.setSlaBreachAtMs(ts);
                    registerSingleTimer(ts, "BREACH:" + target.getMilestoneId(), timerService);
                    target.setBreachTimerTs(ts);
                    target.setRemainingBreachMs(null);
                }

                recomputeEntityRollup(state);
                entityState.update(state);

                out.collect(buildMutation(
                        state, target, false, false, null, null, "SLA_CLOCK_RESUMED", null));
            }
        } else if (EVENT_CROSS_ORDER_CANCEL.equalsIgnoreCase(event.getEventType())) {
            cancelAllEntityTimers(state, timerService);
            for (MilestoneState ms : state.getMilestones().values()) {
                if (!"COMPLETED".equals(ms.getStatus())) {
                    ms.setStatus("CANCELLED");
                    ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), eventTimeMs));
                }
            }
            state.setEntityStatus("CANCELLED");
            state.setClosedAtMs(eventTimeMs);
            entityState.update(state);
            out.collect(buildMutation(state, null, false, false, null, null, "ENTITY_CANCELLED", null));
        }
    }

    private MilestoneState findTargetMilestoneForSignal(
            EntityState state,
            String targetTemplateId,
            boolean lookingForPaused) {
        if (!isBlank(targetTemplateId)) {
            for (MilestoneState ms : state.getMilestones().values()) {
                if (targetTemplateId.equalsIgnoreCase(ms.getTemplateId())) {
                    if (!lookingForPaused || "PAUSED".equals(ms.getStatus())) {
                        return ms;
                    }
                }
            }
        }
        if (lookingForPaused) {
            for (MilestoneState ms : state.getMilestones().values()) {
                if ("PAUSED".equals(ms.getStatus())) {
                    return ms;
                }
            }
            return null;
        }
        // Prefer pausable active milestone, then any active milestone
        for (MilestoneState ms : state.getMilestones().values()) {
            if (ms.isPausableByChangeOrder() && isActiveMilestoneStatus(ms.getStatus())) {
                return ms;
            }
        }
        for (MilestoneState ms : state.getMilestones().values()) {
            if (isActiveMilestoneStatus(ms.getStatus())) {
                return ms;
            }
        }
        return null;
    }

    private CrossOrderSignal evaluateCrossOrderPolicies(
            EntityState state,
            long eventTimeMs,
            EngineContext ctx) {
        BlueprintSpec bp = state.getPinnedBlueprint();
        List<CrossOrderPolicySpec> policies = bp != null ? bp.getCrossOrderPolicies() : null;
        if (policies == null || policies.isEmpty()) {
            return null;
        }

        boolean isCompleted = "COMPLETED".equals(state.getEntityStatus());
        for (CrossOrderPolicySpec policy : policies) {
            if ("ON_ENTITY_STARTED".equalsIgnoreCase(policy.getTriggerPhase())
                    && !state.isEmittedStartCrossOrderSignal()) {
                String targetKey = findLinkedTarget(state, policy.getTargetRelationship());
                if (targetKey != null) {
                    CrossOrderSignal signal = new CrossOrderSignal(
                            targetKey,
                            state.getEntityKey(),
                            normalizeCrossOrderAction(policy.getAction()),
                            policy.getTargetTemplateId(),
                            eventTimeMs,
                            policy.getReason());
                    ctx.outputSignal(signal);
                    state.setEmittedStartCrossOrderSignal(true);
                    return signal;
                }
            } else if ("ON_ENTITY_COMPLETED".equalsIgnoreCase(policy.getTriggerPhase())
                    && isCompleted
                    && !state.isEmittedCompleteCrossOrderSignal()) {
                String targetKey = findLinkedTarget(state, policy.getTargetRelationship());
                if (targetKey != null) {
                    CrossOrderSignal signal = new CrossOrderSignal(
                            targetKey,
                            state.getEntityKey(),
                            normalizeCrossOrderAction(policy.getAction()),
                            policy.getTargetTemplateId(),
                            eventTimeMs,
                            policy.getReason());
                    ctx.outputSignal(signal);
                    state.setEmittedCompleteCrossOrderSignal(true);
                    return signal;
                }
            }
        }
        return null;
    }

    private static String findLinkedTarget(EntityState state, String targetRelationship) {
        if (state.getRelatedLinks() != null) {
            for (RelatedLink link : state.getRelatedLinks()) {
                if (link == null || isBlank(link.getTargetEntityKey())) {
                    continue;
                }
                if (isBlank(targetRelationship)
                        || targetRelationship.equalsIgnoreCase(link.getRelationshipType())
                        || ("CHANGE_ORDER_OF".equalsIgnoreCase(targetRelationship)
                            && "CHANGE_ORDER".equalsIgnoreCase(link.getRelationshipType()))) {
                    return link.getTargetEntityKey();
                }
            }
        }
        return !isBlank(state.getParentEntityKey()) ? state.getParentEntityKey() : null;
    }

    private static String normalizeCrossOrderAction(String action) {
        if (action == null) {
            return "PAUSE_SLA_CLOCK";
        }
        String upper = action.toUpperCase(Locale.ROOT);
        if (upper.contains("PAUSE")) {
            return "PAUSE_SLA_CLOCK";
        }
        if (upper.contains("RESUME")) {
            return "RESUME_SLA_CLOCK";
        }
        if (upper.contains("CANCEL")) {
            return "CANCEL_ENTITY";
        }
        return upper;
    }

    // =========================================================================
    // Event-Time SLA Timer Management (O(1) Registration & Cancellation)
    //
    // Deadlines are startedAt (business event time) + SLA budget. Timers fire when the watermark passes the
    // deadline, i.e. once every event up to that time (minus the bounded out-of-orderness) has been processed.
    // Consequences: (1) consumer lag or a replay never shifts a deadline; (2) a completion that is merely
    // delayed in Kafka cannot be overtaken by a false breach; (3) if ALL upstream topics go silent the
    // watermark stalls and no SLA fires -> covered by the watermark-age alert (spec 004 / 007).
    // =========================================================================

    private static void setDeadlines(MilestoneState ms, long startMs, EtaPrediction pred) {
        ms.setSlaWarningAtMs(pred.getWarningMs() > 0 ? startMs + pred.getWarningMs() : null);
        ms.setSlaJeopardyAtMs(pred.getJeopardyMs() > 0 ? startMs + pred.getJeopardyMs() : null);
        ms.setSlaBreachAtMs(pred.getBreachMs() > 0 ? startMs + pred.getBreachMs() : null);
    }

    /**
     * Moves a milestone's start time earlier when its real start event arrives out of order, then recomputes
     * the completed duration, or re-anchors the SLA deadlines if the milestone is still open.
     */
    private void rebaseStartTime(
            MilestoneState ms,
            StepSpec step,
            EntityState state,
            long newStartMs,
            TimerService timerService) throws Exception {
        ms.setStartedAtMs(newStartMs);
        if ("COMPLETED".equals(ms.getStatus()) && ms.getCompletedAtMs() != null) {
            ms.setDurationMs(Math.max(0L, ms.getCompletedAtMs() - newStartMs - ms.getPausedDurationMs()));
            return;
        }
        if ("PAUSED".equals(ms.getStatus())) {
            return; // budgets are re-armed from the resume event
        }
        EtaPrediction prediction = etaPredictor.predict(
                step.getEffectiveSla(), state.getAttributes(), ms.getRetryCount(), newStartMs);
        ms.setHardMinMs(step.getEffectiveSla().getHardMinMs());
        ms.setHardMaxMs(step.getEffectiveSla().getHardMaxMs());
        ms.setPredictedP50AtMs(newStartMs + prediction.getP50Ms());
        ms.setPredictedP90AtMs(newStartMs + prediction.getP90Ms());
        removeSingleTimer(ms.getWarningTimerTs(), "WARN:" + ms.getMilestoneId(), timerService);
        removeSingleTimer(ms.getJeopardyTimerTs(), "JEOPARDY:" + ms.getMilestoneId(), timerService);
        removeSingleTimer(ms.getBreachTimerTs(), "BREACH:" + ms.getMilestoneId(), timerService);
        ms.setWarningTimerTs(null);
        ms.setJeopardyTimerTs(null);
        ms.setBreachTimerTs(null);
        registerMilestoneTimers(ms, newStartMs, prediction, timerService);
    }

    private void registerMilestoneTimers(
            MilestoneState ms,
            long startMs,
            EtaPrediction pred,
            TimerService timerService) throws Exception {
        setDeadlines(ms, startMs, pred);
        if (pred.getWarningMs() > 0) {
            long warnTs = startMs + pred.getWarningMs();
            registerSingleTimer(warnTs, "WARN:" + ms.getMilestoneId(), timerService);
            ms.setWarningTimerTs(warnTs);
        }
        if (pred.getJeopardyMs() > 0) {
            long jeopTs = startMs + pred.getJeopardyMs();
            if (ms.getWarningTimerTs() != null && jeopTs <= ms.getWarningTimerTs()) {
                jeopTs = ms.getWarningTimerTs() + 1L;
            }
            registerSingleTimer(jeopTs, "JEOPARDY:" + ms.getMilestoneId(), timerService);
            ms.setJeopardyTimerTs(jeopTs);
        }
        if (pred.getBreachMs() > 0) {
            long breachTs = startMs + pred.getBreachMs();
            if (ms.getJeopardyTimerTs() != null && breachTs <= ms.getJeopardyTimerTs()) {
                breachTs = ms.getJeopardyTimerTs() + 1L;
            }
            registerSingleTimer(breachTs, "BREACH:" + ms.getMilestoneId(), timerService);
            ms.setBreachTimerTs(breachTs);
        }
    }

    private void registerSingleTimer(long ts, String entry, TimerService timerService) throws Exception {
        String existing = activeTimersState.get(ts);
        if (existing == null || existing.isBlank()) {
            activeTimersState.put(ts, entry);
            timerService.registerEventTimeTimer(ts);
        } else {
            Set<String> set = new LinkedHashSet<>(Arrays.asList(existing.split(",")));
            set.add(entry);
            activeTimersState.put(ts, String.join(",", set));
        }
    }

    private void markForwardProgressAfterFallout(
            EntityState state,
            long eventTimeMs,
            TimerService timerService) throws Exception {
        String recovery = state.getAttributes().get("fallout_recovery_state");
        if (!"AWAITING_PROGRESS".equals(recovery) && !"STALLED".equals(recovery)) {
            return;
        }
        for (MilestoneState ms : state.getMilestones().values()) {
            if (ms.getPostFalloutWatchdogTs() != null) {
                removeSingleTimer(
                        ms.getPostFalloutWatchdogTs(),
                        "POST_FALLOUT:" + ms.getMilestoneId(),
                        timerService);
                ms.setPostFalloutWatchdogTs(null);
            }
        }
        state.getAttributes().put("fallout_recovery_state", "RECOVERED");
        state.getAttributes().put("fallout_recovered_at", java.time.Instant.ofEpochMilli(eventTimeMs).toString());
    }

    private void cancelMilestoneTimers(MilestoneState ms, TimerService timerService) throws Exception {
        removeSingleTimer(ms.getWarningTimerTs(), "WARN:" + ms.getMilestoneId(), timerService);
        ms.setWarningTimerTs(null);
        removeSingleTimer(ms.getJeopardyTimerTs(), "JEOPARDY:" + ms.getMilestoneId(), timerService);
        ms.setJeopardyTimerTs(null);
        removeSingleTimer(ms.getBreachTimerTs(), "BREACH:" + ms.getMilestoneId(), timerService);
        ms.setBreachTimerTs(null);
        removeSingleTimer(ms.getPostFalloutWatchdogTs(), "POST_FALLOUT:" + ms.getMilestoneId(), timerService);
        ms.setPostFalloutWatchdogTs(null);
    }

    private void cancelAllEntityTimers(EntityState state, TimerService timerService) throws Exception {
        for (MilestoneState ms : state.getMilestones().values()) {
            cancelMilestoneTimers(ms, timerService);
        }
    }

    private void removeSingleTimer(Long ts, String entry, TimerService timerService) throws Exception {
        if (ts == null) {
            return;
        }
        String existing = activeTimersState.get(ts);
        if (existing == null) {
            timerService.deleteEventTimeTimer(ts);
            return;
        }
        Set<String> set = new LinkedHashSet<>(Arrays.asList(existing.split(",")));
        set.remove(entry);
        if (set.isEmpty()) {
            activeTimersState.remove(ts);
            timerService.deleteEventTimeTimer(ts);
        } else {
            activeTimersState.put(ts, String.join(",", set));
        }
    }

    // =========================================================================
    // Entity Rollup & EntityMutation Construction
    // =========================================================================

    static final String PENDING_CLOSE_AT = "pending_close_at";
    static final String PENDING_CLOSE_EVENT = "pending_close_event";

    /** Completes the closing step held back earlier, at the later of its first close request and its last dependency. */
    private EntityMutation applyPendingClose(BlueprintSpec bp, EntityState state, CanonicalEvent event, EngineContext ctx)
            throws Exception {
        for (StepSpec step : bp.getSteps()) {
            if (!step.isTerminalMilestone()) {
                continue;
            }
            MilestoneState ms = state.getMilestones().get(step.getStepId());
            if (ms == null || "COMPLETED".equals(ms.getStatus()) || !dependenciesDone(bp, state, step)) {
                continue;
            }
            long closeAt = Math.max(Long.parseLong(state.getAttributes().get(PENDING_CLOSE_AT)),
                    latestDependencyCompletion(bp, state, step));
            if (ms.getStartedAtMs() == null) {
                ms.setStartedAtMs(closeAt);
            }
            ms.setCompletedAtMs(closeAt);
            ms.setStatus("COMPLETED");
            boolean late = settleOutcome(ms);
            if (late) {
                ensureCaseId(state, ms, closeAt);
            }
            ms.setDurationMs(Math.max(0L, closeAt - ms.getStartedAtMs() - ms.getPausedDurationMs()));
            ms.setLastEventTimeMs(Math.max(ms.getLastEventTimeMs(), closeAt));
            cancelMilestoneTimers(ms, ctx.timerService());
            state.setEntityStatus("COMPLETED");
            state.setClosedAtMs(closeAt);
            cancelAllEntityTimers(state, ctx.timerService());
            state.getAttributes().remove(PENDING_CLOSE_AT);
            state.getAttributes().remove(PENDING_CLOSE_EVENT);
            recomputeEntityRollup(state);
            EntityMutation m = buildMutation(state, ms, true, late, late ? REASON_COMPLETED_AFTER_BREACH : null,
                    late ? completedLateMessage(ms) : null, "MILESTONE_UPDATED", event.getRelatedLinks());
            if (late) {
                m.setAlertPagingSuppressed(true);
            }
            return m;
        }
        return null;
    }

    /** The latest completion time among the steps this step depends on, directly or not (0 when none). */
    static long latestDependencyCompletion(BlueprintSpec bp, EntityState state, StepSpec step) {
        java.util.Map<String, StepSpec> byId = new java.util.HashMap<>();
        for (StepSpec s : bp.getSteps()) {
            byId.put(s.getStepId(), s);
        }
        java.util.Deque<String> todo = new java.util.ArrayDeque<>(step.getDependsOn() == null ? List.of() : step.getDependsOn());
        java.util.Set<String> seen = new java.util.HashSet<>();
        long latest = 0L;
        while (!todo.isEmpty()) {
            String id = todo.pop();
            if (!seen.add(id)) {
                continue;
            }
            MilestoneState dep = state.getMilestones().get(id);
            if (dep != null && dep.getCompletedAtMs() != null) {
                latest = Math.max(latest, dep.getCompletedAtMs());
            }
            StepSpec depStep = byId.get(id);
            if (depStep != null && depStep.getDependsOn() != null) {
                todo.addAll(depStep.getDependsOn());
            }
        }
        return latest;
    }

    /** True when every step the given step depends on, directly or not, is completed, skipped or cancelled. */
    static boolean dependenciesDone(BlueprintSpec bp, EntityState state, StepSpec step) {
        java.util.Map<String, StepSpec> byId = new java.util.HashMap<>();
        for (StepSpec s : bp.getSteps()) {
            byId.put(s.getStepId(), s);
        }
        java.util.Deque<String> todo = new java.util.ArrayDeque<>(step.getDependsOn() == null ? List.of() : step.getDependsOn());
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            String id = todo.pop();
            if (!seen.add(id)) {
                continue;
            }
            MilestoneState dep = state.getMilestones().get(id);
            String st = dep == null ? "PENDING" : dep.getStatus();
            if (!"COMPLETED".equals(st) && !"SKIPPED".equals(st) && !"CANCELLED".equals(st)) {
                return false;
            }
            StepSpec depStep = byId.get(id);
            if (depStep != null && depStep.getDependsOn() != null) {
                todo.addAll(depStep.getDependsOn());
            }
        }
        return true;
    }

    private static void recomputeEntityRollup(EntityState state) {
        if ("COMPLETED".equals(state.getEntityStatus()) || "CANCELLED".equals(state.getEntityStatus())) {
            if (!state.isHasActiveFallout()) {
                state.setJeopardySeverity("NONE");
            }
            return;
        }

        String worstStatus = "IN_PROGRESS";
        String worstSeverity = "NONE";
        double maxBreachProb = 0.0;
        boolean anyPaused = false;
        boolean anyNonPausedActive = false;

        for (MilestoneState ms : state.getMilestones().values()) {
            maxBreachProb = Math.max(maxBreachProb, ms.getBreachProbability());
            String st = ms.getStatus();
            if ("BREACHED".equals(st)) {
                worstStatus = "BREACHED";
                worstSeverity = "BREACHED";
                anyNonPausedActive = true;
            } else if ("IN_FALLOUT".equals(st)) {
                if (!"BREACHED".equals(worstStatus)) {
                    worstStatus = "IN_FALLOUT";
                }
                if (!"BREACHED".equals(worstSeverity)) {
                    worstSeverity = "JEOPARDY";
                }
                anyNonPausedActive = true;
            } else if ("JEOPARDY".equals(st)) {
                if (!"BREACHED".equals(worstStatus) && !"IN_FALLOUT".equals(worstStatus)) {
                    worstStatus = "JEOPARDY";
                }
                if (!"BREACHED".equals(worstSeverity)) {
                    worstSeverity = "JEOPARDY";
                }
                anyNonPausedActive = true;
            } else if ("WARNING".equals(st)) {
                if ("IN_PROGRESS".equals(worstStatus)) {
                    worstStatus = "WARNING";
                }
                if ("NONE".equals(worstSeverity)) {
                    worstSeverity = "WARNING";
                }
                anyNonPausedActive = true;
            } else if ("PAUSED".equals(st)) {
                anyPaused = true;
            } else if ("IN_PROGRESS".equals(st)) {
                anyNonPausedActive = true;
            }
        }

        if (state.isHasActiveFallout()) {
            if (!"BREACHED".equals(worstStatus)) {
                worstStatus = "IN_FALLOUT";
            }
            if (!"BREACHED".equals(worstSeverity)) {
                worstSeverity = "JEOPARDY";
            }
        } else if (anyPaused && !anyNonPausedActive && "IN_PROGRESS".equals(worstStatus)) {
            worstStatus = "PAUSED";
        }

        state.setEntityStatus(worstStatus);
        state.setJeopardySeverity(worstSeverity);
        state.setBreachProbability(maxBreachProb);
    }

    private static EntityMutation buildMutation(
            EntityState state,
            MilestoneState ms,
            boolean emitTelemetry,
            boolean hasJeopardyAlert,
            String alertReasonCode,
            String alertMessage,
            String deltaEventType,
            List<RelatedLink> newlyDiscoveredLinks) {
        EntityMutation m = new EntityMutation();
        m.setEntityKey(state.getEntityKey());
        m.setCreatedAtMs(state.getCreatedAtMs());
        m.setEntityLevel(state.getEntityLevel());
        m.setOrderFamily(state.getOrderFamily());
        m.setOrderType(state.getOrderType());
        m.setItemType(state.getItemType());
        m.setParentEntityKey(state.getParentEntityKey());
        m.setCustomerId(state.getCustomerId());
        m.setSubscriberId(state.getSubscriberId());
        m.setAccountType(state.getAccountType());
        m.setChannel(state.getChannel());
        m.setRegion(state.getRegion());
        m.setJourneyId(state.getJourneyId());
        m.setBlueprintId(state.getBlueprintId());
        m.setBlueprintVersion(state.getBlueprintVersion());
        m.setEntityStatus(state.getEntityStatus());
        m.setJeopardySeverity(state.getJeopardySeverity());
        m.setHasActiveFallout(state.isHasActiveFallout());
        m.setPredictedP50AtMs(state.getPredictedP50AtMs());
        m.setPredictedP90AtMs(state.getPredictedP90AtMs());
        m.setBreachProbability(state.getBreachProbability());
        m.setAttributes(new HashMap<>(state.getAttributes()));
        m.setLastEventTimeMs(state.getLastEventTimeMs());
        m.setClosedAtMs(state.getClosedAtMs());
        m.setTotalEntityFalloutDurationMs(state.getTotalFalloutDurationMs());

        if (ms != null) {
            m.setMilestoneId(ms.getMilestoneId());
            m.setTemplateId(ms.getTemplateId());
            m.setDisplayName(ms.getDisplayName());
            m.setSequenceNo(ms.getSequenceNo());
            m.setMilestoneStatus(ms.getStatus());
            m.setDomain(ms.getDomain());
            m.setStartedAtMs(ms.getStartedAtMs());
            m.setCompletedAtMs(ms.getCompletedAtMs());
            m.setPausedAtMs(ms.getPausedAtMs());
            m.setPausedDurationMs(ms.getPausedDurationMs());
            m.setSlaWarningAtMs(ms.getSlaWarningAtMs());
            m.setSlaJeopardyAtMs(ms.getSlaJeopardyAtMs());
            m.setSlaBreachAtMs(ms.getSlaBreachAtMs());
            m.setHardMinMs(ms.getHardMinMs());
            m.setHardMaxMs(ms.getHardMaxMs());
            m.setRetryCount(ms.getRetryCount());
            m.setLastErrorCode(ms.getLastErrorCode());
            m.setDurationMs(ms.getDurationMs());
            m.setMilestoneBreached(isBreached(ms));
            m.setBreachedAtMs(ms.getBreachedAtMs());
            if (hasJeopardyAlert) {
                m.setCaseId(ms.getCaseId());
            }
        }

        m.setEmitTelemetry(emitTelemetry);
        m.setHasJeopardyAlert(hasJeopardyAlert);
        if (hasJeopardyAlert && isBlank(m.getCaseId())) {
            m.setCaseId("CASE-" + state.getEntityKey() + "-ENTITY");
        }
        m.setAlertReasonCode(alertReasonCode);
        m.setAlertMessage(alertMessage);
        m.setDeltaEventType(deltaEventType);

        if (newlyDiscoveredLinks != null && !newlyDiscoveredLinks.isEmpty()) {
            m.setRelatedLinks(new ArrayList<>(newlyDiscoveredLinks));
        }

        return m;
    }

    private CompiledBlueprintRegistry currentRegistry(EngineContext ctx) {
        return cachedRegistry != null ? cachedRegistry : CompiledBlueprintRegistry.empty();
    }

    private void refreshRegistry(String bundleJson) {
        this.cachedRegistry = CompiledBlueprintRegistry.parse(bundleJson, this.cachedRegistry);
        this.lastBundleJson = bundleJson;
    }

    private static MilestoneState createPendingMilestone(StepSpec step) {
        MilestoneState ms = new MilestoneState();
        ms.setMilestoneId(step.getStepId());
        ms.setTemplateId(step.getTemplateId());
        ms.setDisplayName(step.getDisplayName());
        ms.setSequenceNo(step.getSequenceNo());
        ms.setDomain(step.getDomain());
        ms.setStatus("PENDING");
        ms.setTerminalMilestone(step.isTerminalMilestone());
        ms.setPausableByChangeOrder(step.isPausableByChangeOrder());
        if (step.getEffectiveSla() != null) {
            ms.setHardMinMs(step.getEffectiveSla().getHardMinMs());
            ms.setHardMaxMs(step.getEffectiveSla().getHardMaxMs());
        }
        return ms;
    }

    /** Case reason for a breach decided by a completion that arrived after the deadline (004/FR-046). */
    public static final String REASON_COMPLETED_AFTER_BREACH = "COMPLETED_AFTER_BREACH";

    /**
     * Decides a completed milestone's SLA outcome in event time (004/FR-046): breached exactly when it completed after
     * its hard-max deadline, whichever arrived first, the breach timer or the completion.
     *
     * @return true when this call newly records a breach (the completion came first; nobody was told yet)
     */
    static boolean settleOutcome(MilestoneState ms) {
        Long done = ms.getCompletedAtMs();
        Long due = ms.getSlaBreachAtMs();
        if (done == null || due == null) {
            return false;
        }
        boolean late = done > due;
        boolean newly = late && !ms.isBreached();
        ms.setBreached(late);
        ms.setBreachedAtMs(late ? due : null);
        return newly;
    }

    /** Breached now or completed late; a milestone stored before 004/FR-046 only has the BREACHED status. */
    /** 004/FR-049: the status a milestone returns to when its fallout is resolved: its SLA health, not a reset. */
    static String statusAfterFallout(MilestoneState ms) {
        if (isBreached(ms)) {
            return "BREACHED";
        }
        return ms.getRiskLevel() != null ? ms.getRiskLevel() : "IN_PROGRESS";
    }

    static boolean isBreached(MilestoneState ms) {
        return ms.isBreached() || "BREACHED".equals(ms.getStatus());
    }

    private static String completedLateMessage(MilestoneState ms) {
        long late = ms.getCompletedAtMs() - ms.getSlaBreachAtMs();
        return "Milestone '" + ms.getDisplayName() + "' completed " + Math.max(1L, late / 60_000L)
                + " min after its breach deadline";
    }

    private static void ensureCaseId(EntityState state, MilestoneState ms, long nowMs) {
        if (ms.getCaseId() == null) {
            ms.setCaseId("CASE-" + state.getEntityKey() + "-" + ms.getMilestoneId());
            ms.setCaseOpenedAtMs(nowMs);
        }
    }

    private static boolean isCrossOrderEvent(String eventType) {
        if (eventType == null) {
            return false;
        }
        return EVENT_CROSS_ORDER_PAUSE.equalsIgnoreCase(eventType)
                || EVENT_CROSS_ORDER_RESUME.equalsIgnoreCase(eventType)
                || EVENT_CROSS_ORDER_CANCEL.equalsIgnoreCase(eventType);
    }

    private static boolean isActiveMilestoneStatus(String status) {
        return "IN_PROGRESS".equals(status)
                || "WARNING".equals(status)
                || "JEOPARDY".equals(status)
                || "IN_FALLOUT".equals(status);
    }

    private static String normalizeEntityLevel(String entityLevel, String semanticLevel) {
        if ("ORDER_ITEM".equalsIgnoreCase(entityLevel) || "ORDER_ITEM".equalsIgnoreCase(semanticLevel)) {
            return "ORDER_ITEM";
        }
        return "ORDER";
    }

    private static String normalizeFalloutStatus(String falloutStatus, String eventType) {
        String candidate = firstNonBlank(falloutStatus, eventType, "OPEN").toUpperCase(Locale.ROOT);
        if (candidate.contains("RESOLV") || "PROCESS_COMPLETED".equals(candidate)) {
            return "RESOLVED";
        }
        if (candidate.contains("CANCEL")) {
            return "CANCELLED";
        }
        if (candidate.contains("RETRY")) {
            return "RETRYING";
        }
        if (candidate.contains("QUEUE")
                || candidate.contains("ASSIGN")
                || candidate.contains("ESCALAT")
                || "TASK_CREATED".equals(candidate)
                || "TASK_ASSIGNED".equals(candidate)) {
            return "IN_QUEUE";
        }
        if ("PROCESS_STARTED".equals(candidate) || "ACTIVITY_STARTED".equals(candidate)) {
            return "OPEN";
        }
        return "OPEN";
    }

    private static String computeFalloutSignature(
            MilestoneState targetMs,
            CanonicalEvent event,
            FalloutState existing,
            String effectiveErrorCode) {
        String stepKey = firstNonBlank(
                targetMs != null ? targetMs.getTemplateId() : null,
                targetMs != null ? targetMs.getMilestoneId() : null,
                event != null ? event.getFailedTemplateId() : null,
                existing != null ? existing.getTemplateId() : null,
                existing != null ? existing.getMilestoneId() : null,
                event != null ? event.getFailedActivityId() : null,
                existing != null ? existing.getFailedActivityId() : null,
                "ANY");
        String errKey = firstNonBlank(
                effectiveErrorCode,
                event != null ? event.getErrorCode() : null,
                existing != null ? existing.getErrorCode() : null,
                "UNKNOWN");
        return stepKey.trim().toUpperCase(Locale.ROOT) + "::" + errKey.trim().toUpperCase(Locale.ROOT);
    }

    private static String deriveJourneyId(CanonicalEvent event) {
        String parentLinkJourney = deriveParentLinkJourneyId(event);
        if (!isBlank(parentLinkJourney)) {
            return parentLinkJourney;
        }
        if (!isBlank(event.getParentEntityKey())) {
            String parentRoot = extractRootOrderId(event.getParentEntityKey().trim());
            if (!isBlank(parentRoot)) {
                return parentRoot.startsWith("JRN-") ? parentRoot : "JRN-" + parentRoot;
            }
        }
        String selfRoot = extractRootOrderId(event.getEntityKey());
        if (!isBlank(selfRoot)) {
            return selfRoot.startsWith("JRN-") ? selfRoot : "JRN-" + selfRoot;
        }
        return null;
    }

    private static String deriveParentLinkJourneyId(CanonicalEvent event) {
        if (event == null || event.getRelatedLinks() == null) {
            return null;
        }
        for (RelatedLink l : event.getRelatedLinks()) {
            if (l == null || isBlank(l.getTargetEntityKey()) || isBlank(l.getRelationshipType())) {
                continue;
            }
            if (PARENT_LINK_TYPES.contains(l.getRelationshipType().trim().toUpperCase(Locale.ROOT))) {
                String rootOrderId = extractRootOrderId(l.getTargetEntityKey().trim());
                if (!isBlank(rootOrderId)) {
                    return rootOrderId.startsWith("JRN-") ? rootOrderId : "JRN-" + rootOrderId;
                }
            }
        }
        return null;
    }

    private static String extractRootOrderId(String entityKey) {
        if (isBlank(entityKey)) {
            return null;
        }
        int idx = entityKey.indexOf(':');
        return idx > 0 ? entityKey.substring(0, idx) : entityKey;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /**
     * Applies the stale-alert paging policy to every mutation emitted for one input (event or timer).
     *
     * <p>An alert is still fully recorded (status, jeopardy case, telemetry, UI delta). It is only marked
     * {@code alertPagingSuppressed} when the moment that triggered it ({@code alertMomentMs}: the SLA deadline or
     * the failure event's business time) is older than {@code thresholdMs} relative to wall-clock time. That
     * happens when Flink catches up on a backlog or replays after an outage; paging those to Teams would be a storm
     * of alerts nobody can act on.
     */
    static final class PagingPolicyCollector implements Collector<EntityMutation> {
        private final Collector<EntityMutation> delegate;
        private final long alertMomentMs;
        private final long nowMs;
        private final long thresholdMs;

        PagingPolicyCollector(Collector<EntityMutation> delegate, long alertMomentMs, long nowMs, long thresholdMs) {
            this.delegate = delegate instanceof PagingPolicyCollector p ? p.delegate : delegate;
            this.alertMomentMs = alertMomentMs;
            this.nowMs = nowMs;
            this.thresholdMs = thresholdMs;
        }

        static boolean isStale(long alertMomentMs, long nowMs, long thresholdMs) {
            return thresholdMs != Long.MAX_VALUE && nowMs - alertMomentMs > thresholdMs;
        }

        @Override
        public void collect(EntityMutation m) {
            if (m != null && m.isHasJeopardyAlert() && isStale(alertMomentMs, nowMs, thresholdMs)) {
                m.setAlertPagingSuppressed(true);
                if (m.getAttributes() == null) {
                    m.setAttributes(new HashMap<>());
                }
                m.getAttributes().put(ATTR_ALERT_PAGING_SUPPRESSED,
                        "STALE_LATE_DETECTION:" + Math.max(0L, (nowMs - alertMomentMs) / 1000L) + "s");
            }
            delegate.collect(m);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    /**
     * Stamps journey role and anchor order on every emitted mutation so PostgreSQL and ClickHouse can split
     * customer orders from companion workload (ADR-013). Derived from the entity's journey id and the current
     * workflow config, so no keyed-state schema change is needed.
     */
    static final class JourneyRoleCollector implements Collector<EntityMutation> {
        private final Collector<EntityMutation> delegate;
        private final CompiledBlueprintRegistry registry;

        JourneyRoleCollector(Collector<EntityMutation> delegate, CompiledBlueprintRegistry registry) {
            this.delegate = delegate;
            this.registry = registry;
        }

        @Override
        public void collect(EntityMutation m) {
            if (m != null && m.getJourneyRole() == null) {
                String workflowRole = registry != null ? registry.getWorkflowRole(m.getBlueprintId()) : null;
                JourneyRoles.Classification c =
                        JourneyRoles.classify(m.getEntityKey(), m.getJourneyId(), workflowRole);
                m.setJourneyRole(c.role());
                m.setAnchorOrderId(c.anchorOrderId());
            }
            delegate.collect(m);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
