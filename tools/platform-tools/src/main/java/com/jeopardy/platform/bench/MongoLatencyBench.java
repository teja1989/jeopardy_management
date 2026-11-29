package com.jeopardy.platform.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Measures MongoDB transaction latency for the exact write pattern {@code jeopardy-engine} will use (spec 001,
 * FR-010..FR-017): per event, one multi-document transaction with majority write concern that
 * <ol>
 *   <li>inserts the canonical event with a deterministic {@code _id} (duplicate key = already processed, skip),</li>
 *   <li>reads the journey and updates it with a version compare-and-set,</li>
 *   <li>upserts an SLA timer,</li>
 *   <li>inserts an outbox message.</li>
 * </ol>
 * It writes only to a database whose name ends in {@code _bench}, which it drops and recreates at the start.
 */
public final class MongoLatencyBench {

    /** Collections the transaction touches; their indexes are taken from the shared schema definition. */
    static final List<String> COLLECTIONS = List.of("journeys", "journey_events", "sla_timers", "outbox");
    private static final int MAX_CAS_ATTEMPTS = 5;

    private final BenchConfig config;
    private final AtomicBoolean stop = new AtomicBoolean(false);
    private final AtomicBoolean interrupted = new AtomicBoolean(false);

    public MongoLatencyBench(BenchConfig config) {
        this.config = config;
    }

    /** Ends the run early (for example on SIGTERM). The report is still produced, with verdict INTERRUPTED. */
    public void stopEarly() {
        interrupted.set(true);
        stop.set(true);
    }

    public BenchReport run() {
        ConnectionString cs = new ConnectionString(config.mongoUri());
        MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(cs)
                .writeConcern(WriteConcern.MAJORITY)
                .retryWrites(true)
                .applyToConnectionPoolSettings(p -> p.maxSize(Math.max(10, config.threads() + 4)))
                .build();
        try (MongoClient client = MongoClients.create(settings)) {
            MongoDatabase db = client.getDatabase(config.database());
            requireTransactions(client);
            prepare(db);
            return execute(client, db, cs.getHosts().size());
        }
    }

    /** FR-017: transactions need a replica set or sharded cluster. Fail fast with a clear message otherwise. */
    static void requireTransactions(MongoClient client) {
        Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
        boolean replicaSet = hello.getString("setName") != null;
        boolean mongos = "isdbgrid".equals(hello.getString("msg"));
        if (!replicaSet && !mongos) {
            throw new NotTransactionalException("The MongoDB server is a standalone instance. Multi-document "
                    + "transactions need a replica set or a sharded cluster, so this benchmark cannot measure them.");
        }
    }

    private void prepare(MongoDatabase db) {
        db.drop();
        Map<String, List<IndexSpec>> indexes = loadIndexes();
        for (String name : COLLECTIONS) {
            db.createCollection(name);
            for (IndexSpec ix : indexes.getOrDefault(name, List.of())) {
                db.getCollection(name).createIndex(ix.key(), ix.options());
            }
        }
        MongoCollection<Document> journeys = db.getCollection("journeys");
        List<Document> batch = new ArrayList<>(1000);
        Instant now = Instant.now();
        for (int i = 0; i < config.journeys(); i++) {
            batch.add(new Document("_id", journeyKey(i)).append("version", 0L).append("status", "OPEN")
                    .append("createdAt", now).append("updatedAt", now));
            if (batch.size() == 1000) {
                journeys.insertMany(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            journeys.insertMany(batch);
        }
    }

    private BenchReport execute(MongoClient client, MongoDatabase db, int hosts) {
        TransactionOptions txOptions = TransactionOptions.builder()
                .writeConcern(WriteConcern.MAJORITY)
                .readConcern(ReadConcern.SNAPSHOT)
                .readPreference(ReadPreference.primary())
                .build();
        Counters all = new Counters();
        Counters measured = new Counters();
        long intervalNanos = Math.max(1L, 1_000_000_000L / config.targetRate());
        long start = System.nanoTime();
        long measureFrom = start + TimeUnit.SECONDS.toNanos(config.warmupSeconds());
        long end = measureFrom + TimeUnit.SECONDS.toNanos(config.durationSeconds());
        AtomicLong nextSlot = new AtomicLong(start);
        long[][] samplesPerThread = new long[config.threads()][];
        int[] sampleCounts = new int[config.threads()];
        CountDownLatch done = new CountDownLatch(config.threads());
        byte[] filler = new byte[config.eventBytes()];
        new Random(config.seed()).nextBytes(filler);
        String payload = java.util.Base64.getEncoder().encodeToString(filler).substring(0, config.eventBytes());

        for (int t = 0; t < config.threads(); t++) {
            final int threadIndex = t;
            samplesPerThread[t] = new long[1024];
            Thread worker = new Thread(() -> {
                Random rnd = new Random(config.seed() + threadIndex);
                String[] recent = new String[64];
                String[] recentJourney = new String[64];
                int recentCount = 0;
                long[] samples = samplesPerThread[threadIndex];
                int n = 0;
                try {
                    while (!stop.get()) {
                        long slot = nextSlot.getAndAdd(intervalNanos);
                        // Stop on the schedule OR the clock: when the server can't keep up, slots fall behind real
                        // time and the run must still end on time (and fail the throughput check).
                        if (slot >= end || System.nanoTime() >= end) {
                            break;
                        }
                        long wait = slot - System.nanoTime();
                        if (wait > 0) {
                            LockSupport.parkNanos(wait);
                        }
                        if (stop.get()) {
                            break;
                        }
                        String eventId;
                        String jk;
                        if (recentCount > 0 && rnd.nextDouble() < config.duplicateRatio()) {
                            int i = rnd.nextInt(Math.min(recentCount, recent.length));
                            eventId = recent[i];
                            jk = recentJourney[i];
                        } else {
                            eventId = UUID.randomUUID().toString();
                            jk = journeyKey(rnd.nextInt(config.journeys()));
                        }
                        long t0 = System.nanoTime();
                        Outcome outcome = processEvent(client, db, txOptions, eventId, jk, payload);
                        long micros = (System.nanoTime() - t0) / 1_000;
                        boolean inWindow = t0 >= measureFrom;
                        all.add(outcome);
                        if (inWindow) {
                            measured.add(outcome);
                            if (n == samples.length) {
                                samples = java.util.Arrays.copyOf(samples, samples.length * 2);
                                samplesPerThread[threadIndex] = samples;
                            }
                            samples[n++] = micros;
                        }
                        if (outcome.result == Result.COMMITTED) {
                            recent[recentCount % recent.length] = eventId;
                            recentJourney[recentCount % recent.length] = jk;
                            recentCount++;
                        }
                    }
                } finally {
                    sampleCounts[threadIndex] = n;
                    done.countDown();
                }
            }, "bench-" + t);
            worker.setDaemon(true);
            worker.start();
        }
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopEarly();
        }
        long stoppedAt = Math.min(System.nanoTime(), end);
        double measuredSeconds = Math.max(0.001, (stoppedAt - measureFrom) / 1e9);

        int total = 0;
        for (int c : sampleCounts) {
            total += c;
        }
        long[] merged = new long[total];
        int pos = 0;
        for (int t = 0; t < config.threads(); t++) {
            System.arraycopy(samplesPerThread[t], 0, merged, pos, sampleCounts[t]);
            pos += sampleCounts[t];
        }
        LatencyStats stats = new LatencyStats(merged);
        double achieved = (measured.committed.sum() + measured.duplicates.sum()) / measuredSeconds;

        List<String> problems = checkConsistency(db, all.committed.sum());
        List<String> failures = new ArrayList<>();
        String verdict;
        if (interrupted.get()) {
            verdict = BenchReport.INTERRUPTED;
            failures.add("run was stopped before the planned duration");
        } else if (!problems.isEmpty()) {
            verdict = BenchReport.CONSISTENCY_FAILED;
            failures.add("consistency check failed");
        } else {
            if (stats.percentileMs(99) > config.p99BudgetMs()) {
                failures.add(String.format("p99 %.1f ms is over the %d ms budget", stats.percentileMs(99), config.p99BudgetMs()));
            }
            if (achieved < 0.95 * config.targetRate()) {
                failures.add(String.format("throughput %.1f/s is below 95%% of the %d/s target", achieved, config.targetRate()));
            }
            if (all.errors.sum() > 0) {
                failures.add(all.errors.sum() + " transaction(s) failed after retries");
            }
            verdict = failures.isEmpty() ? BenchReport.PASS : BenchReport.FAIL;
        }
        // Count before cleanup: dropping the database first would always report 0 events stored.
        long eventsStored = db.getCollection("journey_events").countDocuments();
        if (config.cleanup()) {
            db.drop();
        }
        return new BenchReport(config.toString(), hosts, measuredSeconds, config.targetRate(), achieved,
                measured.committed.sum(), measured.duplicates.sum(), all.transientRetries.sum(), all.casRetries.sum(),
                all.errors.sum(), stats.percentileMs(50), stats.percentileMs(95), stats.percentileMs(99), stats.maxMs(),
                problems.isEmpty(), eventsStored, problems, verdict, failures);
    }

    /** One event, one transaction (FR-010). Returns how it ended; never throws for expected outcomes. */
    Outcome processEvent(MongoClient client, MongoDatabase db, TransactionOptions txOptions,
                         String eventId, String journeyKey, String payload) {
        MongoCollection<Document> events = db.getCollection("journey_events");
        MongoCollection<Document> journeys = db.getCollection("journeys");
        MongoCollection<Document> timers = db.getCollection("sla_timers");
        MongoCollection<Document> outbox = db.getCollection("outbox");
        long[] attempts = {0};
        int casAttempts = 0;
        while (true) {
            casAttempts++;
            try (ClientSession session = client.startSession()) {
                session.withTransaction(() -> {
                    attempts[0]++;
                    Instant now = Instant.now();
                    try {
                        events.insertOne(session, new Document("_id", eventId)
                                .append("journeyKey", journeyKey)
                                .append("eventTime", now)
                                .append("receivedAt", now)
                                .append("type", "ACTIVITY_COMPLETED")
                                .append("payload", payload)
                                .append("effects", List.of(new Document("milestoneId", "M1").append("change", "COMPLETED"))));
                    } catch (MongoWriteException e) {
                        if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                            throw new DuplicateEvent();
                        }
                        throw e;
                    }
                    Document journey = journeys.find(session, Filters.eq("_id", journeyKey)).first();
                    if (journey == null) {
                        throw new IllegalStateException("journey " + journeyKey + " was not seeded");
                    }
                    long version = journey.get("version", Number.class).longValue();
                    UpdateResult r = journeys.updateOne(session,
                            Filters.and(Filters.eq("_id", journeyKey), Filters.eq("version", version)),
                            Updates.combine(Updates.set("version", version + 1), Updates.set("updatedAt", now),
                                    Updates.set("lastEventId", eventId)));
                    if (r.getModifiedCount() != 1) {
                        throw new VersionConflict();
                    }
                    timers.replaceOne(session, Filters.eq("_id", journeyKey + ":M1:BREACH"),
                            new Document("journeyKey", journeyKey).append("state", "PENDING")
                                    .append("dueAt", now.plusSeconds(3600)),
                            new ReplaceOptions().upsert(true));
                    outbox.insertOne(session, new Document("type", "UI_UPDATE").append("journeyKey", journeyKey)
                            .append("state", "PENDING").append("createdAt", now).append("eventId", eventId));
                    return null;
                }, txOptions);
                return new Outcome(Result.COMMITTED, attempts[0] - 1, casAttempts - 1);
            } catch (DuplicateEvent e) {
                return new Outcome(Result.DUPLICATE, attempts[0] - 1, casAttempts - 1);
            } catch (VersionConflict e) {
                if (casAttempts >= MAX_CAS_ATTEMPTS) {
                    return new Outcome(Result.ERROR, attempts[0] - 1, casAttempts - 1);
                }
            } catch (MongoException | IllegalStateException e) {
                return new Outcome(Result.ERROR, attempts[0] - 1, casAttempts - 1);
            }
        }
    }

    /**
     * FR-015: every committed transaction left exactly one event, one version bump and one outbox message; duplicates
     * left nothing. Checked per journey.
     */
    static List<String> checkConsistency(MongoDatabase db, long committedTotal) {
        List<String> problems = new ArrayList<>();
        long events = db.getCollection("journey_events").countDocuments();
        long outbox = db.getCollection("outbox").countDocuments();
        if (events != committedTotal) {
            problems.add("events stored " + events + " != transactions committed " + committedTotal);
        }
        if (outbox != committedTotal) {
            problems.add("outbox messages " + outbox + " != transactions committed " + committedTotal);
        }
        Map<String, Long> perJourney = new HashMap<>();
        for (Document d : db.getCollection("journey_events").aggregate(List.of(
                Aggregates.group("$journeyKey", Accumulators.sum("n", 1L))))) {
            perJourney.put(d.getString("_id"), d.get("n", Number.class).longValue());
        }
        int mismatches = 0;
        long versionSum = 0;
        for (Document j : db.getCollection("journeys").find(Filters.gt("version", 0L))) {
            long version = j.get("version", Number.class).longValue();
            versionSum += version;
            long expected = perJourney.getOrDefault(j.getString("_id"), 0L);
            if (version != expected) {
                if (mismatches++ < 5) {
                    problems.add("journey " + j.getString("_id") + " has version " + version + " but " + expected + " events");
                }
            }
        }
        if (mismatches > 5) {
            problems.add("... and " + (mismatches - 5) + " more journey mismatches");
        }
        if (versionSum != committedTotal) {
            problems.add("sum of journey versions " + versionSum + " != transactions committed " + committedTotal);
        }
        return problems;
    }

    static String journeyKey(int i) {
        return String.format("J-%07d", i);
    }

    /** Indexes for the benchmark collections, from the same schema.json the provisioning script applies. */
    static Map<String, List<IndexSpec>> loadIndexes() {
        try (InputStream in = MongoLatencyBench.class.getResourceAsStream("/jeopardy-mongo/schema.json")) {
            if (in == null) {
                throw new IllegalStateException("schema.json is missing from the tool's resources");
            }
            JsonNode root = new ObjectMapper().readTree(in);
            Map<String, List<IndexSpec>> out = new HashMap<>();
            for (JsonNode coll : root.get("collections")) {
                List<IndexSpec> list = new ArrayList<>();
                for (JsonNode ix : coll.get("indexes")) {
                    Document key = new Document();
                    ix.get("key").fields().forEachRemaining(f -> key.append(f.getKey(), f.getValue().asInt()));
                    IndexOptions opts = new IndexOptions();
                    JsonNode o = ix.get("options");
                    if (o != null) {
                        if (o.has("unique")) {
                            opts.unique(o.get("unique").asBoolean());
                        }
                        if (o.has("expireAfterSeconds")) {
                            opts.expireAfter(o.get("expireAfterSeconds").asLong(), TimeUnit.SECONDS);
                        }
                        if (o.has("partialFilterExpression")) {
                            opts.partialFilterExpression(Document.parse(o.get("partialFilterExpression").toString()));
                        }
                    }
                    list.add(new IndexSpec(key, opts));
                }
                out.put(coll.get("name").asText(), list);
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read schema.json", e);
        }
    }

    record IndexSpec(Document key, IndexOptions options) {
    }

    enum Result { COMMITTED, DUPLICATE, ERROR }

    record Outcome(Result result, long transientRetries, long casRetries) {
    }

    static final class Counters {
        final LongAdder committed = new LongAdder();
        final LongAdder duplicates = new LongAdder();
        final LongAdder errors = new LongAdder();
        final LongAdder transientRetries = new LongAdder();
        final LongAdder casRetries = new LongAdder();

        void add(Outcome o) {
            switch (o.result()) {
                case COMMITTED -> committed.increment();
                case DUPLICATE -> duplicates.increment();
                case ERROR -> errors.increment();
            }
            transientRetries.add(o.transientRetries());
            casRetries.add(o.casRetries());
        }
    }

    private static final class DuplicateEvent extends RuntimeException {
        DuplicateEvent() {
            super(null, null, false, false);
        }
    }

    private static final class VersionConflict extends RuntimeException {
        VersionConflict() {
            super(null, null, false, false);
        }
    }

    /** Thrown when the server can't run multi-document transactions (FR-017). */
    public static final class NotTransactionalException extends RuntimeException {
        public NotTransactionalException(String message) {
            super(message);
        }
    }
}
