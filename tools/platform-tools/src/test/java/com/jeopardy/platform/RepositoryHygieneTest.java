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
                "docs/production/PRODUCTION_READINESS_AND_ARCHITECTURE_JUSTIFICATION.md",
                "docs/plan/EXECUTION_PLAN.md", "docs/plan/NEXT_GOAL_AI_ASSISTANT.md",
                "docs/plan/PHASE2_PROACTIVE_OPS_PLAN.md")) {
            String head = Files.readString(REPO.resolve(doc)).lines().limit(3).reduce("", String::concat);
            assertThat(head).as(doc).contains("Superseded by [ADR-016]");
        }
    }
}
