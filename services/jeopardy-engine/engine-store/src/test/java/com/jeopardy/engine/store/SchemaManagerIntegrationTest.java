package com.jeopardy.engine.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaManagerIntegrationTest extends MongoTestSupport {

    private static JsonNode schemaJson() throws Exception {
        return new ObjectMapper().readTree(Path.of("../../../db/mongo/schema.json").toFile());
    }

    @Test
    @DisplayName("002/FR-020 apply creates every collection and index from schema.json, records the version, then skips")
    void appliesOnceThenSkips() throws Exception {
        MongoDatabase fresh = client.getDatabase("schema_fresh_" + System.nanoTime());
        SchemaManager.Report first = new SchemaManager().apply(fresh);
        JsonNode schema = schemaJson();
        int collections = schema.get("collections").size();
        int indexes = 0;
        for (JsonNode c : schema.get("collections")) {
            indexes += c.get("indexes").size();
        }
        assertThat(first.skipped()).isFalse();
        assertThat(first.changes()).isEqualTo(collections + indexes);
        assertThat(first.version()).isEqualTo(schema.get("version").asInt());

        Document recorded = fresh.getCollection("schema_migrations").find(new Document("_id", "schema")).first();
        assertThat(recorded.getInteger("version")).isEqualTo(schema.get("version").asInt());
        assertThat(recorded.getString("checksum")).isEqualTo(first.checksum());

        SchemaManager.Report second = new SchemaManager().apply(fresh);
        assertThat(second.skipped()).isTrue();
        assertThat(second.changes()).isZero();
    }

    @Test
    @DisplayName("002/FR-021 validators reject malformed documents on high-volume collections and accept valid ones")
    void validatorsRejectMalformedDocuments() {
        assertThatThrownBy(() -> db.getCollection("journey_events").insertOne(new Document("_id", "e1").append("type", "X")))
                .isInstanceOf(MongoWriteException.class).hasMessageContaining("Document failed validation");
        assertThatThrownBy(() -> db.getCollection("sla_timers").insertOne(new Document("journeyKey", "J").append("entityKey", "E")
                .append("dueAt", new Date()).append("state", "SOMETHING_ELSE")))
                .isInstanceOf(MongoWriteException.class);
        assertThatThrownBy(() -> db.getCollection("dead_letters").insertOne(new Document("stage", "PARSE").append("reason", "x")
                .append("status", "FORGOTTEN").append("createdAt", new Date())))
                .isInstanceOf(MongoWriteException.class);
        db.getCollection("journey_events").insertOne(new Document("_id", "e2").append("journeyKey", "J").append("entityKey", "E")
                .append("eventTime", new Date()).append("receivedAt", new Date()).append("type", "X"));
        assertThat(db.getCollection("journey_events").countDocuments()).isEqualTo(1);
    }

    @Test
    @DisplayName("002/FR-020 a conflicting index stops startup with the collection and index named, changing nothing")
    void conflictingIndexStopsStartup() {
        MongoDatabase fresh = client.getDatabase("schema_conflict_" + System.nanoTime());
        fresh.createCollection("fallouts");
        fresh.getCollection("fallouts").createIndex(new Document("team", 1).append("openedAt", -1), new IndexOptions());
        assertThatThrownBy(() -> new SchemaManager().apply(fresh))
                .isInstanceOf(SchemaManager.SchemaConflictException.class)
                .hasMessageContaining("fallouts.team_1_openedAt_-1");
        assertThat(fresh.getCollection("schema_migrations").countDocuments()).isZero();
    }

    @Test
    @DisplayName("002/FR-020 several instances applying the schema at the same moment all succeed")
    void concurrentStartupsAreSafe() throws Exception {
        MongoDatabase fresh = client.getDatabase("schema_race_" + System.nanoTime());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<SchemaManager.Report>> runs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            runs.add(pool.submit(() -> new SchemaManager().apply(fresh)));
        }
        for (Future<SchemaManager.Report> f : runs) {
            f.get();
        }
        pool.shutdown();
        assertThat(new SchemaManager().apply(fresh).skipped()).isTrue();
        assertThat(fresh.listCollectionNames().into(new ArrayList<>())).contains("journeys", "journey_events", "sla_timers");
    }

    @Test
    @DisplayName("002/FR-021 a changed validator is re-applied in place on an existing collection")
    void validatorDriftIsCorrected() {
        db.runCommand(new Document("collMod", "outbox").append("validator", new Document()));
        db.getCollection("schema_migrations").deleteMany(new Document());
        SchemaManager.Report r = new SchemaManager().apply(db);
        assertThat(r.changes()).isEqualTo(1);
        assertThatThrownBy(() -> db.getCollection("outbox").insertOne(new Document("type", "X")))
                .isInstanceOf(MongoWriteException.class);
    }
}
