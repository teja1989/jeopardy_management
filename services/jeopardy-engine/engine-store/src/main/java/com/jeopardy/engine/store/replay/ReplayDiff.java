package com.jeopardy.engine.store.replay;

import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a replay changes in one journey (spec 006, FR-003): per entity and milestone, status, completion, breach
 * deadline and whether it is breached, before and after; and the journey's counts.
 */
public final class ReplayDiff {

    private ReplayDiff() {
    }

    /** A milestone is breached when it is marked so, or completed after its breach deadline. */
    static boolean breached(EntityState.MilestoneState m) {
        if (m == null) {
            return false;
        }
        if ("BREACHED".equals(m.getStatus())) {
            return true;
        }
        return m.getCompletedAtMs() != null && m.getSlaBreachAtMs() != null && m.getCompletedAtMs() > m.getSlaBreachAtMs();
    }

    public record Summary(int breachesClosed, int breachesAdded, boolean changed) {
    }

    public static Document compute(String journeyKey, Map<String, JourneySnapshot> before, Map<String, JourneySnapshot> after) {
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        int closed = 0;
        int added = 0;
        boolean changed = false;
        List<Document> entities = new ArrayList<>();
        for (String key : keys) {
            EntityState b = state(before.get(key));
            EntityState a = state(after.get(key));
            Set<String> ms = new LinkedHashSet<>();
            if (b != null) {
                ms.addAll(b.getMilestones().keySet());
            }
            if (a != null) {
                ms.addAll(a.getMilestones().keySet());
            }
            List<Document> milestones = new ArrayList<>();
            boolean entityChanged = !Objects.equals(status(b), status(a)) || !Objects.equals(version(b), version(a));
            for (String id : ms) {
                EntityState.MilestoneState mb = b == null ? null : b.getMilestones().get(id);
                EntityState.MilestoneState ma = a == null ? null : a.getMilestones().get(id);
                boolean wasBreached = breached(mb);
                boolean isBreached = breached(ma);
                // a deadline only matters while the milestone can still miss it: once both sides completed at the same
                // time with the same breached outcome, a different (or missing) deadline changes nothing the business sees
                boolean doneBoth = completed(mb) != null && completed(ma) != null;
                boolean same = Objects.equals(mStatus(mb), mStatus(ma)) && Objects.equals(completed(mb), completed(ma))
                        && (doneBoth || Objects.equals(breachAt(mb), breachAt(ma))) && wasBreached == isBreached;
                if (wasBreached && !isBreached) {
                    closed++;
                }
                if (!wasBreached && isBreached) {
                    added++;
                }
                entityChanged |= !same;
                milestones.add(new Document("milestoneId", id)
                        .append("displayName", ma != null ? ma.getDisplayName() : mb != null ? mb.getDisplayName() : id)
                        .append("before", side(mb, wasBreached)).append("after", side(ma, isBreached)).append("changed", !same));
            }
            changed |= entityChanged;
            entities.add(new Document("entityKey", key).append("changed", entityChanged)
                    .append("statusBefore", status(b)).append("statusAfter", status(a))
                    .append("workflowBefore", workflow(b)).append("workflowAfter", workflow(a))
                    .append("milestones", milestones));
        }
        return new Document("journeyKey", journeyKey).append("changed", changed)
                .append("breachesClosed", closed).append("breachesAdded", added).append("entities", entities);
    }

    private static Document side(EntityState.MilestoneState m, boolean breached) {
        if (m == null) {
            return null;
        }
        return new Document("status", m.getStatus()).append("completedAt", date(m.getCompletedAtMs()))
                .append("breachAt", date(m.getSlaBreachAtMs())).append("breached", breached);
    }

    private static EntityState state(JourneySnapshot s) {
        return s == null ? null : s.state();
    }

    private static String status(EntityState s) {
        return s == null ? null : s.getEntityStatus();
    }

    private static Integer version(EntityState s) {
        return s == null || s.getBlueprintId() == null ? null : s.getBlueprintVersion();
    }

    private static String workflow(EntityState s) {
        return s == null || s.getBlueprintId() == null ? null : s.getBlueprintId() + " v" + s.getBlueprintVersion();
    }

    private static String mStatus(EntityState.MilestoneState m) {
        return m == null ? null : m.getStatus();
    }

    private static Long completed(EntityState.MilestoneState m) {
        return m == null ? null : m.getCompletedAtMs();
    }

    private static Long breachAt(EntityState.MilestoneState m) {
        return m == null ? null : m.getSlaBreachAtMs();
    }

    private static Date date(Long ms) {
        return ms == null ? null : new Date(ms);
    }
}
