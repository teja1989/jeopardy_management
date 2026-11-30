package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.OnnxEtaPredictor;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * One thread's engine and unit of work (the engine is not thread-safe). Created once the first config publication
 * exists; later publications are folded in by {@link #sync()} before each batch.
 */
public final class EngineHandle {

    private static final Logger LOG = LoggerFactory.getLogger(EngineHandle.class);

    private final Publications publications;
    private final MongoClient client;
    private final MongoDatabase db;
    private final long staleAlertThresholdMs;
    private final List<JourneyUnitOfWork.SideEffect> sideEffects;
    private JourneyEngine engine;
    private JourneyUnitOfWork uow;
    private int applied;
    private int generation;

    public EngineHandle(Publications publications, MongoClient client, MongoDatabase db, long staleAlertThresholdMs,
                        List<JourneyUnitOfWork.SideEffect> sideEffects) {
        this.publications = publications;
        this.client = client;
        this.db = db;
        this.staleAlertThresholdMs = staleAlertThresholdMs;
        this.sideEffects = sideEffects;
    }

    /** @return false while there is no config publication at all (nothing can be applied yet) */
    public boolean sync() {
        Publications.Snapshot snap = publications.snapshot();
        List<ConfigStore.Publication> all = snap.all();
        if (all.isEmpty()) {
            return false;
        }
        if (engine != null && snap.generation() != generation) {
            // 004/FR-052: a publication changed in place: rebuild the registry from every publication
            LOG.warn("Config publications changed; rebuilding this consumer's workflow registry");
            engine.close();
            engine = null;
        }
        if (engine == null) {
            generation = snap.generation();
            engine = new JourneyEngine(all.get(0).bundleJson(), new OnnxEtaPredictor(null),
                    JourneyEngine.DEFAULT_POST_FALLOUT_GRACE_MS, staleAlertThresholdMs);
            JourneyEngine e = engine;
            uow = new JourneyUnitOfWork(client, db, e, e::registry).withSideEffects(sideEffects);
            applied = 1;
        }
        for (; applied < all.size(); applied++) {
            try {
                engine.updateBundle(all.get(applied).bundleJson());
            } catch (RuntimeException ex) {
                LOG.error("Config publication v{} could not be loaded; keeping the previous ones: {}",
                        all.get(applied).bundleVersion(), ex.getMessage());
            }
        }
        return true;
    }

    public JourneyUnitOfWork uow() {
        return uow;
    }

    public void close() {
        if (engine != null) {
            engine.close();
        }
    }
}
