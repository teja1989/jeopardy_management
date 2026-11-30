package com.jeopardy.engine.store.replay;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code replay_jobs} and {@code replay_diffs} (spec 006, FR-001, FR-003, FR-009, FR-010). A job moves
 * DRY_RUN_REQUESTED → DRY_RUNNING → READY → APPLY_REQUESTED → APPLYING → APPLIED (or FAILED). The engine claims jobs
 * with a lease; a job whose lease expired (instance gone) is picked up again and resumes, because each journey's
 * progress is in its diff document.
 */
public final class ReplayJobStore {

    public static final String JOBS = "replay_jobs";
    public static final String DIFFS = "replay_diffs";
    public static final int MAX_ORDERS = 500;

    private final MongoCollection<Document> jobs;
    private final MongoCollection<Document> diffs;
    private final MongoCollection<Document> views;

    public ReplayJobStore(MongoDatabase db) {
        this.jobs = db.getCollection(JOBS);
        this.diffs = db.getCollection(DIFFS);
        this.views = db.getCollection("entity_views");
    }

    /** A dry-run request: {@code orders} (order numbers or entity keys) or {@code filter}. */
    public Document create(List<String> orders, Map<String, Object> filter, String requestedBy, int maxJourneys, Date now) {
        boolean byOrders = orders != null && !orders.isEmpty();
        if (byOrders == (filter != null && !filter.isEmpty())) {
            throw new IllegalArgumentException("give either order numbers or a filter");
        }
        if (byOrders && orders.size() > MAX_ORDERS) {
            throw new IllegalArgumentException("at most " + MAX_ORDERS + " order numbers per job; use a filter for more");
        }
        Document selection = byOrders ? new Document("orders", List.copyOf(orders)) : new Document("filter", new Document(filter));
        Document job = new Document("_id", "RPL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase())
                .append("status", "DRY_RUN_REQUESTED").append("selection", selection).append("maxJourneys", maxJourneys)
                .append("requestedBy", requestedBy).append("createdAt", now);
        jobs.insertOne(job);
        return job;
    }

    /** Claims the oldest job waiting for a phase, or one whose runner disappeared. */
    public Document claim(String owner, long leaseMs, Date now) {
        Bson waiting = Filters.in("status", "DRY_RUN_REQUESTED", "APPLY_REQUESTED");
        Bson orphaned = Filters.and(Filters.in("status", "DRY_RUNNING", "APPLYING"), Filters.lt("leaseUntil", now));
        Document d = jobs.findOneAndUpdate(Filters.or(waiting, orphaned),
                Updates.combine(Updates.set("leaseOwner", owner), Updates.set("leaseUntil", new Date(now.getTime() + leaseMs))),
                new FindOneAndUpdateOptions().sort(Sorts.ascending("createdAt")).returnDocument(ReturnDocument.AFTER));
        if (d == null) {
            return null;
        }
        String running = d.getString("status").startsWith("DRY_RUN") ? "DRY_RUNNING" : "APPLYING";
        jobs.updateOne(Filters.eq("_id", d.getString("_id")), Updates.combine(Updates.set("status", running),
                Updates.set(running.equals("DRY_RUNNING") ? "dryRunStartedAt" : "applyStartedAt", now)));
        return d.append("status", running);
    }

    public void renew(String jobId, String owner, long leaseMs, Date now) {
        jobs.updateOne(Filters.and(Filters.eq("_id", jobId), Filters.eq("leaseOwner", owner)),
                Updates.set("leaseUntil", new Date(now.getTime() + leaseMs)));
    }

    /** The journeys a job covers: the orders' journeys, or the filter's matches, capped. */
    public List<String> select(Document job) {
        Document sel = job.get("selection", Document.class);
        int cap = job.getInteger("maxJourneys", 10_000);
        Set<String> keys = new LinkedHashSet<>();
        if (sel.containsKey("orders")) {
            for (String o : sel.getList("orders", String.class)) {
                Document v = views.find(Filters.or(Filters.eq("_id", o), Filters.eq("journeyKey", o)))
                        .projection(new Document("journeyKey", 1)).first();
                keys.add(v != null ? v.getString("journeyKey") : o);
            }
            return new ArrayList<>(keys);
        }
        Document f = sel.get("filter", Document.class);
        List<Bson> and = new ArrayList<>();
        eq(and, "orderType", f.get("orderType"));
        eq(and, "blueprintId", f.get("blueprintId"));
        eq(and, "status", f.get("status"));
        if (Boolean.TRUE.equals(f.get("breachedOnly"))) {
            and.add(Filters.or(Filters.eq("milestones.status", "BREACHED"), Filters.eq("severity", "BREACHED")));
        }
        if (f.get("createdFrom") instanceof Date from) {
            and.add(Filters.gte("createdAt", from));
        }
        if (f.get("createdTo") instanceof Date to) {
            and.add(Filters.lt("createdAt", to));
        }
        if (and.isEmpty()) {
            throw new IllegalArgumentException("a filter needs at least one condition");
        }
        for (Document g : views.aggregate(List.of(Aggregates.match(Filters.and(and)),
                Aggregates.group("$journeyKey", Accumulators.min("first", "$createdAt")),
                Aggregates.sort(Sorts.ascending("first")), Aggregates.limit(cap)))) {
            keys.add(g.getString("_id"));
        }
        return new ArrayList<>(keys);
    }

    private static void eq(List<Bson> and, String field, Object v) {
        if (v != null && !String.valueOf(v).isBlank()) {
            and.add(Filters.eq(field, String.valueOf(v)));
        }
    }

    public void saveDiff(String jobId, Document diff, Date now) {
        String key = diff.getString("journeyKey");
        diffs.replaceOne(Filters.eq("_id", jobId + "|" + key),
                new Document(diff).append("_id", jobId + "|" + key).append("jobId", jobId).append("createdAt", now)
                        .append("changeType", changeType(diff)).append("applied", false),
                new ReplaceOptions().upsert(true));
    }

    static String changeType(Document diff) {
        if (diff.getString("refused") != null) {
            return "REFUSED";
        }
        return Boolean.TRUE.equals(diff.getBoolean("changed")) ? "CHANGED" : "UNCHANGED";
    }

    public boolean hasDiff(String jobId, String journeyKey) {
        return diffs.countDocuments(Filters.eq("_id", jobId + "|" + journeyKey)) > 0;
    }

    public boolean isApplied(String jobId, String journeyKey) {
        return diffs.countDocuments(Filters.and(Filters.eq("_id", jobId + "|" + journeyKey), Filters.eq("applied", true))) > 0;
    }

    /** Records what the apply actually did (it may differ from the dry-run when live events arrived). */
    public void markApplied(String jobId, Document appliedDiff, Date now) {
        String key = appliedDiff.getString("journeyKey");
        diffs.updateOne(Filters.eq("_id", jobId + "|" + key), Updates.combine(Updates.set("applied", true),
                Updates.set("appliedAt", now), Updates.set("appliedResult", appliedDiff),
                Updates.set("changeType", changeType(appliedDiff))), new com.mongodb.client.model.UpdateOptions().upsert(true));
    }

    /** Totals over a job's diffs, from the dry-run or from what was applied. */
    public Document summary(String jobId, boolean applied) {
        String prefix = applied ? "$appliedResult." : "$";
        List<Bson> stages = new ArrayList<>();
        stages.add(Aggregates.match(applied ? Filters.and(Filters.eq("jobId", jobId), Filters.eq("applied", true))
                : Filters.eq("jobId", jobId)));
        stages.add(Aggregates.group(null, Accumulators.sum("journeys", 1),
                Accumulators.sum("changed", new Document("$cond", List.of(new Document("$eq", List.of("$changeType", "CHANGED")), 1, 0))),
                Accumulators.sum("refused", new Document("$cond", List.of(new Document("$eq", List.of("$changeType", "REFUSED")), 1, 0))),
                Accumulators.sum("unchanged", new Document("$cond", List.of(new Document("$eq", List.of("$changeType", "UNCHANGED")), 1, 0))),
                Accumulators.sum("breachesClosed", new Document("$ifNull", List.of(prefix + "breachesClosed", 0))),
                Accumulators.sum("breachesAdded", new Document("$ifNull", List.of(prefix + "breachesAdded", 0)))));
        Document g = diffs.aggregate(stages).first();
        Document out = new Document("journeys", 0).append("changed", 0).append("unchanged", 0).append("refused", 0)
                .append("breachesClosed", 0).append("breachesAdded", 0);
        if (g != null) {
            g.remove("_id");
            out.putAll(g);
        }
        return out;
    }

    /** The configuration the dry-run used (spec 006, FR-009); apply refuses to run on any other. */
    public void recordBundleVersion(String jobId, int bundleVersion) {
        jobs.updateOne(Filters.eq("_id", jobId), Updates.set("bundleVersion", bundleVersion));
    }

    public void finish(String jobId, String status, Document summary, String error, Date now) {
        List<Bson> u = new ArrayList<>(List.of(Updates.set("status", status), Updates.unset("leaseOwner"), Updates.unset("leaseUntil")));
        if ("READY".equals(status)) {
            u.add(Updates.set("dryRun", summary));
            u.add(Updates.set("dryRunFinishedAt", now));
        } else if ("APPLIED".equals(status)) {
            u.add(Updates.set("applied", summary));
            u.add(Updates.set("finishedAt", now));
        } else {
            u.add(Updates.set("error", error));
            u.add(Updates.set("finishedAt", now));
        }
        jobs.updateOne(Filters.eq("_id", jobId), Updates.combine(u));
    }

    /** ADMIN approval (spec 006, FR-004): only a READY dry-run can be applied. */
    public boolean requestApply(String jobId, String approvedBy, Date now) {
        return jobs.updateOne(Filters.and(Filters.eq("_id", jobId), Filters.eq("status", "READY")), Updates.combine(
                Updates.set("status", "APPLY_REQUESTED"), Updates.set("approvedBy", approvedBy), Updates.set("approvedAt", now)))
                .getModifiedCount() == 1;
    }

    public Document get(String jobId) {
        return jobs.find(Filters.eq("_id", jobId)).first();
    }

    public List<Document> list(int limit) {
        return jobs.find().sort(Sorts.descending("createdAt")).limit(Math.max(1, Math.min(200, limit))).into(new ArrayList<>());
    }

    public List<Document> diffs(String jobId, boolean changedOnly, int limit) {
        Bson q = changedOnly ? Filters.and(Filters.eq("jobId", jobId), Filters.in("changeType", "CHANGED", "REFUSED"))
                : Filters.eq("jobId", jobId);
        return diffs.find(q).sort(Sorts.ascending("_id")).limit(Math.max(1, Math.min(1000, limit))).into(new ArrayList<>());
    }
}
