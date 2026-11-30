package com.jeopardy.platform;

import com.jeopardy.common.kafka.KafkaTlsSettings;
import com.jeopardy.platform.bench.BenchConfig;
import com.jeopardy.platform.bench.BenchReport;
import com.jeopardy.platform.bench.MongoLatencyBench;
import com.jeopardy.platform.topics.TopicDefinitions;
import com.jeopardy.platform.topics.TopicProvisioner;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/**
 * Command line for specs 001 and 003.
 * <pre>
 *   platform-tools bench  [--threads=32 --duration=60 --warmup=10 --rate=250 --journeys=50000
 *                          --event-bytes=1024 --duplicate-ratio=0.01 --p99-budget-ms=50
 *                          --database=jeopardy_bench --cleanup=false]       (MONGODB_URI from the environment)
 *   platform-tools topics --file=infra/msk/topics.json [--dry-run] [--apply-config] [--allow-partition-increase]
 *                                                    (KAFKA_BOOTSTRAP_SERVERS and KAFKA_* TLS from the environment)
 * </pre>
 * Exit codes: 0 ok, 1 threshold failed / Kafka error, 2 usage or environment error, 3 consistency failed,
 * 4 topic drift remains.
 */
public final class PlatformTools {

    public static final int OK = 0;
    public static final int FAILED = 1;
    public static final int USAGE = 2;
    public static final int DRIFT = 4;

    private PlatformTools() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err, System::getenv));
    }

    static int run(String[] args, PrintStream out, PrintStream err, java.util.function.Function<String, String> env) {
        if (args.length == 0) {
            err.println(usage());
            return USAGE;
        }
        try {
            if (List.of("lanes", "config", "archive", "views").contains(args[0])) {
                return ops(args, out, err, env);
            }
            Map<String, String> flags = parseFlags(args);
            return switch (args[0]) {
                case "bench" -> bench(flags, out, err, env);
                case "topics" -> topics(flags, out, err, env);
                default -> {
                    err.println("Unknown command \"" + args[0] + "\".\n" + usage());
                    yield USAGE;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println("ERROR: " + e.getMessage());
            return USAGE;
        } catch (Exception e) {
            err.println("ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return FAILED;
        }
    }

    private static int bench(Map<String, String> flags, PrintStream out, PrintStream err,
                             java.util.function.Function<String, String> env) {
        BenchConfig config = BenchConfig.from(flags, env);
        err.println("Starting " + config);
        MongoLatencyBench bench = new MongoLatencyBench(config);
        CountDownLatch finished = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            bench.stopEarly();
            try {
                finished.await(java.util.concurrent.TimeUnit.SECONDS.toMillis(30), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "bench-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            BenchReport report = bench.run();
            out.println(report.toJsonLine());
            err.print(report.toSummary());
            return report.exitCode();
        } catch (MongoLatencyBench.NotTransactionalException e) {
            err.println("ERROR: " + e.getMessage());
            return USAGE;
        } finally {
            finished.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException alreadyShuttingDown) {
                // JVM is exiting because of a signal; the hook is running and waits for the report above.
            }
        }
    }

    private static int topics(Map<String, String> flags, PrintStream out, PrintStream err,
                              java.util.function.Function<String, String> env) {
        String bootstrap = flags.getOrDefault("bootstrap", env.apply("KAFKA_BOOTSTRAP_SERVERS"));
        if (bootstrap == null || bootstrap.isBlank()) {
            throw new IllegalArgumentException("Set KAFKA_BOOTSTRAP_SERVERS or --bootstrap=host:port");
        }
        Path file = Path.of(flags.getOrDefault("file", "infra/msk/topics.json"));
        TopicProvisioner.Options options = new TopicProvisioner.Options(
                flags.containsKey("dry-run"), flags.containsKey("apply-config"), flags.containsKey("allow-partition-increase"));
        KafkaTlsSettings tls = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, env);
        err.println("Kafka security: " + tls.describe());
        Properties props = tls.applyTo(new Properties());
        props.setProperty(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.setProperty(AdminClientConfig.CLIENT_ID_CONFIG, "jeopardy-platform-tools");
        int timeoutMs = Integer.parseInt(java.util.Objects.requireNonNullElse(env.apply("KAFKA_ADMIN_TIMEOUT_MS"), "60000"));
        props.setProperty(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(Math.min(30_000, timeoutMs)));
        props.setProperty(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, String.valueOf(timeoutMs));
        try (Admin admin = Admin.create(props)) {
            List<TopicDefinitions.Topic> defs = TopicDefinitions.load(file);
            List<TopicProvisioner.Action> actions = new TopicProvisioner(admin, options).run(defs);
            out.println(TopicProvisioner.summary(actions));
            return TopicProvisioner.hasRemainingDrift(actions) ? DRIFT : OK;
        } catch (java.io.IOException e) {
            err.println("ERROR: cannot read " + file + ": " + e.getMessage());
            return USAGE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("ERROR: interrupted");
            return FAILED;
        } catch (Exception e) {
            // Broker errors (authorization, unreachable) must never look like success.
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            err.println("ERROR: Kafka request failed: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return FAILED;
        }
    }

    /** Spec 003: {@code lanes|config|archive <subcommand> --flags}. MongoDB from MONGODB_URI (+ MONGODB_DATABASE). */
    private static int ops(String[] args, PrintStream out, PrintStream err, java.util.function.Function<String, String> env)
            throws Exception {
        if (args.length < 2) {
            err.println(usage());
            return USAGE;
        }
        String sub = args[1];
        Map<String, String> flags = parseFlags(args, 2);
        String uri = env.apply("MONGODB_URI");
        if (uri == null || uri.isBlank()) {
            throw new IllegalArgumentException("Set MONGODB_URI (the event processor's MongoDB user)");
        }
        String database = java.util.Objects.requireNonNullElse(env.apply("MONGODB_DATABASE"), "jeopardy");
        String actor = flags.getOrDefault("actor", java.util.Objects.requireNonNullElse(env.apply("USER"), "platform-tools"));
        java.util.function.Supplier<Admin> kafka = () -> {
            String bootstrap = flags.getOrDefault("bootstrap", env.apply("KAFKA_BOOTSTRAP_SERVERS"));
            if (bootstrap == null || bootstrap.isBlank()) {
                throw new IllegalArgumentException("Set KAFKA_BOOTSTRAP_SERVERS or --bootstrap=host:port");
            }
            Properties props = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, env).applyTo(new Properties());
            props.setProperty(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
            props.setProperty(AdminClientConfig.CLIENT_ID_CONFIG, "jeopardy-platform-tools");
            return Admin.create(props);
        };
        try (com.mongodb.client.MongoClient client = com.mongodb.client.MongoClients.create(uri)) {
            com.jeopardy.platform.ops.OpsCommands ops = new com.jeopardy.platform.ops.OpsCommands(
                    client.getDatabase(database), kafka, out, actor);
            String cmd = args[0] + " " + sub;
            return switch (cmd) {
                case "lanes apply" -> ops.lanesApply(Path.of(required(flags, "file")), flags.containsKey("dry-run"),
                        flags.containsKey("prune"));
                case "lanes list" -> ops.lanesList();
                case "lanes report" -> ops.lanesReport(required(flags, "lane"));
                case "lanes acl-request" -> ops.lanesAclRequest(Path.of(required(flags, "file")),
                        flags.getOrDefault("principal", "<event-processor principal>"),
                        flags.getOrDefault("group-prefix", "jeopardy-ep-"));
                case "config publish" -> ops.configPublish(Path.of(flags.getOrDefault("dir", "config")), flags.containsKey("dry-run"),
                        flags.containsKey("force"));
                case "archive status" -> ops.archiveStatus();
                case "archive backfill" -> ops.archiveBackfill(flags);
                case "views rebuild" -> {
                    out.println("entity_views: " + com.jeopardy.engine.store.engine.EntityViewStore.rebuild(
                            client.getDatabase(database)) + " views built, given their health or their order's health (004/FR-049) from journeys; other existing views untouched");
                    yield 0;
                }
                default -> {
                    err.println("Unknown command \"" + cmd + "\".\n" + usage());
                    yield USAGE;
                }
            };
        }
    }

    private static String required(Map<String, String> flags, String name) {
        String v = flags.get(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return v;
    }

    static Map<String, String> parseFlags(String[] args) {
        return parseFlags(args, 1);
    }

    static Map<String, String> parseFlags(String[] args, int start) {
        Map<String, String> flags = new HashMap<>();
        for (int i = start; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new IllegalArgumentException("Unexpected argument \"" + a + "\". Flags look like --name=value.");
            }
            String body = a.substring(2);
            int eq = body.indexOf('=');
            if (eq < 0) {
                flags.put(body, "true");
            } else {
                flags.put(body.substring(0, eq), body.substring(eq + 1));
            }
        }
        return flags;
    }

    static String usage() {
        return """
                Usage:
                  platform-tools bench  [--threads=N --duration=S --warmup=S --rate=N --journeys=N --event-bytes=N
                                         --duplicate-ratio=R --p99-budget-ms=N --database=NAME_bench --cleanup=true]
                                        reads MONGODB_URI from the environment
                  platform-tools topics [--file=infra/msk/topics.json] [--dry-run] [--apply-config] [--allow-partition-increase]
                                        reads KAFKA_BOOTSTRAP_SERVERS and KAFKA_SECURITY_PROTOCOL / KAFKA_SSL_* from the environment
                  platform-tools lanes apply --file=config/lanes.json [--dry-run] [--prune]
                  platform-tools lanes list | lanes report --lane=ID | lanes acl-request --file=... [--principal=P]
                  platform-tools config publish [--dir=config] [--dry-run] [--force]   YAML fills gaps; MongoDB (Studio) wins unless --force
                  platform-tools archive status
                  platform-tools archive backfill --topic=T (--partition=P --from-offset=A --to-offset=B | --from=ISO --to=ISO)
                  platform-tools views rebuild        build missing entity_views from journeys; add health to old ones
                                        lanes/config/archive read MONGODB_URI (and MONGODB_DATABASE, default jeopardy);
                                        archive backfill by time and archive status also use Kafka as above
                """;
    }
}
