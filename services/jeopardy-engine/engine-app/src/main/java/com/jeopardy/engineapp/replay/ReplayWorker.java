package com.jeopardy.engineapp.replay;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.OnnxEtaPredictor;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.replay.JourneyReplayer;
import com.jeopardy.engine.store.replay.ReplayApplier;
import com.jeopardy.engine.store.replay.ReplayJobStore;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Date;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Runs replay jobs (spec 006, FR-010): claims one job with a lease, dry-runs or applies its journeys, renews the
 * lease as it goes, and resumes after a restart (journeys already done are skipped). The engine is built like the
 * live one, from every publication, so "latest published" means what live processing uses.
 */
public final class ReplayWorker {

    private static final Logger LOG = LoggerFactory.getLogger(ReplayWorker.class);

    private final ReplayJobStore jobs;
    private final ReplayApplier applier;
    private final ConfigStore configs;
    private final MongoCollection<Document> diffs;
    private final LongSupplier watermarkMs;
    private final Clock clock;
    private final String owner;
    private final long leaseMs;
    private final long staleAlertThresholdMs;

    public ReplayWorker(MongoDatabase db, ReplayApplier applier, LongSupplier watermarkMs, Clock clock, String owner,
                        long leaseMs, long staleAlertThresholdMs) {
        this.jobs = new ReplayJobStore(db);
        this.applier = applier;
        this.configs = new ConfigStore(db);
        this.diffs = db.getCollection(ReplayJobStore.DIFFS);
        this.watermarkMs = watermarkMs;
        this.clock = clock;
        this.owner = owner;
        this.leaseMs = leaseMs;
        this.staleAlertThresholdMs = staleAlertThresholdMs;
    }

    /** @return true when a job was worked on */
    public boolean runOnce() {
        Document job = jobs.claim(owner, leaseMs, new Date(clock.millis()));
        if (job == null) {
            return false;
        }
        String id = job.getString("_id");
        Latest latest = null;
        try {
            latest = latestEngine();
            JourneyReplayer replayer = new JourneyReplayer(latest.engine());
            if ("DRY_RUNNING".equals(job.getString("status"))) {
                jobs.recordBundleVersion(id, latest.bundleVersion());
                for (String key : jobs.select(job)) {
                    if (!jobs.hasDiff(id, key)) {
                        jobs.saveDiff(id, applier.dryRun(key, replayer, watermarkMs.getAsLong(), clock.millis()), new Date(clock.millis()));
                    }
                    jobs.renew(id, owner, leaseMs, new Date(clock.millis()));
                }
                jobs.finish(id, "READY", jobs.summary(id, false), null, new Date(clock.millis()));
                LOG.info("Replay {} dry-run ready: {}", id, jobs.summary(id, false).toJson());
            } else {
                // the admin approved the diff of one configuration: never apply another one silently
                Integer approved = job.getInteger("bundleVersion");
                if (approved != null && approved != latest.bundleVersion()) {
                    throw new IllegalStateException("configuration v" + latest.bundleVersion() + " was published after this dry-run (v"
                            + approved + "); run a new dry-run");
                }
                // apply exactly the journeys the dry-run found changed, skipping those already applied (resume)
                List<String> keys = diffs.find(Filters.and(Filters.eq("jobId", id), Filters.eq("changeType", "CHANGED"),
                        Filters.ne("applied", true))).map(d -> d.getString("journeyKey")).into(new java.util.ArrayList<>());
                for (String key : keys) {
                    jobs.markApplied(id, applier.apply(key, replayer, watermarkMs.getAsLong(), clock.millis()), new Date(clock.millis()));
                    jobs.renew(id, owner, leaseMs, new Date(clock.millis()));
                }
                jobs.finish(id, "APPLIED", jobs.summary(id, true), null, new Date(clock.millis()));
                LOG.info("Replay {} applied: {}", id, jobs.summary(id, true).toJson());
            }
        } catch (RuntimeException e) {
            LOG.error("Replay {} failed: {}", id, e.getMessage(), e);
            jobs.finish(id, "FAILED", null, e.getMessage(), new Date(clock.millis()));
        } finally {
            if (latest != null) {
                latest.engine().close();
            }
        }
        return true;
    }

    private record Latest(JourneyEngine engine, int bundleVersion) {
    }

    private Latest latestEngine() {
        List<ConfigStore.Publication> all = configs.all();
        if (all.isEmpty()) {
            throw new IllegalStateException("no published configuration");
        }
        JourneyEngine e = new JourneyEngine(all.get(0).bundleJson(), new OnnxEtaPredictor(null),
                JourneyEngine.DEFAULT_POST_FALLOUT_GRACE_MS, staleAlertThresholdMs);
        for (int i = 1; i < all.size(); i++) {
            e.updateBundle(all.get(i).bundleJson());
        }
        return new Latest(e, all.get(all.size() - 1).bundleVersion());
    }
}
