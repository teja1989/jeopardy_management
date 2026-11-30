package com.jeopardy.platform;

import com.jeopardy.platform.topics.TopicDefinitions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Spec 002 repository checks: Flink is gone everywhere, and the local stack mirrors production. */
class EngineV2RepositoryTest {

    private static final Path REPO = Path.of("../..").toAbsolutePath().normalize();

    @Test
    @DisplayName("002/FR-040 the Flink module, its compose services, CI job, build module and e2e script are removed")
    void flinkIsGone() throws Exception {
        assertThat(REPO.resolve("services/jeopardy-flink")).doesNotExist();
        assertThat(REPO.resolve("scripts/run-e2e-test.sh")).doesNotExist();
        assertThat(REPO.resolve(".agents/skills/jeopardy-flink-engine")).doesNotExist();
        assertThat(Files.readString(REPO.resolve("docker-compose.yml")).toLowerCase(Locale.ROOT)).doesNotContain("flink");
        assertThat(Files.readString(REPO.resolve(".github/workflows/ci.yml"))).doesNotContain("flink");
        assertThat(Files.readString(REPO.resolve("pom.xml"))).doesNotContain("jeopardy-flink");
        try (Stream<Path> files = Files.walk(REPO.resolve("services/jeopardy-engine"))) {
            // Main sources and build files only: tests may name Flink packages precisely to forbid them.
            for (Path f : files.filter(p -> (p.toString().endsWith(".java") && p.toString().contains("/src/main/"))
                    || p.toString().endsWith("pom.xml")).toList()) {
                String src = Files.readString(f);
                assertThat(src).as(f.toString()).doesNotContain("org.apache.flink").doesNotContain("com.jeopardy.flink");
            }
        }
    }

    @Test
    @DisplayName("002/FR-041 the local stack runs MongoDB as a replica set and applies the shared schema with the DBA script")
    void localStackMirrorsProduction() throws Exception {
        String compose = Files.readString(REPO.resolve("docker-compose.yml"));
        assertThat(compose).contains("image: mongo:6.0").contains("--replSet").contains("db/mongo/jeopardy-schema.js");
        assertThat(REPO.resolve("scripts/dev.sh")).exists().isExecutable();
        assertThat(REPO.resolve("docs/development/local-setup.md")).exists();
        assertThat(Files.readString(REPO.resolve("README.md"))).contains("./scripts/dev.sh up");
    }

    @Test
    @DisplayName("002/FR-041 local topics have the same names, partitions and keying as the MSK definitions")
    void localTopicsMirrorMsk() throws Exception {
        Map<String, TopicDefinitions.Topic> prod = byName(TopicDefinitions.load(REPO.resolve("infra/msk/topics.json")));
        Map<String, TopicDefinitions.Topic> local = byName(TopicDefinitions.load(REPO.resolve("infra/msk/topics.local.json")));
        assertThat(local.keySet()).isEqualTo(prod.keySet());
        prod.forEach((name, p) -> {
            TopicDefinitions.Topic l = local.get(name);
            assertThat(l.partitions()).as(name).isEqualTo(p.partitions());
            assertThat(l.keyed()).as(name).isEqualTo(p.keyed());
            assertThat(l.configs().get("retention.ms")).as(name).isEqualTo(p.configs().get("retention.ms"));
        });
    }

    @Test
    @DisplayName("003/FR-050 the local stack has lanes, samples and dev.sh commands for the event processor")
    void eventProcessorRunsLocally() throws Exception {
        assertThat(REPO.resolve("config/lanes.local.json")).exists();
        assertThat(REPO.resolve("samples/oms/01-order-submitted.json")).exists();
        String dev = Files.readString(REPO.resolve("scripts/dev.sh"));
        assertThat(dev).contains("cmd_lanes()").contains("cmd_processor()").contains("cmd_produce()");
        assertThat(Files.readString(REPO.resolve("docs/development/local-setup.md"))).contains("./scripts/dev.sh processor");
    }

    @Test
    @DisplayName("004/FR-050 the local stack runs the journey engine with dev.sh, documented in the local setup guide")
    void journeyEngineRunsLocally() throws Exception {
        String dev = Files.readString(REPO.resolve("scripts/dev.sh"));
        assertThat(dev).contains("cmd_engine()").contains("engine-app-0.1.0-SNAPSHOT-exec.jar");
        assertThat(Files.readString(REPO.resolve("docs/development/local-setup.md"))).contains("./scripts/dev.sh engine");
    }

    @Test
    @DisplayName("005/FR-050 the local stack runs the console with the UI through dev.sh, documented in the local setup guide")
    void consoleRunsLocally() throws Exception {
        String dev = Files.readString(REPO.resolve("scripts/dev.sh"));
        assertThat(dev).contains("cmd_console()").contains("jeopardy-console-0.1.0-SNAPSHOT-exec.jar").contains("npm run build");
        assertThat(Files.readString(REPO.resolve("docs/development/local-setup.md"))).contains("./scripts/dev.sh console");
    }

    private static Map<String, TopicDefinitions.Topic> byName(List<TopicDefinitions.Topic> topics) {
        return topics.stream().collect(Collectors.toMap(TopicDefinitions.Topic::name, t -> t));
    }
}
