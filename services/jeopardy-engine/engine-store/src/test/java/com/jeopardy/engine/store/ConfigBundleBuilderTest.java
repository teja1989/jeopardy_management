package com.jeopardy.engine.store;

import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigBundleBuilderTest {

    static final Path CONFIG = Path.of("../../../config").toAbsolutePath().normalize();

    @Test
    @DisplayName("003/FR-041 the repository's config/ YAML builds a bundle where every adapter and blueprint loads")
    void repositoryConfigBuilds() throws Exception {
        ConfigBundleBuilder.Bundle b = ConfigBundleBuilder.build(CONFIG, 3, "ci");
        assertThat(b.adapters()).as("3 single-adapter files + 5 in the downstream-systems file").isEqualTo(8);
        assertThat(b.blueprints()).isGreaterThanOrEqualTo(5);
        assertThat(b.templates()).isPositive();
        assertThat(b.orderTypes()).isPositive();
        CompiledAdapterRegistry adapters = CompiledAdapterRegistry.fromBundleJson(b.json());
        assertThat(adapters.getRegisteredTopics()).contains("domain.order.events", "flowable.activity.events", "domain.billing.events");
        assertThat(ConfigBundleBuilder.contentHashOf(b.json())).isEqualTo(b.contentHash());
        assertThat(ConfigBundleBuilder.build(CONFIG, 4, "someone-else").contentHash())
                .as("the hash ignores version and author").isEqualTo(b.contentHash());
    }

    @Test
    @DisplayName("003/FR-041 a bundle that wouldn't fully load is refused with every reason")
    void invalidConfigRefused(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("adapters"));
        Files.createDirectories(dir.resolve("blueprints"));
        Files.writeString(dir.resolve("adapters/a.yaml"), "adapterId: a\nsourceTopic: t1\ndomain: X\n");
        Files.writeString(dir.resolve("adapters/b.yaml"), "adapterId: b\nsourceTopic: t1\ndomain: X\n");
        Files.writeString(dir.resolve("adapters/c.yaml"), "domain: X\n");
        Files.writeString(dir.resolve("blueprints/x.yaml"),
                "blueprints:\n  - blueprintId: bp-x\n    version: 2\n    steps:\n      - stepId: S1\n        useTemplate: NOPE\n");
        assertThatThrownBy(() -> ConfigBundleBuilder.build(dir, 1, "ci"))
                .isInstanceOfSatisfying(ConfigBundleBuilder.InvalidConfigException.class, e -> assertThat(e.problems())
                        .anyMatch(p -> p.contains("already has an adapter"))
                        .anyMatch(p -> p.contains("adapterId and sourceTopic are required"))
                        .anyMatch(p -> p.contains("bp-x v2")));
    }
}
