package com.jeopardy.platform.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.SchemaManager;
import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.engine.store.archive.ArchiveProgressStore.Gap;
import com.jeopardy.engine.store.config.ConfigBundleBuilder;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.LaneStatsStore;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.mongodb.client.MongoDatabase;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.bson.Document;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Spec 003 operator commands: lanes, config publish, archive status and backfill (FR-040 to FR-042). Every change is
 * made through the same stores the event processor reads, so the processor picks it up within its refresh interval.
 */
public final class OpsCommands {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MongoDatabase db;
    private final Supplier<Admin> kafka;
    private final PrintStream out;
    private final String actor;

    public OpsCommands(MongoDatabase db, Supplier<Admin> kafka, PrintStream out, String actor) {
        this.db = db;
        this.kafka = kafka;
        this.out = out;
        this.actor = actor;
    }

    // ------------------------------------------------------------------ lanes

    /** {@code lanes apply --file=lanes.json [--dry-run] [--prune]}. @return 0, or 2 when any lane is invalid */
    public int lanesApply(Path file, boolean dryRun, boolean prune) throws IOException {
        new SchemaManager().apply(db);
        List<LaneDefinition> defs = readLanes(file);
        Map<String, List<String>> problems = TopicLaneStore.validate(defs);
        if (!problems.isEmpty()) {
            problems.forEach((id, p) -> out.println("REJECTED " + id + ": " + String.join("; ", p)));
            out.println("Nothing applied: fix the file and run again.");
            return 2;
        }
        TopicLaneStore store = new TopicLaneStore(db);
        int rejected = 0;
        Set<String> inFile = new HashSet<>();
        for (LaneDefinition d : defs) {
            inFile.add(d.laneId());
            TopicLaneStore.ApplyResult r = dryRun ? store.plan(d) : store.apply(d, actor, new Date());
            out.printf("%-9s %-24s %s rev %d%s%n", r.outcome(), d.laneId(), d.topic(), r.revision(),
                    r.problems().isEmpty() ? "" : "  " + r.problems());
            if (r.outcome() == TopicLaneStore.Outcome.REJECTED) {
                rejected++;
            }
        }
        if (prune) {
            for (TopicLaneStore.StoredLane s : store.list()) {
                if (!inFile.contains(s.definition().laneId()) && s.definition().enabled()) {
                    out.printf("DISABLE   %-24s (not in %s)%n", s.definition().laneId(), file.getFileName());
                    if (!dryRun) {
                        store.apply(s.definition().withEnabled(false), actor, new Date());
                    }
                }
            }
        }
        if (dryRun) {
            out.println("Dry run: nothing changed.");
        }
        return rejected == 0 ? 0 : 2;
    }

    public int lanesList() {
        TopicLaneStore store = new TopicLaneStore(db);
        out.printf("%-20s %-36s %-7s %-6s %-9s %-4s %s%n", "LANE", "TOPIC", "ENABLED", "MODE", "CONSUMERS", "REV", "UPDATED BY");
        for (TopicLaneStore.StoredLane s : store.list()) {
            LaneDefinition d = s.definition();
            out.printf("%-20s %-36s %-7s %-6s %-9d %-4d %s %s%n", d.laneId(), d.topic(), d.enabled(), d.mode(),
                    d.consumers(), s.revision(), s.updatedBy(), s.updatedAt().toInstant());
        }
        return 0;
    }

    /** The shadow-mode report: how this lane's events resolved, with samples of the ones that didn't. */
    public int lanesReport(String laneId) {
        Document stats = new LaneStatsStore(db).get(laneId);
        if (stats == null) {
            out.println("No stats for lane " + laneId + " yet.");
            return 0;
        }
        Document c = stats.get("counters", Document.class);
        long events = n(c, "events");
        out.println("Lane " + laneId + " since " + stats.getDate("since").toInstant());
        out.printf("  records %d, noise %d, parse errors %d, events %d, oversize %d%n", n(c, "records"), n(c, "noise"),
                n(c, "parseErrors"), events, n(c, "oversize"));
        out.printf("  resolved by business key %d (%s), by process lookup %d (%s), unresolved %d (%s)%n",
                n(c, "byBusinessKey"), pct(n(c, "byBusinessKey"), events), n(c, "byProcessLookup"),
                pct(n(c, "byProcessLookup"), events), n(c, "unresolved"), pct(n(c, "unresolved"), events));
        long needed = n(c, "needed");
        long untracked = n(c, "untracked");
        if (needed + untracked > 0) {
            // 003/FR-019: what ENFORCE would stop (MEASURE) or has stopped (ENFORCE)
            out.printf("  relevance: needed by a workflow %d, untracked tasks %d (%s of events); stopped here %d%n",
                    needed, untracked, pct(untracked, needed + untracked), n(c, "untrackedDropped"));
            List<String> why = new java.util.ArrayList<>();
            for (String r : List.of("TRIGGER", "FALLOUT", "FAILURE", "CANCEL", "PROCESS", "NO_CONFIG")) {
                if (n(c, "relevance_" + r) > 0) {
                    why.add(r.toLowerCase(java.util.Locale.ROOT) + " " + n(c, "relevance_" + r));
                }
            }
            out.println("  needed because: " + (why.isEmpty() ? "-" : String.join(", ", why)));
        }
        List<Document> samples = stats.getList("unresolvedSamples", Document.class, List.of());
        if (!samples.isEmpty()) {
            out.println("  last unresolved:");
            samples.forEach(s -> out.println("    " + s.toJson()));
        }
        return 0;
    }

    /** Prints the MSK ACLs each lane needs, to send to the MSK owners. */
    public int lanesAclRequest(Path file, String principal, String groupPrefix) throws IOException {
        out.println("# MSK ACLs for jeopardy-event-processor (principal " + principal + ")");
        for (LaneDefinition d : readLanes(file)) {
            out.printf("Topic %-40s READ, DESCRIBE%n", d.topic());
            out.printf("Group %-40s READ   (lane %s)%n", groupPrefix + d.laneId(), d.laneId());
        }
        out.println("Topic jeopardy.journey-events.v1                  WRITE, DESCRIBE");
        out.println("Cluster                                           IDEMPOTENT_WRITE");
        out.println("# Archive catch-up reads source topics without a consumer group: no extra group ACL needed.");
        return 0;
    }

    private static List<LaneDefinition> readLanes(Path file) throws IOException {
        JsonNode root = JSON.readTree(file.toFile());
        JsonNode lanes = root.has("lanes") ? root.get("lanes") : root;
        List<LaneDefinition> out = new ArrayList<>();
        for (JsonNode l : lanes) {
            Map<String, Object> m = JSON.convertValue(l, JSON.getTypeFactory().constructMapType(HashMap.class, String.class, Object.class));
            out.add(LaneDefinition.fromMap(m));
        }
        return out;
    }

    // ------------------------------------------------------------------ config

    /**
     * {@code config publish --dir=config [--force] [--dry-run]} (spec 005, FR-061). The YAML in git holds defaults;
     * MongoDB, edited in the console's Workflow Studio, takes precedence. Items MongoDB doesn't have yet are imported
     * from the YAML (an item already there is left alone unless {@code --force}, which saves the YAML as a new
     * version); then the bundle is assembled from MongoDB, validated and published, unless it is unchanged.
     */
    public int configPublish(Path dir, boolean dryRun, boolean force) throws Exception {
        new SchemaManager().apply(db);
        com.jeopardy.engine.store.config.StudioStore studio = new com.jeopardy.engine.store.config.StudioStore(db);
        ConfigBundleBuilder.Bundle b;
        try {
            b = ConfigBundleBuilder.build(dir, 0, actor);
        } catch (ConfigBundleBuilder.InvalidConfigException e) {
            out.println(e.getMessage());
            out.println("Nothing published.");
            return 2;
        }
        out.printf("YAML: %d adapters, %d templates, %d workflows, %d order types%n", b.adapters(), b.templates(),
                b.blueprints(), b.orderTypes());
        if (dryRun) {
            out.println("Dry run: the YAML validates. MongoDB items take precedence; nothing was imported or published.");
            return 0;
        }
        java.util.Map<String, Integer> imported = studio.importMissing(b.json(), actor, "yaml", force);
        out.println((force ? "Imported from YAML (forced, new versions): " : "Imported from YAML (missing in MongoDB only): ") + imported);
        if (!force && imported.getOrDefault("keptFromMongo", 0) > 0) {
            out.println("MongoDB takes precedence: " + imported.get("keptFromMongo")
                    + " item(s) already in MongoDB were left as they are (use --force to add the YAML as new versions).");
        }
        int next = studio.nextBundleVersion();
        com.jeopardy.engine.store.config.StudioStore.Assembly a = studio.assemble(next, actor);
        if (!a.valid()) {
            a.problems().forEach(p -> out.println("  - " + p));
            out.println("Nothing published.");
            return 2;
        }
        if (studio.latestContentHash().filter(h -> h.equals(a.contentHash())).isPresent()) {
            out.println("Unchanged since the latest publication: nothing published.");
            return 0;
        }
        studio.publish(a, next, actor, "cli", java.util.Map.of("imported", imported));
        out.println("Published v" + next + " " + a.counts() + ". Running apps pick it up within their bundle refresh (30 s).");
        return 0;
    }

    // ------------------------------------------------------------------ archive

    public int archiveStatus() {
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        List<Gap> open = a.gaps(List.of("OPEN", "CLAIMED"));
        Map<TopicPartition, Long> logStart = new HashMap<>();
        if (!open.isEmpty() && kafka != null) {
            try (Admin admin = kafka.get()) {
                Map<TopicPartition, OffsetSpec> req = new HashMap<>();
                open.forEach(g -> req.put(new TopicPartition(g.topic(), g.partition()), OffsetSpec.earliest()));
                admin.listOffsets(req).all().get(30, TimeUnit.SECONDS).forEach((tp, r) -> logStart.put(tp, r.offset()));
            } catch (Exception e) {
                out.println("(Kafka not reachable, retention check skipped: " + e.getMessage() + ")");
            }
        }
        out.println("Archive progress (archived through offset):");
        a.progress().forEach(p -> out.printf("  %s:%d  %d  (updated %s)%n", p.topic(), p.partition(), p.archivedThrough(),
                p.updatedAt().toInstant()));
        out.println(open.isEmpty() ? "No open gaps." : "Open gaps:");
        for (Gap g : open) {
            Long start = logStart.get(new TopicPartition(g.topic(), g.partition()));
            String risk = start == null ? "" : start > g.fromOffset() ? "  EXPIRING: offsets below " + start + " are gone" : "  ok";
            out.printf("  %-40s %s %s attempts %d%s%s%n", g.id(), g.source(), g.status(), g.attempts(),
                    g.lastError() == null ? "" : "  last error: " + g.lastError(), risk);
        }
        return 0;
    }

    /** {@code archive backfill --topic=T --partition=P --from-offset=A --to-offset=B} or {@code --from=ISO --to=ISO}. */
    public int archiveBackfill(Map<String, String> f) throws Exception {
        String topic = required(f, "topic");
        ArchiveProgressStore a = new ArchiveProgressStore(db);
        new SchemaManager().apply(db);
        List<Gap> created = new ArrayList<>();
        if (f.containsKey("from-offset")) {
            int partition = Integer.parseInt(required(f, "partition"));
            created.add(a.addGap(topic, partition, Long.parseLong(f.get("from-offset")), Long.parseLong(required(f, "to-offset")),
                    ArchiveProgressStore.GapSource.MANUAL, new Date()));
        } else {
            Instant from = Instant.parse(required(f, "from"));
            Instant to = Instant.parse(required(f, "to"));
            try (Admin admin = kafka.get()) {
                int partitions = admin.describeTopics(List.of(topic)).allTopicNames().get(30, TimeUnit.SECONDS)
                        .get(topic).partitions().size();
                for (int p = 0; p < partitions; p++) {
                    TopicPartition tp = new TopicPartition(topic, p);
                    long start = offsetAt(admin, tp, from);
                    long end = offsetAt(admin, tp, to) - 1;
                    if (end >= start) {
                        created.add(a.addGap(topic, p, start, end, ArchiveProgressStore.GapSource.MANUAL, new Date()));
                    }
                }
            }
        }
        created.forEach(g -> out.printf("Queued %s (%d offsets)%n", g.id(), g.toOffset() - g.fromOffset() + 1));
        out.println(created.isEmpty() ? "Nothing in that range." : "Running processors archive these within their catch-up interval.");
        return 0;
    }

    private static long offsetAt(Admin admin, TopicPartition tp, Instant t) throws Exception {
        long o = admin.listOffsets(Map.of(tp, OffsetSpec.forTimestamp(t.toEpochMilli()))).all().get(30, TimeUnit.SECONDS)
                .get(tp).offset();
        if (o >= 0) {
            return o;
        }
        return admin.listOffsets(Map.of(tp, OffsetSpec.latest())).all().get(30, TimeUnit.SECONDS).get(tp).offset();
    }

    private static String required(Map<String, String> f, String name) {
        String v = f.get(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return v;
    }

    private static long n(Document c, String k) {
        Object v = c == null ? null : c.get(k);
        return v == null ? 0 : ((Number) v).longValue();
    }

    private static String pct(long part, long total) {
        return total == 0 ? "-" : String.format("%.1f%%", 100.0 * part / total);
    }
}
