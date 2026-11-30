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

    /** 003/FR-051: the step a counted trigger belongs to, as {@code templateId|START} or {@code templateId|COMPLETE}. */
    public static String key(String templateId, String phase) {
        return templateId + "|" + phase;
    }

    private record Counted(String key, CompiledBlueprintRegistry.TriggerSpec trigger) {
    }

    /** What the filter decided, and which steps' start or complete triggers the event matched (003/FR-051). */
    public record Verdict(Reason reason, List<String> steps) {
    }

    private final List<CompiledBlueprintRegistry.TriggerSpec> triggers;
    private final List<CompiledBlueprintRegistry.TriggerSpec> failTriggers;
    private final List<Counted> counted;

    private Relevance(List<CompiledBlueprintRegistry.TriggerSpec> triggers,
                      List<CompiledBlueprintRegistry.TriggerSpec> failTriggers, List<Counted> counted) {
        this.triggers = triggers;
        this.failTriggers = failTriggers;
        this.counted = counted;
    }

    /** From the registry built from every published configuration (the same one the engine uses). */
    public static Relevance of(CompiledBlueprintRegistry registry) {
        List<CompiledBlueprintRegistry.TriggerSpec> all = new ArrayList<>();
        List<CompiledBlueprintRegistry.TriggerSpec> fail = new ArrayList<>();
        List<Counted> counted = new ArrayList<>();
        if (registry != null) {
            for (CompiledBlueprintRegistry.TemplateSpec t : registry.getTemplates()) {
                add(all, counted, t.getStartTriggers(), key(t.getTemplateId(), "START"));
                add(all, counted, t.getCompleteTriggers(), key(t.getTemplateId(), "COMPLETE"));
                if (t.getFailTriggers() != null) {
                    all.addAll(t.getFailTriggers());
                    fail.addAll(t.getFailTriggers());
                }
            }
        }
        return new Relevance(List.copyOf(all), List.copyOf(fail), List.copyOf(counted));
    }

    private static void add(List<CompiledBlueprintRegistry.TriggerSpec> all, List<Counted> counted,
                            List<CompiledBlueprintRegistry.TriggerSpec> triggers, String key) {
        if (triggers == null) {
            return;
        }
        for (CompiledBlueprintRegistry.TriggerSpec t : triggers) {
            all.add(t);
            counted.add(new Counted(key, t));
        }
    }

    /** How many triggers the filter knows (0: nothing is dropped). */
    public int triggerCount() {
        return triggers.size();
    }

    public Reason why(CanonicalEvent e) {
        return judge(e).reason();
    }

    /**
     * The reason, plus every step whose start or complete trigger the event matches, whatever the reason (a fallout
     * can also complete a step). The steps feed the silent-trigger alarm (005/FR-085), so each trigger is tried.
     */
    public Verdict judge(CanonicalEvent e) {
        List<String> steps = List.of();
        for (Counted c : counted) {
            if (c.trigger().matches(e) && !steps.contains(c.key())) {
                if (steps.isEmpty()) {
                    steps = new ArrayList<>(2);
                }
                steps.add(c.key());
            }
        }
        return new Verdict(reason(e, !steps.isEmpty()), steps);
    }

    private Reason reason(CanonicalEvent e, boolean matchedStep) {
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
        return matchedStep || CompiledBlueprintRegistry.matchesAnyTrigger(failTriggers, e) ? Reason.TRIGGER : Reason.NONE;
    }
}
