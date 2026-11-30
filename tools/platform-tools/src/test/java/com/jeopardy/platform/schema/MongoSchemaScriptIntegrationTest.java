package com.jeopardy.platform.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the real mongosh script (db/mongo/jeopardy-schema.js) against a real MongoDB 6.0, the same way a platform
 * engineer runs it (spec 001, FR-001..FR-008, SC-001).
 */
@Testcontainers
class MongoSchemaScriptIntegrationTest {

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0")
            .withCopyFileToContainer(MountableFile.forHostPath(repo("db/mongo/schema.json")), "/schema/db/mongo/schema.json")
            .withCopyFileToContainer(MountableFile.forHostPath(repo("db/mongo/jeopardy-schema.js")), "/schema/db/mongo/jeopardy-schema.js");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static int dbCounter;
    private String dbName;
    private MongoClient client;

    static Path repo(String relative) {
        return Path.of("../..").resolve(relative).toAbsolutePath().normalize();
    }

    @BeforeEach
    void freshDatabase() {
        dbName = "schema_test_" + (++dbCounter);
        client = MongoClients.create(MONGO.getReplicaSetUrl());
    }

    @AfterEach
    void close() {
        client.close();
    }

    private ExecResult script(String mode) throws Exception {
        return MONGO.execInContainer("bash", "-c",
                "cd /schema && MODE=" + mode + " JEOPARDY_DB=" + dbName
                        + " mongosh --quiet mongodb://localhost:27017 --file db/mongo/jeopardy-schema.js");
    }

    private static JsonNode lastJson(ExecResult r) throws Exception {
        String[] lines = r.getStdout().trim().split("\n");
        return JSON.readTree(lines[lines.length - 1]);
    }

    @Test
    @DisplayName("001/SC-001 apply on an empty database in under 30 s, re-apply makes 0 changes, verify finds 0 differences (001/FR-001, 001/FR-002)")
    void applyIsCompleteAndIdempotent() throws Exception {
        long t0 = System.nanoTime();
        ExecResult first = script("apply");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(first.getExitCode()).as(first.getStdout() + first.getStderr()).isZero();
        assertThat(elapsedMs).isLessThan(30_000);

        JsonNode schema = JSON.readTree(repo("db/mongo/schema.json").toFile());
        int collections = schema.get("collections").size();
        int indexes = 0;
        for (JsonNode c : schema.get("collections")) {
            indexes += c.get("indexes").size();
        }
        assertThat(lastJson(first).get("changes").asInt()).isEqualTo(collections + indexes);

        MongoDatabase db = client.getDatabase(dbName);
        Set<String> names = db.listCollectionNames().into(new java.util.HashSet<>());
        for (JsonNode c : schema.get("collections")) {
            assertThat(names).contains(c.get("name").asText());
            List<String> live = db.getCollection(c.get("name").asText()).listIndexes()
                    .map(d -> d.getString("name")).into(new ArrayList<>());
            for (JsonNode ix : c.get("indexes")) {
                assertThat(live).contains(indexName(ix.get("key")));
            }
        }

        ExecResult second = script("apply");
        assertThat(second.getExitCode()).isZero();
        assertThat(lastJson(second).get("changes").asInt()).isZero();

        ExecResult verify = script("verify");
        assertThat(verify.getExitCode()).as(verify.getStdout()).isZero();
        assertThat(lastJson(verify).get("differences").asInt()).isZero();
    }

    @Test
    @DisplayName("001/FR-003 TTL indexes exist only on completion fields, with the ADR-016 durations")
    void ttlOnlyOnCompletionFields() throws Exception {
        assertThat(script("apply").getExitCode()).isZero();
        Map<String, Long> expected = new HashMap<>();
        long day = 86_400L;
        expected.put("journeys.closedAt", 180 * day);
        expected.put("entity_views.closedAt", 180 * day); // spec 005: the console's read model expires with its journey
        expected.put("incidents.resolvedAt", 180 * day); // spec 005: resolved incidents
        expected.put("anomalies.resolvedAt", 90 * day); // spec 005 B2: resolved anomalies
        expected.put("fallouts.resolvedAt", 180 * day);
        expected.put("journey_events.receivedAt", 90 * day);
        expected.put("sla_timers.firedAt", 7 * day);
        expected.put("jeopardy_cases.closedAt", 180 * day);
        expected.put("outbox.sentAt", 3 * day);
        expected.put("dead_letters.resolvedAt", 30 * day);
        expected.put("archive_gaps.doneAt", 30 * day); // spec 003: set only when a gap is DONE or EXPIRED
        expected.put("process_registry.lastSeenAt", 120 * day);
        // 003/FR-018: a last-seen time, like the registry; once gone the stuck rule uses the order's own last event
        expected.put("entity_activity.lastActivityAt", 30 * day);
        // 003/FR-051: hourly counts for the tracking-break alarms, which look back 8 days at most
        expected.put("flow_stats.hour", 15 * day);
        expected.put("replay_jobs.finishedAt", 365 * day);
        expected.put("replay_diffs.createdAt", 30 * day);
        expected.put("alert_deliveries.sentAt", 90 * day);

        Map<String, Long> actual = new HashMap<>();
        MongoDatabase db = client.getDatabase(dbName);
        for (String coll : db.listCollectionNames()) {
            for (Document ix : db.getCollection(coll).listIndexes()) {
                if (ix.containsKey("expireAfterSeconds")) {
                    String field = ix.get("key", Document.class).keySet().iterator().next();
                    actual.put(coll + "." + field, ix.get("expireAfterSeconds", Number.class).longValue());
                }
            }
        }
        assertThat(actual).isEqualTo(expected);

        // An open journey (no closedAt) is never eligible for expiry; a TTL index only deletes documents that have the field.
        Set<String> openFields = Set.of("status", "state", "openedAt", "createdAt", "dueAt", "nextRetryAt");
        actual.keySet().forEach(k -> {
            String field = k.substring(k.indexOf('.') + 1);
            if (!k.startsWith("replay_diffs.")) {
                assertThat(openFields).doesNotContain(field);
            }
        });
    }

    @Test
    @DisplayName("001/FR-004 only one active workflow per order type, item type and entity level")
    void oneActiveWorkflowPerRoutingKey() throws Exception {
        assertThat(script("apply").getExitCode()).isZero();
        var wf = client.getDatabase(dbName).getCollection("workflows");
        Document key = new Document("orderType", "SALES").append("itemType", "PHONE").append("entityLevel", "ORDER_ITEM");
        wf.insertOne(new Document(key).append("_id", "wf-a:1").append("workflowId", "wf-a").append("version", 1).append("active", true));
        wf.insertOne(new Document(key).append("_id", "wf-a:2").append("workflowId", "wf-a").append("version", 2).append("active", false));
        assertThatThrownBy(() -> wf.insertOne(new Document(key).append("_id", "wf-b:1").append("workflowId", "wf-b")
                .append("version", 1).append("active", true)))
                .isInstanceOf(MongoWriteException.class).hasMessageContaining("duplicate key");
    }

    @Test
    @DisplayName("001/FR-005 routing rules are unique per milestone template and error code")
    void routingRulesUnique() throws Exception {
        assertThat(script("apply").getExitCode()).isZero();
        var rules = client.getDatabase(dbName).getCollection("routing_rules");
        rules.insertOne(new Document("templateId", "TMPL_BILLING_SYNC").append("errorCode", "*").append("teamId", "BILLING_OPS"));
        rules.insertOne(new Document("templateId", "TMPL_BILLING_SYNC").append("errorCode", "E42").append("teamId", "PARTNER_OPS"));
        assertThatThrownBy(() -> rules.insertOne(new Document("templateId", "TMPL_BILLING_SYNC").append("errorCode", "*")
                .append("teamId", "OTHER")))
                .isInstanceOf(MongoWriteException.class);
    }

    @Test
    @DisplayName("001/FR-006 work-queue indexes on fallouts cover only OPEN fallouts")
    void falloutQueueIndexesArePartialOnOpen() throws Exception {
        assertThat(script("apply").getExitCode()).isZero();
        Map<String, Document> byName = new HashMap<>();
        client.getDatabase(dbName).getCollection("fallouts").listIndexes().forEach(d -> byName.put(d.getString("name"), d));
        for (String n : List.of("team_1_openedAt_-1", "errorCode_1_openedAt_-1", "templateId_1_errorCode_1")) {
            assertThat(byName.get(n).get("partialFilterExpression", Document.class)).isEqualTo(new Document("status", "OPEN"));
        }
        assertThat(byName.get("journeyKey_1_openedAt_-1")).doesNotContainKey("partialFilterExpression");
    }

    @Test
    @DisplayName("001/FR-007 an index with the same name but different options stops apply, names it, and changes nothing else")
    void conflictingIndexStopsApply() throws Exception {
        MongoDatabase db = client.getDatabase(dbName);
        db.createCollection("fallouts");
        db.getCollection("fallouts").createIndex(new Document("team", 1).append("openedAt", -1), new IndexOptions());
        ExecResult r = script("apply");
        assertThat(r.getExitCode()).isEqualTo(1);
        assertThat(r.getStdout()).contains("CONFLICT").contains("fallouts.team_1_openedAt_-1");
        // The existing index is untouched (still not partial).
        Document ix = db.getCollection("fallouts").listIndexes().into(new ArrayList<>()).stream()
                .filter(d -> d.getString("name").equals("team_1_openedAt_-1")).findFirst().orElseThrow();
        assertThat(ix).doesNotContainKey("partialFilterExpression");
    }

    @Test
    @DisplayName("001/FR-008 verify reports missing and unexpected indexes, writes nothing, exits non-zero")
    void verifyReportsDriftWithoutWriting() throws Exception {
        assertThat(script("apply").getExitCode()).isZero();
        MongoDatabase db = client.getDatabase(dbName);
        db.getCollection("outbox").dropIndex("state_1_createdAt_1");
        db.getCollection("journeys").createIndex(new Document("someAdHocField", 1));

        ExecResult r = script("verify");
        assertThat(r.getExitCode()).isEqualTo(1);
        assertThat(r.getStdout()).contains("missing index outbox.state_1_createdAt_1")
                .contains("unexpected index journeys.someAdHocField_1");
        // verify did not recreate the missing index
        assertThat(db.getCollection("outbox").listIndexes().map(d -> d.getString("name")).into(new ArrayList<>()))
                .doesNotContain("state_1_createdAt_1");
    }

    @Test
    @DisplayName("001/FR-008 verify on an empty database reports every collection as missing and creates nothing")
    void verifyOnEmptyDatabaseWritesNothing() throws Exception {
        ExecResult r = script("verify");
        assertThat(r.getExitCode()).isEqualTo(1);
        assertThat(r.getStdout()).contains("missing collection journeys");
        assertThat(client.getDatabase(dbName).listCollectionNames().into(new ArrayList<>())).isEmpty();
    }

    private static String indexName(JsonNode key) {
        StringBuilder sb = new StringBuilder();
        key.fields().forEachRemaining(e -> {
            if (!sb.isEmpty()) {
                sb.append('_');
            }
            sb.append(e.getKey()).append('_').append(e.getValue().asInt());
        });
        return sb.toString();
    }
}
