package com.jeopardy.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.platform.topics.TopicDefinitions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks on the committed spec 001 deliverables that are configuration or documentation, not code paths. */
class DeliverablesTest {

    private static final Path REPO = Path.of("../..").toAbsolutePath().normalize();

    @Test
    @DisplayName("001/FR-020 infra/msk/topics.json defines both Jeopardy topics with the agreed partitions, retention and safety settings")
    void topicDefinitionsMatchTheDesign() throws Exception {
        List<TopicDefinitions.Topic> topics = TopicDefinitions.load(REPO.resolve("infra/msk/topics.json"));
        Map<String, TopicDefinitions.Topic> byName = new java.util.HashMap<>();
        topics.forEach(t -> byName.put(t.name(), t));
        assertThat(byName).containsOnlyKeys("jeopardy.journey-events.v1", "jeopardy.notifications.v1");

        TopicDefinitions.Topic events = byName.get("jeopardy.journey-events.v1");
        assertThat(events.partitions()).isEqualTo(96);
        assertThat(events.keyed()).isTrue();
        assertThat(events.configs()).containsEntry("retention.ms", String.valueOf(7L * 24 * 3600 * 1000));

        TopicDefinitions.Topic notes = byName.get("jeopardy.notifications.v1");
        assertThat(notes.partitions()).isEqualTo(12);
        assertThat(notes.configs()).containsEntry("retention.ms", String.valueOf(3L * 24 * 3600 * 1000));

        for (TopicDefinitions.Topic t : topics) {
            assertThat(t.replicationFactor()).isEqualTo((short) 3);
            assertThat(t.configs()).containsEntry("min.insync.replicas", "2")
                    .containsEntry("compression.type", "zstd").containsEntry("cleanup.policy", "delete");
        }
    }

    @Test
    @DisplayName("001/FR-020 the topic file parser rejects invalid names, partitions and config keys")
    void topicDefinitionsAreValidated(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        for (String bad : List.of(
                "{\"topics\":[{\"name\":\"bad name\",\"partitions\":1,\"replicationFactor\":1}]}",
                "{\"topics\":[{\"name\":\"ok\",\"partitions\":0,\"replicationFactor\":1}]}",
                "{\"topics\":[{\"name\":\"ok\",\"partitions\":1,\"replicationFactor\":9}]}",
                "{\"topics\":[{\"name\":\"ok\",\"partitions\":1,\"replicationFactor\":1,\"configs\":{\"Bad Key\":\"x\"}}]}",
                "{\"topics\":[]}")) {
            Path f = Files.writeString(dir.resolve("t.json"), bad);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> TopicDefinitions.load(f))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("001/FR-018 the CF manifest runs the tools as tasks only and contains no secrets")
    void cfManifestIsTaskOnlyAndSecretFree() throws Exception {
        String manifest = Files.readString(REPO.resolve("tools/platform-tools/cf/manifest.yml"));
        assertThat(manifest).contains("no-route: true").contains("instances: 0").contains("health-check-type: process");
        assertThat(manifest).doesNotContain("MONGODB_URI:").doesNotContain("mongodb://").doesNotContain("password");
        String quickstart = Files.readString(REPO.resolve("specs/001-platform-foundation/quickstart.md"));
        assertThat(quickstart).contains("cf run-task").contains("com.jeopardy.platform.PlatformTools bench");
    }

    @Test
    @DisplayName("001/FR-041 the Vault guide documents every path the policies grant and the CF AppRole wiring")
    void vaultGuideMatchesPolicies() throws Exception {
        String guide = Files.readString(REPO.resolve("deploy/vault/README.md"));
        Pattern path = Pattern.compile("path \"secret/data/(jeopardy/ENV/[a-z-]+)\"");
        try (var files = Files.list(REPO.resolve("deploy/vault/policies"))) {
            for (Path p : files.toList()) {
                var m = path.matcher(Files.readString(p));
                while (m.find()) {
                    String documented = "secret/" + m.group(1).replace("ENV", "<env>");
                    assertThat(guide).as(p.getFileName() + " grants " + m.group(1)).contains(documented);
                }
            }
        }
        assertThat(guide).contains("AppRole").contains("create-user-provided-service").contains("Spring Cloud Vault")
                .contains("KAFKA_SSL_TRUSTSTORE_CERTIFICATES");
    }

    @Test
    @DisplayName("001/FR-001 schema.json is the single definition: every collection named in ADR-016 is present")
    void schemaDefinitionIsComplete() throws Exception {
        JsonNode schema = new ObjectMapper().readTree(REPO.resolve("db/mongo/schema.json").toFile());
        List<String> names = new java.util.ArrayList<>();
        schema.get("collections").forEach(c -> names.add(c.get("name").asText()));
        assertThat(names).contains("journeys", "fallouts", "journey_events", "sla_timers", "jeopardy_cases", "outbox",
                "dead_letters", "process_registry", "replay_jobs", "replay_diffs", "watermarks", "workflows", "adapters",
                "milestone_templates", "order_families", "config_publications", "teams", "routing_rules",
                "assignment_events", "incidents", "notification_channels", "alert_rules", "alert_deliveries");
        assertThat(names).doesNotHaveDuplicates();
        assertThat(schema.get("database").asText()).isEqualTo("jeopardy");
    }
}
