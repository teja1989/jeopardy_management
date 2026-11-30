package com.jeopardy.platform;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** Spec 001, FR-050 / SC-006: infrastructure ADR-016 removed stays removed, and v1 docs say they are superseded. */
class RepositoryHygieneTest {

    private static final Path REPO = Path.of("../..").toAbsolutePath().normalize();

    @Test
    @DisplayName("001/SC-006 no Kubernetes packs, Terraform, Valkey service or Kubernetes deploy script remain (FR-050)")
    void legacyInfrastructureIsGone() throws Exception {
        for (String gone : List.of("deploy/k8s", "deploy/k8s-overlays", "deploy/terraform", "scripts/deploy.sh")) {
            assertThat(REPO.resolve(gone)).as(gone).doesNotExist();
        }
        for (String file : List.of("docker-compose.yml", ".env.example")) {
            assertThat(Files.readString(REPO.resolve(file)).toLowerCase(Locale.ROOT)).as(file).doesNotContain("valkey");
        }
    }

    @Test
    @DisplayName("001/FR-050 v1 architecture documents carry a superseded notice pointing to ADR-016")
    void v1DocsAreMarkedSuperseded() throws Exception {
        for (String doc : List.of("docs/architecture/architecture_design.md",
                "docs/architecture/production_review_and_sizing.md",
                "docs/architecture/resilience_scaling_and_dr.md",
                "docs/plan/EXECUTION_PLAN.md", "docs/plan/NEXT_GOAL_AI_ASSISTANT.md",
                "docs/plan/PHASE2_PROACTIVE_OPS_PLAN.md")) {
            String head = Files.readString(REPO.resolve(doc)).lines().limit(3).reduce("", String::concat);
            assertThat(head).as(doc).contains("Superseded by [ADR-016]");
        }
    }

    @Test
    @DisplayName("001/FR-050 the current docs show the v2 architecture picture, and no picture of the v1 stack")
    void currentDocsShowTheV2Picture() throws Exception {
        String picture = Files.readString(REPO.resolve("docs/architecture/architecture-v2.svg"));
        assertThat(picture).contains("journey-events.v1").contains("MongoDB");
        for (String v1 : List.of("Flink", "PostgreSQL", "Valkey", "RocksDB")) {
            assertThat(picture).as("v2 picture mentions " + v1).doesNotContain(v1);
        }
        for (String doc : List.of("README.md", "docs/architecture/how-it-works.md")) {
            String text = Files.readString(REPO.resolve(doc));
            assertThat(text).as(doc).contains("architecture-v2.svg");
            assertThat(text).as(doc + " shows a v1 picture").doesNotContain("-v1.svg")
                    .doesNotContain("high_level_block_diagram").doesNotContain("detailed_architecture_flow");
        }
    }

    @Test
    @DisplayName("001/FR-050 every C4 view in the model has its rendered diagram, and the guide shows each one")
    void c4DiagramsMatchTheModel() throws Exception {
        Path c4 = REPO.resolve("docs/architecture/c4");
        String dsl = Files.readString(c4.resolve("workspace.dsl"));
        String guide = Files.readString(c4.resolve("README.md"));
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s+(?:systemContext|container|component|dynamic|deployment)\\s.*?\"(\\d[\\w-]*)\"\\s+\"").matcher(dsl);
        List<String> keys = new java.util.ArrayList<>();
        while (m.find()) {
            keys.add(m.group(1));
        }
        assertThat(keys).as("views in workspace.dsl").hasSize(7);
        for (String k : keys) {
            assertThat(c4.resolve("diagrams/" + k + ".svg")).as("rendered " + k).exists();
            assertThat(guide).as("guide shows " + k).contains("diagrams/" + k + ".svg");
        }
    }
}
