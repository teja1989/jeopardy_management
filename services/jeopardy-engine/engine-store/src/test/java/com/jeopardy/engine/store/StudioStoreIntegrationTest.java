package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import com.jeopardy.engine.store.config.StudioStore;
import com.jeopardy.engine.store.config.StudioStore.Kind;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudioStoreIntegrationTest extends MongoTestSupport {

    static final Path CONFIG = Path.of("../../../config");

    @Test
    @DisplayName("005/FR-060 YAML defaults import into MongoDB, assemble into a bundle the engine loads, and publish with an audit")
    void importAssemblePublish() throws Exception {
        ConfigBundleBuilder.Bundle yaml = ConfigBundleBuilder.build(CONFIG, 1, "test");
        StudioStore studio = new StudioStore(db);
        Map<String, Integer> imported = studio.importMissing(yaml.json(), "ci", "yaml", false);
        assertThat(imported.get("adapters")).isEqualTo(yaml.adapters());
        assertThat(imported.get("templates")).isEqualTo(yaml.templates());

        StudioStore.Assembly a = studio.assemble(studio.nextBundleVersion(), "ci");
        assertThat(a.problems()).isEmpty();
        assertThat(a.counts().get("adapters")).isEqualTo(yaml.adapters());

        // Same workflow versions as publishing the YAML directly: pinned entities keep resolving.
        CompiledBlueprintRegistry fromYaml = CompiledBlueprintRegistry.parse(yaml.json());
        CompiledBlueprintRegistry fromStudio = CompiledBlueprintRegistry.parse(a.json());
        assertThat(fromStudio.getExactBlueprintVersion("bp-sales-iphone-upgrade", 1)).isNotNull();
        for (StudioStore.Item w : studio.active(Kind.WORKFLOW)) {
            assertThat(fromYaml.getExactBlueprintVersion(w.id(), w.version())).as(w.id() + " v" + w.version()).isNotNull();
            assertThat(fromStudio.getExactBlueprintVersion(w.id(), w.version())).as(w.id() + " v" + w.version()).isNotNull();
        }

        studio.publish(a, studio.nextBundleVersion(), "admin@example.com", "console", Map.of("changed", "nothing"));
        Document pub = db.getCollection("config_publications").find().first();
        assertThat(pub.getString("publishedBy")).isEqualTo("admin@example.com");
        assertThat(pub.get("audit", Document.class).getString("source")).isEqualTo("console");
        assertThat(studio.latestContentHash()).contains(a.contentHash());
    }

    @Test
    @DisplayName("005/FR-061 MongoDB wins over the YAML: a console change is never overwritten unless forced, and forcing versions only what differs")
    void mongoWinsOverYaml() throws Exception {
        ConfigBundleBuilder.Bundle yaml = ConfigBundleBuilder.build(CONFIG, 1, "test");
        StudioStore studio = new StudioStore(db);
        studio.importMissing(yaml.json(), "ci", "yaml", false);
        StudioStore.Item edited = studio.newVersion(Kind.TEMPLATE, "TMPL_FRAUD_CHECK",
                Document.parse(studio.active(Kind.TEMPLATE).stream().filter(t -> t.id().equals("TMPL_FRAUD_CHECK")).findFirst()
                        .orElseThrow().definition().toJson()).append("defaultDisplayName", "Edited in the console"),
                Map.of("defaultDisplayName", "Edited in the console", "domain", "FRAUD"), "admin", "console");
        assertThat(edited.version()).isEqualTo(2);

        Map<String, Integer> again = studio.importMissing(yaml.json(), "ci", "yaml", false);
        assertThat(again.get("keptFromMongo")).isPositive();
        assertThat(again.entrySet()).filteredOn(e -> !e.getKey().equals("keptFromMongo")).allMatch(e -> e.getValue() == 0);
        assertThat(studio.active(Kind.TEMPLATE).stream().filter(t -> t.id().equals("TMPL_FRAUD_CHECK")).findFirst().orElseThrow()
                .fields().get("defaultDisplayName")).isEqualTo("Edited in the console");

        Map<String, Integer> forcedImport = studio.importMissing(yaml.json(), "ci", "yaml", true);
        assertThat(forcedImport.get("templates")).as("only the template that differs from the YAML gets a version").isEqualTo(1);
        assertThat(forcedImport.get("adapters")).as("unchanged adapters are left alone").isZero();
        StudioStore.Item forced = studio.active(Kind.TEMPLATE).stream().filter(t -> t.id().equals("TMPL_FRAUD_CHECK")).findFirst().orElseThrow();
        assertThat(forced.version()).isEqualTo(3);
        assertThat(forced.source()).isEqualTo("yaml");
        assertThat(studio.versions(Kind.TEMPLATE, "TMPL_FRAUD_CHECK")).hasSize(3);
    }

    @Test
    @DisplayName("005/FR-060 a config that does not compile is refused at publish time, with the reason")
    void invalidConfigIsRefused() throws Exception {
        StudioStore studio = new StudioStore(db);
        // an adapter without a source topic: the processor could never use it
        studio.newVersion(Kind.ADAPTER, "broken", new Document("adapterId", "broken"), Map.of(), "admin", "console");
        StudioStore.Assembly a = studio.assemble(1, "admin");
        assertThat(a.valid()).isFalse();
        assertThatThrownBy(() -> studio.publish(a, 1, "admin", "console", Map.of())).hasMessageContaining("does not validate");
        assertThat(db.getCollection("config_publications").countDocuments()).isZero();
    }

    @Test
    @DisplayName("004/FR-044 a milestone trigger with a malformed nested path is refused at publish, a valid nested or item path is not")
    void badTriggerPathRefused() throws Exception {
        StudioStore studio = new StudioStore(db);
        Document good = Document.parse("{\"templateId\": \"TMPL_OK\", \"triggers\": {\"a\": {\"predicate\": "
                + "{\"path\": \"@.shipment.carrierStatus\", \"op\": \"EQ\", \"value\": \"DELIVERED\"}}}}");
        Document bad = Document.parse("{\"templateId\": \"TMPL_BAD\", \"triggers\": {\"a\": {\"predicate\": "
                + "{\"path\": \"$.order[?(@.x ==\", \"op\": \"EQ\", \"value\": \"Y\"}}}}");
        studio.newVersion(Kind.TEMPLATE, "TMPL_OK", good, Map.of("defaultDisplayName", "Ok", "domain", "ORDER"), "admin", "console");
        assertThat(studio.assemble(1, "admin").problems()).noneMatch(p -> p.contains("JSONPath"));
        studio.newVersion(Kind.TEMPLATE, "TMPL_BAD", bad, Map.of("defaultDisplayName", "Bad", "domain", "ORDER"), "admin", "console");
        assertThat(studio.assemble(1, "admin").problems()).anyMatch(p -> p.contains("not a valid JSONPath"));
    }
}
