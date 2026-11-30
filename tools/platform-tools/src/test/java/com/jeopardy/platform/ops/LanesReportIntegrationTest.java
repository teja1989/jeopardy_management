package com.jeopardy.platform.ops;

import com.jeopardy.engine.store.lanes.LaneStatsStore;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MongoDBContainer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 003/FR-019: `lanes report` shows what ENFORCE would stop, so a lane is measured before it is enforced. */
class LanesReportIntegrationTest {

    @Test
    @DisplayName("003/FR-019 lanes report shows needed vs untracked events, the share, what was stopped and why events are needed")
    void reportShowsRelevance() {
        try (MongoDBContainer mongo = new MongoDBContainer("mongo:6.0")) {
            mongo.start();
            try (MongoClient client = MongoClients.create(mongo.getReplicaSetUrl())) {
                MongoDatabase db = client.getDatabase("report_it");
                new LaneStatsStore(db).record("flowable", Map.of("records", 1000L, "noise", 900L, "events", 100L,
                        "needed", 30L, "untracked", 70L, "relevance_TRIGGER", 25L, "relevance_FALLOUT", 5L,
                        "relevance_NONE", 70L), List.of(), new Date());
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                new OpsCommands(db, () -> null, new PrintStream(buf, true, StandardCharsets.UTF_8), "test").lanesReport("flowable");
                String out = buf.toString(StandardCharsets.UTF_8);
                assertThat(out).contains("needed by a workflow 30, untracked tasks 70 (70.0% of events); stopped here 0")
                        .contains("needed because: trigger 25, fallout 5");
            }
        }
    }
}
