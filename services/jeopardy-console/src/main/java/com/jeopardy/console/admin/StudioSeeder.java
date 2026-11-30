package com.jeopardy.console.admin;

import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.config.StudioStore;
import com.mongodb.client.MongoDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Fills an empty Workflow Studio from the latest published bundle (spec 005, FR-061), so an environment that was set up
 * with {@code platform-tools config publish} can be edited straight away. Never overwrites studio content.
 */
@Component
public class StudioSeeder {

    private static final Logger log = LoggerFactory.getLogger(StudioSeeder.class);

    private final MongoDatabase db;

    public StudioSeeder(MongoDatabase db) {
        this.db = db;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seedIfEmpty() {
        try {
            StudioStore studio = new StudioStore(db);
            if (!studio.isEmpty()) {
                return;
            }
            new ConfigStore(db).latest().ifPresent(p -> {
                try {
                    var counts = studio.importMissing(p.bundleJson(), "system", "publication-v" + p.bundleVersion(), false);
                    log.info("Workflow Studio was empty; imported publication v{}: {}", p.bundleVersion(), counts);
                } catch (Exception e) {
                    log.warn("Could not seed Workflow Studio from publication v{}: {}", p.bundleVersion(), e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            log.warn("Workflow Studio seed skipped: {}", e.getMessage());
        }
    }
}
