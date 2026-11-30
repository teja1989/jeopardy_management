package com.jeopardy.processor.pipeline;

import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.store.ConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * The latest published config bundle (spec 003, FR-010). Refreshed on a schedule; an invalid bundle is rejected and
 * the previous one stays active. Workers compile their own {@code EventAdapter} from it when the version changes.
 */
public final class BundleHolder {

    private static final Logger LOG = LoggerFactory.getLogger(BundleHolder.class);

    public record Snapshot(int version, String json, CompiledAdapterRegistry adapters) {
        public boolean hasAdapter(String topic) {
            return adapters.hasAdapterForTopic(topic);
        }
    }

    private static final Snapshot EMPTY = new Snapshot(0, null, CompiledAdapterRegistry.empty());

    private final ConfigStore config;
    private volatile Snapshot current = EMPTY;
    private volatile int rejectedVersion = -1;

    public BundleHolder(ConfigStore config) {
        this.config = config;
    }

    /** @return true when a new bundle became active */
    public boolean refresh() {
        Optional<ConfigStore.Publication> latest = config.latest();
        if (latest.isEmpty() || latest.get().bundleVersion() == current.version()
                || latest.get().bundleVersion() == rejectedVersion) {
            return false;
        }
        ConfigStore.Publication p = latest.get();
        try {
            CompiledAdapterRegistry compiled = CompiledAdapterRegistry.fromBundleJson(p.bundleJson());
            current = new Snapshot(p.bundleVersion(), p.bundleJson(), compiled);
            LOG.info("Config bundle v{} active: adapters for {}", p.bundleVersion(), compiled.getRegisteredTopics());
            return true;
        } catch (RuntimeException e) {
            rejectedVersion = p.bundleVersion();
            LOG.error("Config bundle v{} rejected, keeping v{}: {}", p.bundleVersion(), current.version(), e.getMessage());
            return false;
        }
    }

    public Snapshot current() {
        return current;
    }
}
