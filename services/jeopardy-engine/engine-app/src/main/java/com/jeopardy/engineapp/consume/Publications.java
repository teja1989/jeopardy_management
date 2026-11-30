package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.store.ConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Every published config bundle, oldest first (spec 004, FR-006). Engines fold them all in, so an entity pinned to an
 * old workflow version keeps working after newer publications. Re-read on a schedule; shared by all threads.
 */
public final class Publications {

    private static final Logger LOG = LoggerFactory.getLogger(Publications.class);

    private final ConfigStore config;
    private volatile List<ConfigStore.Publication> all = List.of();

    public Publications(ConfigStore config) {
        this.config = config;
    }

    public void refresh() {
        List<ConfigStore.Publication> latest = config.all();
        if (latest.size() != all.size()) {
            all = List.copyOf(latest);
            LOG.info("Config publications: {} (latest v{})", latest.size(),
                    latest.isEmpty() ? 0 : latest.get(latest.size() - 1).bundleVersion());
        }
    }

    public List<ConfigStore.Publication> all() {
        return all;
    }
}
