package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.model.CanonicalEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 003/FR-019: which signal events the journey path needs. The OMS sends millions of events; after the adapter's noise
 * filter, only these can change what Jeopardy shows, so only these go on to the engine and MongoDB:
 * <ol>
 *   <li>an event matching a start, complete or fail trigger of any milestone template the engine knows
 *       ({@link Reason#TRIGGER}), exactly as {@link JourneyEngine} matches them;</li>
 *   <li>whatever the workflow says: fallouts ({@link Reason#FALLOUT}), failures the adapter detected
 *       ({@link Reason#FAILURE}), cancellations ({@link Reason#CANCEL}), and process start, completion and
 *       cancellation ({@link Reason#PROCESS}). The last are not needed for any final state (the triggers that follow
 *       create the same records); they are kept, at 2-3 events per process, so an item shows as Not started as soon as
 *       its process starts and its creation time is right.</li>
 * </ol>
 * Links between orders are not a reason on their own: adapters repeat a process's links on every one of its events,
 * so that would keep nearly everything; the process start and the triggers already carry them (proved by
 * RelevanceEquivalenceTest). Everything else (a task no workflow tracks) is {@link Reason#NONE}: it stays in the raw archive, refreshes the
 * order's last-activity time, and goes no further. With no workflow loaded at all, every event is relevant: the filter
 * never drops on missing configuration.
 */
public final class Relevance {

    public enum Reason {
        TRIGGER, FALLOUT, FAILURE, CANCEL, PROCESS, NO_CONFIG, NONE;

        public boolean relevant() {
            return this != NONE;
        }
    }

    static final Set<String> PROCESS_LIFECYCLE = Set.of("PROCESS_STARTED", "PROCESS_COMPLETED", "PROCESS_CANCELLED",
            "PROCESS_TERMINATED");

    private final List<CompiledBlueprintRegistry.TriggerSpec> triggers;

    private Relevance(List<CompiledBlueprintRegistry.TriggerSpec> triggers) {
        this.triggers = triggers;
    }

    /** From the registry built from every published configuration (the same one the engine uses). */
    public static Relevance of(CompiledBlueprintRegistry registry) {
        List<CompiledBlueprintRegistry.TriggerSpec> all = new ArrayList<>();
        if (registry != null) {
            for (CompiledBlueprintRegistry.TemplateSpec t : registry.getTemplates()) {
                all.addAll(t.getStartTriggers());
                all.addAll(t.getCompleteTriggers());
                all.addAll(t.getFailTriggers());
            }
        }
        return new Relevance(List.copyOf(all));
    }

    /** How many triggers the filter knows (0: nothing is dropped). */
    public int triggerCount() {
        return triggers.size();
    }

    public Reason why(CanonicalEvent e) {
        if (e.isFalloutOverlay()) {
            return Reason.FALLOUT;
        }
        if (e.isDomainException()) {
            return Reason.FAILURE;
        }
        if (e.isLifecycleCancel()) {
            return Reason.CANCEL;
        }
        if (e.getEventType() != null && PROCESS_LIFECYCLE.contains(e.getEventType().toUpperCase(Locale.ROOT))) {
            return Reason.PROCESS;
        }
        if (triggers.isEmpty()) {
            return Reason.NO_CONFIG;
        }
        return CompiledBlueprintRegistry.matchesAnyTrigger(triggers, e) ? Reason.TRIGGER : Reason.NONE;
    }
}
