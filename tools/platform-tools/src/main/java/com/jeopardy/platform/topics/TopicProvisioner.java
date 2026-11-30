package com.jeopardy.platform.topics;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewPartitions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Creates and checks Jeopardy's MSK topics (spec 001, FR-021..FR-023).
 *
 * <p>Safe by construction: it never deletes a topic and never reduces partitions. It creates missing topics; drift in
 * partitions or configs is reported and changed only with an explicit flag. {@code dryRun} changes nothing at all.
 *
 * <p>Idempotent under races: the topic list can be stale (KRaft brokers serve metadata from a cache that trails the
 * controller, and another provisioner may run at the same time), so a create that fails with
 * {@link TopicExistsException} is treated as "already present" and the topic is described and checked like any other.
 */
public final class TopicProvisioner {

    public enum Kind { CREATE, OK, PARTITIONS_BELOW, PARTITIONS_ABOVE, CONFIG_DIFFERS, PARTITIONS_INCREASED, CONFIG_APPLIED }

    /** One planned or applied action. {@code remaining} is true when it is drift left unresolved. */
    public record Action(Kind kind, String topic, String detail, boolean remaining) {
        @Override
        public String toString() {
            return kind + " " + topic + (detail.isEmpty() ? "" : ": " + detail);
        }
    }

    public record Options(boolean dryRun, boolean applyConfig, boolean allowPartitionIncrease) {
    }

    /** How long to wait for a broker's metadata to show a topic the cluster says exists. */
    private static final long METADATA_WAIT_MS = 15_000;
    private static final long METADATA_RETRY_BACKOFF_MS = 100;

    private final Admin admin;
    private final Options options;

    public TopicProvisioner(Admin admin, Options options) {
        this.admin = admin;
        this.options = options;
    }

    public List<Action> run(List<TopicDefinitions.Topic> topics)
            throws ExecutionException, InterruptedException, TimeoutException {
        List<Action> actions = new ArrayList<>();
        Set<String> existing = admin.listTopics().names().get(30, TimeUnit.SECONDS);
        for (TopicDefinitions.Topic t : topics) {
            if (!existing.contains(t.name())) {
                if (options.dryRun() || create(t)) {
                    actions.add(new Action(Kind.CREATE, t.name(), t.partitions() + " partitions, replication "
                            + t.replicationFactor() + (options.dryRun() ? " (dry run)" : ""), options.dryRun()));
                    continue;
                }
                // The topic list was stale: it already exists. Fall through and check it like any existing topic.
            }
            checkPartitions(t, actions);
            checkConfigs(t, actions);
        }
        return actions;
    }

    /** Creates the topic; returns false when the broker says it already exists. Any other error propagates. */
    private boolean create(TopicDefinitions.Topic t) throws ExecutionException, InterruptedException {
        NewTopic nt = new NewTopic(t.name(), t.partitions(), t.replicationFactor()).configs(t.configs());
        try {
            admin.createTopics(List.of(nt)).all().get();
            return true;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TopicExistsException) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Runs a metadata read, retrying while the broker does not yet know the topic. Only used for topics the cluster
     * has confirmed exist (listed, or rejected as existing on create), so a persistent unknown-topic error after
     * {@code METADATA_WAIT_MS} is a real failure and propagates.
     */
    private <T> T whenKnown(MetadataRead<T> read) throws ExecutionException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METADATA_WAIT_MS);
        while (true) {
            try {
                return read.get();
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof UnknownTopicOrPartitionException) || System.nanoTime() >= deadline) {
                    throw e;
                }
                Thread.sleep(METADATA_RETRY_BACKOFF_MS);
            }
        }
    }

    @FunctionalInterface
    private interface MetadataRead<T> {
        T get() throws ExecutionException, InterruptedException;
    }

    private void checkPartitions(TopicDefinitions.Topic t, List<Action> actions)
            throws ExecutionException, InterruptedException {
        TopicDescription d = whenKnown(() -> admin.describeTopics(List.of(t.name())).allTopicNames().get().get(t.name()));
        int have = d.partitions().size();
        if (have == t.partitions()) {
            actions.add(new Action(Kind.OK, t.name(), have + " partitions", false));
        } else if (have > t.partitions()) {
            actions.add(new Action(Kind.PARTITIONS_ABOVE, t.name(), "has " + have + ", defined " + t.partitions()
                    + ". Partitions are never reduced; update the definition to match.", true));
        } else if (options.allowPartitionIncrease() && !options.dryRun()) {
            admin.createPartitions(Map.of(t.name(), NewPartitions.increaseTo(t.partitions()))).all().get();
            actions.add(new Action(Kind.PARTITIONS_INCREASED, t.name(), have + " -> " + t.partitions()
                    + (t.keyed() ? ". WARNING: keyed topic, existing keys now map to different partitions; "
                    + "drain consumers before relying on per-key order" : ""), false));
        } else {
            actions.add(new Action(Kind.PARTITIONS_BELOW, t.name(), "has " + have + ", defined " + t.partitions()
                    + ". Re-run with --allow-partition-increase to add partitions"
                    + (t.keyed() ? " (keyed topic: keys will move)" : ""), true));
        }
    }

    private void checkConfigs(TopicDefinitions.Topic t, List<Action> actions)
            throws ExecutionException, InterruptedException {
        if (t.configs().isEmpty()) {
            return;
        }
        ConfigResource res = new ConfigResource(ConfigResource.Type.TOPIC, t.name());
        Config cfg = whenKnown(() -> admin.describeConfigs(List.of(res)).all().get().get(res));
        List<AlterConfigOp> ops = new ArrayList<>();
        List<String> diffs = new ArrayList<>();
        for (Map.Entry<String, String> want : t.configs().entrySet()) {
            ConfigEntry have = cfg.get(want.getKey());
            String haveValue = have == null ? null : have.value();
            if (!want.getValue().equals(haveValue)) {
                diffs.add(want.getKey() + " has " + haveValue + ", defined " + want.getValue());
                ops.add(new AlterConfigOp(new ConfigEntry(want.getKey(), want.getValue()), AlterConfigOp.OpType.SET));
            }
        }
        if (diffs.isEmpty()) {
            return;
        }
        if (options.applyConfig() && !options.dryRun()) {
            admin.incrementalAlterConfigs(Map.of(res, ops)).all().get();
            actions.add(new Action(Kind.CONFIG_APPLIED, t.name(), String.join("; ", diffs), false));
        } else {
            actions.add(new Action(Kind.CONFIG_DIFFERS, t.name(), String.join("; ", diffs)
                    + ". Re-run with --apply-config to change", true));
        }
    }

    /** True when any action is unresolved drift (or a dry-run create). */
    public static boolean hasRemainingDrift(Collection<Action> actions) {
        return actions.stream().anyMatch(Action::remaining);
    }

    public static String summary(Collection<Action> actions) {
        return actions.stream().map(Action::toString).collect(Collectors.joining("\n"));
    }
}
