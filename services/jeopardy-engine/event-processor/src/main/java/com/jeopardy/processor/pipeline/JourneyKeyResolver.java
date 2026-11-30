package com.jeopardy.processor.pipeline;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.JourneyKeys;
import com.jeopardy.engine.store.ProcessRegistryStore;
import com.jeopardy.engine.store.ProcessRegistryStore.Entry;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Finds the journey of every canonical event (spec 003, FR-012, FR-013). Port of Flink's Stage 2 correlator, without
 * the in-memory out-of-order buffer: what can't be resolved now is parked and retried by
 * {@link com.jeopardy.processor.retry.CorrelationRetryWorker}, which survives restarts.
 *
 * <ol>
 *   <li>Events with an entity key (business key) get its journey key directly, and register their process.</li>
 *   <li>Others are resolved from a cache, then the registry: the process itself, then up its parents (depth 6).</li>
 *   <li>Every Flowable event with both process ids registers its parent link, so grandchildren can walk up.</li>
 * </ol>
 *
 * <p>Thread-safe; one per app. Registrations are collected by the caller and written once per batch, before the
 * batch's offsets are committed.
 */
public final class JourneyKeyResolver {

    /** What a process resolves to. Never changes once known, so caching it for hours is safe. */
    record Resolved(String journeyKey, String entityKey, String entityLevel) {
    }

    private final ProcessRegistryStore registry;
    private final int maxDepth;
    private final Cache<String, Resolved> resolved;
    private final Cache<String, String> knownLinks;
    private final Cache<String, Boolean> recentMisses;

    public JourneyKeyResolver(ProcessRegistryStore registry, int maxDepth, long cacheSize, Duration cacheTtl) {
        this.registry = registry;
        this.maxDepth = maxDepth;
        this.resolved = Caffeine.newBuilder().maximumSize(cacheSize).expireAfterAccess(cacheTtl).build();
        this.knownLinks = Caffeine.newBuilder().maximumSize(cacheSize).expireAfterAccess(cacheTtl).build();
        // A process that can't be resolved is usually seen many times in one batch; ask MongoDB once.
        this.recentMisses = Caffeine.newBuilder().maximumSize(100_000).expireAfterWrite(Duration.ofSeconds(1)).build();
    }

    /**
     * Resolves one event in place (entity key, level and journey key) and adds the registry writes it implies to
     * {@code registrations}.
     */
    public Resolution resolve(CanonicalEvent ev, List<Entry> registrations) {
        String pid = blankToNull(ev.getProcessInstanceId());
        String parent = blankToNull(ev.getParentProcessInstanceId());

        if (!ev.isNeedsCorrelation() && JourneyKeys.of(ev) != null) {
            Resolved r = new Resolved(JourneyKeys.of(ev), ev.getEntityKey(), ev.getEntityLevel());
            if (pid != null && ev.isRegisterInBpmnRegistry()) {
                if (!r.equals(resolved.getIfPresent(pid))) {
                    registrations.add(new Entry(pid, parent, r.journeyKey(), r.journeyKey(),
                            ev.getProcessDefinitionKey(), r.entityKey(), r.entityLevel()));
                    knownLinks.put(pid, parent == null ? "" : parent);
                }
                resolved.put(pid, r);
            } else {
                registerLink(pid, parent, ev, registrations);
            }
            return Resolution.BUSINESS_KEY;
        }

        registerLink(pid, parent, ev, registrations);
        Resolved r = lookup(pid, parent);
        if (r == null) {
            return Resolution.UNRESOLVED;
        }
        ev.setEntityKey(r.entityKey());
        ev.setEntityLevel(r.entityLevel());
        if (ev.getSemanticLevel() == null || ev.getSemanticLevel().isBlank()) {
            ev.setSemanticLevel(r.entityLevel());
        }
        ev.setNeedsCorrelation(false);
        if (pid != null) {
            resolved.put(pid, r);
            if (ev.isRegisterInBpmnRegistry()) {
                registrations.add(new Entry(pid, parent, r.journeyKey(), null, ev.getProcessDefinitionKey(),
                        r.entityKey(), r.entityLevel()));
            }
        }
        return Resolution.PROCESS_LOOKUP;
    }

    private Resolved lookup(String pid, String parent) {
        Resolved r = pid == null ? null : resolved.getIfPresent(pid);
        if (r == null && parent != null) {
            r = resolved.getIfPresent(parent);
        }
        if (r != null) {
            return r;
        }
        if (pid == null && parent == null) {
            return null;
        }
        String missKey = pid + "|" + parent;
        if (recentMisses.getIfPresent(missKey) != null) {
            return null;
        }
        Optional<ProcessRegistryStore.Resolution> found = registry.resolve(pid, parent, maxDepth);
        if (found.isEmpty()) {
            recentMisses.put(missKey, Boolean.TRUE);
            return null;
        }
        Entry e = found.get().entry();
        r = new Resolved(e.journeyKey(), e.entityKey(), e.entityLevel());
        if (parent != null) {
            resolved.put(parent, r);
        }
        return r;
    }

    private void registerLink(String pid, String parent, CanonicalEvent ev, List<Entry> registrations) {
        if (pid == null || parent == null) {
            return;
        }
        if (!Objects.equals(knownLinks.getIfPresent(pid), parent)) {
            registrations.add(new Entry(pid, parent, null, null, ev.getProcessDefinitionKey()));
            knownLinks.put(pid, parent);
        }
    }

    /** Forgets cached registry knowledge, e.g. after a failed batch whose registrations were never written. */
    public void invalidate(List<Entry> registrations) {
        for (Entry e : registrations) {
            resolved.invalidate(e.processInstanceId());
            knownLinks.invalidate(e.processInstanceId());
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
