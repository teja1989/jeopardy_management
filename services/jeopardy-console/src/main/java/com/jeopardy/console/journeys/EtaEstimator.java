package com.jeopardy.console.journeys;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.store.ConfigStore;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Estimated completion of an order or item from its remaining steps (spec 005, FR-080). Done steps end when they
 * completed; a running step ends at its start plus the step's expected duration, or now if it is already past that; a
 * step not started yet starts when the steps it depends on end (or now) and takes its expected duration. The entity's
 * estimate is its latest step; an order's is the latest of itself and its items (TrackerService). The P90 uses each
 * step's warning time instead of its expected duration. Replaces the engine's prediction, which was only the ETA of
 * the step that started last.
 */
public final class EtaEstimator {

    private static final Logger LOG = LoggerFactory.getLogger(EtaEstimator.class);
    private static final Set<String> DONE = Set.of("COMPLETED", "SKIPPED", "CANCELLED");
    static final long REFRESH_MS = 30_000;

    private static volatile MongoDatabase db;
    private static volatile CompiledBlueprintRegistry registry;
    private static volatile int registryVersion = -1;
    private static volatile long checkedAt;

    private EtaEstimator() {
    }

    /** Called once by the repository; without it estimates are null (unit tests use {@link #estimate}). */
    static void init(MongoDatabase database) {
        db = database;
    }

    /** P50 and P90 for a view document, or null when it has no workflow or the workflow is unknown. */
    static Instant[] forView(Document view) {
        if (view == null || view.getString("blueprintId") == null) {
            return null;
        }
        if (view.getDate("closedAt") != null) {
            Instant c = view.getDate("closedAt").toInstant();
            return new Instant[]{c, c};
        }
        CompiledBlueprintRegistry r = registry();
        if (r == null) {
            return null;
        }
        CompiledBlueprintRegistry.BlueprintSpec bp;
        try {
            Number v = view.get("blueprintVersion", Number.class);
            bp = r.getExactBlueprintVersion(view.getString("blueprintId"), v == null ? 1 : v.intValue());
        } catch (RuntimeException e) {
            return null;
        }
        return bp == null ? null : estimate(view, bp, System.currentTimeMillis());
    }

    private static CompiledBlueprintRegistry registry() {
        MongoDatabase d = db;
        if (d == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (registry == null || now - checkedAt > REFRESH_MS) {
            synchronized (EtaEstimator.class) {
                if (registry == null || now - checkedAt > REFRESH_MS) {
                    checkedAt = now;
                    try {
                        ConfigStore configs = new ConfigStore(d);
                        int latest = configs.latest().map(ConfigStore.Publication::bundleVersion).orElse(-1);
                        if (latest != registryVersion && latest >= 0) {
                            registry = configs.buildRegistry();
                            registryVersion = latest;
                        }
                    } catch (RuntimeException e) {
                        LOG.warn("Could not load workflows for estimates: {}", e.getMessage());
                    }
                }
            }
        }
        return registry;
    }

    /** The estimate itself: pure, for tests. */
    static Instant[] estimate(Document view, CompiledBlueprintRegistry.BlueprintSpec bp, long nowMs) {
        Map<String, Document> ms = new HashMap<>();
        for (Document m : view.getList("milestones", Document.class, List.of())) {
            ms.put(m.getString("milestoneId"), m);
        }
        List<CompiledBlueprintRegistry.StepSpec> steps = bp.getSteps();
        Map<String, long[]> end = new HashMap<>();
        for (int pass = 0; pass < steps.size() + 1 && end.size() < steps.size(); pass++) {
            for (CompiledBlueprintRegistry.StepSpec s : steps) {
                if (end.containsKey(s.getStepId())) {
                    continue;
                }
                Document m = ms.get(s.getStepId());
                long[] d = durations(s);
                String status = m == null ? "PENDING" : String.valueOf(m.getString("status"));
                if (DONE.contains(status)) {
                    long at = time(m, "completedAt", time(m, "startedAt", 0L));
                    end.put(s.getStepId(), new long[]{at, at});
                    continue;
                }
                Long started = m == null ? null : time(m, "startedAt", null);
                if (started != null) {
                    end.put(s.getStepId(), new long[]{Math.max(started + d[0], nowMs), Math.max(started + d[1], nowMs)});
                    continue;
                }
                long after50 = nowMs;
                long after90 = nowMs;
                boolean ready = true;
                for (String dep : s.getDependsOn() == null ? List.<String>of() : s.getDependsOn()) {
                    long[] e = end.get(dep);
                    if (e == null) {
                        ready = false;
                        break;
                    }
                    after50 = Math.max(after50, e[0]);
                    after90 = Math.max(after90, e[1]);
                }
                if (ready) {
                    end.put(s.getStepId(), new long[]{after50 + d[0], after90 + d[1]});
                }
            }
        }
        long p50 = nowMs;
        long p90 = nowMs;
        for (long[] e : end.values()) {
            p50 = Math.max(p50, e[0]);
            p90 = Math.max(p90, e[1]);
        }
        return new Instant[]{Instant.ofEpochMilli(p50), Instant.ofEpochMilli(Math.max(p50, p90))};
    }

    /** Expected and warning durations of a step (expected falls back to warning, warning to 1.5 x expected). */
    static long[] durations(CompiledBlueprintRegistry.StepSpec s) {
        CompiledBlueprintRegistry.SlaSpec sla = s.getEffectiveSla();
        if (sla == null) {
            return new long[]{0, 0};
        }
        long expected = sla.getExpectedMs() > 0 ? sla.getExpectedMs() : Math.max(0, sla.getWarningMs());
        long warning = sla.getWarningMs() > expected ? sla.getWarningMs() : (long) (expected * 1.5);
        return new long[]{expected, warning};
    }

    private static Long time(Document m, String field, Long dflt) {
        Date d = m == null ? null : m.getDate(field);
        return d == null ? dflt : Long.valueOf(d.getTime());
    }
}
