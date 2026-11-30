package com.jeopardy.platform.topics;

import com.jeopardy.platform.topics.TopicProvisioner.Action;
import com.jeopardy.platform.topics.TopicProvisioner.Kind;
import com.jeopardy.platform.topics.TopicProvisioner.Options;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.ListTopicsResult;
import org.apache.kafka.common.config.ConfigResource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Kafka broker (spec 001, FR-020..FR-023, SC-004). */
@Testcontainers
class TopicProvisionerIntegrationTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");

    static Admin admin;

    @TempDir
    Path dir;

    @BeforeAll
    static void connect() {
        Properties p = new Properties();
        p.setProperty(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        admin = Admin.create(p);
    }

    @AfterAll
    static void close() {
        admin.close();
    }

    /** Same shape as infra/msk/topics.json, sized for a one-broker test cluster. */
    private Path defs(String prefix, int partitions, String retentionMs) throws Exception {
        Path f = dir.resolve("topics-" + UUID.randomUUID() + ".json");
        Files.writeString(f, """
                {"topics":[
                  {"name":"%1$s.journey-events.v1","partitions":%2$d,"replicationFactor":1,"keyed":true,
                   "configs":{"retention.ms":"%3$s","cleanup.policy":"delete","compression.type":"zstd","min.insync.replicas":"1"}},
                  {"name":"%1$s.notifications.v1","partitions":2,"replicationFactor":1,"keyed":true,
                   "configs":{"retention.ms":"259200000","compression.type":"zstd"}}
                ]}""".formatted(prefix, partitions, retentionMs));
        return f;
    }

    private List<Action> run(Path file, Options o) throws Exception {
        return new TopicProvisioner(admin, o).run(TopicDefinitions.load(file));
    }

    private static final Options DEFAULT = new Options(false, false, false);

    @Test
    @DisplayName("001/SC-004 creates both topics, a re-run reports no changes, config drift is reported and left alone (FR-021)")
    void createThenIdempotentThenDriftReported() throws Exception {
        String prefix = "t" + System.nanoTime();
        Path f = defs(prefix, 4, "604800000");

        List<Action> first = run(f, DEFAULT);
        assertThat(first).filteredOn(a -> a.kind() == Kind.CREATE).hasSize(2);
        var desc = admin.describeTopics(List.of(prefix + ".journey-events.v1")).allTopicNames().get();
        assertThat(desc.get(prefix + ".journey-events.v1").partitions()).hasSize(4);
        assertThat(config(prefix + ".journey-events.v1", "compression.type")).isEqualTo("zstd");

        List<Action> second = run(f, DEFAULT);
        assertThat(second).allMatch(a -> a.kind() == Kind.OK);
        assertThat(TopicProvisioner.hasRemainingDrift(second)).isFalse();

        setConfig(prefix + ".journey-events.v1", "retention.ms", "1000");
        List<Action> third = run(f, DEFAULT);
        assertThat(third).anyMatch(a -> a.kind() == Kind.CONFIG_DIFFERS && a.detail().contains("retention.ms"));
        assertThat(TopicProvisioner.hasRemainingDrift(third)).isTrue();
        assertThat(config(prefix + ".journey-events.v1", "retention.ms")).isEqualTo("1000");

        List<Action> fixed = run(f, new Options(false, true, false));
        assertThat(fixed).anyMatch(a -> a.kind() == Kind.CONFIG_APPLIED);
        assertThat(config(prefix + ".journey-events.v1", "retention.ms")).isEqualTo("604800000");
    }

    @Test
    @DisplayName("001/FR-021 never reduces partitions; increases only with the explicit flag and warns for keyed topics")
    void partitionsNeverReducedIncreasedOnlyWithFlag() throws Exception {
        String prefix = "p" + System.nanoTime();
        run(defs(prefix, 3, "604800000"), DEFAULT);
        String topic = prefix + ".journey-events.v1";

        List<Action> more = run(defs(prefix, 6, "604800000"), DEFAULT);
        assertThat(more).anyMatch(a -> a.kind() == Kind.PARTITIONS_BELOW && a.remaining());
        assertThat(partitions(topic)).isEqualTo(3);

        List<Action> increased = run(defs(prefix, 6, "604800000"), new Options(false, false, true));
        assertThat(increased).anyMatch(a -> a.kind() == Kind.PARTITIONS_INCREASED && a.detail().contains("WARNING"));
        assertThat(partitions(topic)).isEqualTo(6);

        List<Action> fewer = run(defs(prefix, 2, "604800000"), new Options(false, true, true));
        assertThat(fewer).anyMatch(a -> a.kind() == Kind.PARTITIONS_ABOVE && a.remaining());
        assertThat(partitions(topic)).isEqualTo(6);
        assertThat(admin.listTopics().names().get()).contains(topic);
    }

    @Test
    @DisplayName("001/FR-021 a stale topic list is not an error: an existing topic is checked, never re-created or shrunk")
    void staleTopicListTreatsExistingTopicAsPresent() throws Exception {
        String prefix = "s" + System.nanoTime();
        String topic = prefix + ".journey-events.v1";
        // Snapshot the topic list before the topics exist, then serve it to later runs. This is what a broker whose
        // metadata trails the controller (or a concurrent provisioner) looks like, made deterministic.
        ListTopicsResult stale = admin.listTopics();
        assertThat(stale.names().get()).noneMatch(n -> n.startsWith(prefix));
        run(defs(prefix, 3, "604800000"), DEFAULT);
        Admin lagging = staleListing(stale);

        List<Action> same = new TopicProvisioner(lagging, DEFAULT).run(TopicDefinitions.load(defs(prefix, 3, "604800000")));
        assertThat(same).hasSize(2).allMatch(a -> a.kind() == Kind.OK);
        assertThat(TopicProvisioner.hasRemainingDrift(same)).isFalse();

        List<Action> more = new TopicProvisioner(lagging, DEFAULT).run(TopicDefinitions.load(defs(prefix, 6, "604800000")));
        assertThat(more).noneMatch(a -> a.kind() == Kind.CREATE)
                .anyMatch(a -> a.kind() == Kind.PARTITIONS_BELOW && a.topic().equals(topic) && a.remaining());
        assertThat(partitions(topic)).isEqualTo(3);

        List<Action> fewer = new TopicProvisioner(lagging, new Options(false, true, true))
                .run(TopicDefinitions.load(defs(prefix, 2, "1000")));
        assertThat(fewer).anyMatch(a -> a.kind() == Kind.PARTITIONS_ABOVE && a.remaining())
                .anyMatch(a -> a.kind() == Kind.CONFIG_APPLIED && a.detail().contains("retention.ms"));
        assertThat(partitions(topic)).isEqualTo(3);
        assertThat(config(topic, "retention.ms")).isEqualTo("1000");
    }

    /** The real admin client, except {@code listTopics()} always returns {@code snapshot}. */
    private static Admin staleListing(ListTopicsResult snapshot) {
        return (Admin) Proxy.newProxyInstance(Admin.class.getClassLoader(), new Class<?>[] {Admin.class}, (p, m, args) -> {
            if (m.getName().equals("listTopics") && m.getParameterCount() == 0) {
                return snapshot;
            }
            try {
                return m.invoke(admin, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @Test
    @DisplayName("001/FR-023 dry run plans the creates and changes nothing")
    void dryRunChangesNothing() throws Exception {
        String prefix = "d" + System.nanoTime();
        List<Action> plan = run(defs(prefix, 2, "604800000"), new Options(true, true, true));
        assertThat(plan).filteredOn(a -> a.kind() == Kind.CREATE).hasSize(2).allMatch(a -> a.detail().contains("dry run"));
        assertThat(admin.listTopics().names().get()).noneMatch(n -> n.startsWith(prefix));
    }

    @Test
    @DisplayName("001/FR-022 the command line connects with KAFKA_* settings and exits 0 when nothing is left to do")
    void commandLineEndToEnd() throws Exception {
        String prefix = "c" + System.nanoTime();
        Path f = defs(prefix, 2, "604800000");
        Map<String, String> env = Map.of("KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers());
        var out = new java.io.ByteArrayOutputStream();
        var err = new java.io.ByteArrayOutputStream();
        int dry = com.jeopardy.platform.PlatformToolsAccess.run(new String[] {"topics", "--file=" + f, "--dry-run"},
                new java.io.PrintStream(out), new java.io.PrintStream(err), env::get);
        assertThat(dry).isEqualTo(4);
        int create = com.jeopardy.platform.PlatformToolsAccess.run(new String[] {"topics", "--file=" + f},
                new java.io.PrintStream(out), new java.io.PrintStream(err), env::get);
        assertThat(create).isZero();
        assertThat(err.toString()).contains("Kafka security: PLAINTEXT");
        assertThat(out.toString()).contains("CREATE " + prefix + ".journey-events.v1");
    }

    @Test
    @DisplayName("001/FR-021 a broker error is reported as a failure, never as success")
    void brokerErrorIsAFailure() throws Exception {
        Path f = defs("e" + System.nanoTime(), 2, "604800000");
        Map<String, String> env = Map.of("KAFKA_BOOTSTRAP_SERVERS", "127.0.0.1:1", "KAFKA_ADMIN_TIMEOUT_MS", "4000");
        var err = new java.io.ByteArrayOutputStream();
        int code = com.jeopardy.platform.PlatformToolsAccess.run(new String[] {"topics", "--file=" + f},
                new java.io.PrintStream(new java.io.ByteArrayOutputStream()), new java.io.PrintStream(err), env::get);
        assertThat(code).isEqualTo(1);
        assertThat(err.toString()).contains("ERROR: Kafka request failed");
    }

    private static int partitions(String topic) throws Exception {
        return admin.describeTopics(List.of(topic)).allTopicNames().get().get(topic).partitions().size();
    }

    private static String config(String topic, String key) throws Exception {
        ConfigResource r = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        return admin.describeConfigs(List.of(r)).all().get().get(r).get(key).value();
    }

    private static void setConfig(String topic, String key, String value) throws Exception {
        ConfigResource r = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        admin.incrementalAlterConfigs(Map.of(r, List.of(new AlterConfigOp(new ConfigEntry(key, value), AlterConfigOp.OpType.SET))))
                .all().get();
    }
}
