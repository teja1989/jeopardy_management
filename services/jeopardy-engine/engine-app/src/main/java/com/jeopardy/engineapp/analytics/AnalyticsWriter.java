package com.jeopardy.engineapp.analytics;

import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.store.OutboxStore;
import com.jeopardy.engine.store.StoreCodec;
import com.jeopardy.engine.store.analytics.AnalyticsRows;
import com.jeopardy.engine.store.analytics.ClickHouseHttp;
import com.jeopardy.engineapp.ops.EngineMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Drains {@code ANALYTICS} outbox messages into ClickHouse (spec 005, FR-062): {@code milestone_telemetry} and
 * {@code fallout_events}, the tables the dashboards and their materialized views read. Claims are leased, so several
 * engine instances share the work. Each insert carries a deduplication token derived from the claimed message IDs, so
 * a retry after a failure is stored once; messages are marked SENT only after both inserts succeeded. If ClickHouse is
 * down the rows wait in the outbox (the journey path never waits for ClickHouse).
 */
public final class AnalyticsWriter {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsWriter.class);
    private static final List<String> TYPES = List.of(OutboxStore.TYPE_ANALYTICS, OutboxStore.TYPE_ANALYTICS_REPLACE);
    /** Hours younger than this may still receive live rows: their recompute waits (spec 006, FR-007). */
    static final long SETTLE_MS = java.time.Duration.ofHours(2).toMillis();

    private final OutboxStore outbox;
    private final ClickHouseHttp clickhouse;
    private final EngineMetrics metrics;
    private final Clock clock;
    private final String owner;
    private final long leaseMs;
    private final int batchSize;
    private volatile String lastError;
    private final com.mongodb.client.MongoCollection<org.bson.Document> pendingHours;
    private final String database;

    public AnalyticsWriter(OutboxStore outbox, ClickHouseHttp clickhouse, EngineMetrics metrics, Clock clock, String owner,
                           long leaseMs, int batchSize) {
        this(outbox, clickhouse, metrics, clock, owner, leaseMs, batchSize, null, "jeopardy");
    }

    /** @param pendingHours where hours waiting to settle before their recompute are kept ({@code analytics_rebuild_hours}) */
    public AnalyticsWriter(OutboxStore outbox, ClickHouseHttp clickhouse, EngineMetrics metrics, Clock clock, String owner,
                           long leaseMs, int batchSize, com.mongodb.client.MongoCollection<org.bson.Document> pendingHours,
                           String database) {
        this.pendingHours = pendingHours;
        this.database = database;
        this.outbox = outbox;
        this.clickhouse = clickhouse;
        this.metrics = metrics;
        this.clock = clock;
        this.owner = owner;
        this.leaseMs = leaseMs;
        this.batchSize = batchSize;
    }

    /** @return messages written in this run */
    public int runOnce() {
        int written = 0;
        for (int round = 0; round < 10; round++) {
            List<OutboxStore.Message> claimed = outbox.claim(TYPES, clock.millis(), owner, leaseMs, batchSize);
            if (claimed.isEmpty()) {
                break;
            }
            // in creation order: plain rows are flushed before each replacement, so nothing older lands after it
            List<OutboxStore.Message> plain = new ArrayList<>();
            try {
                for (OutboxStore.Message m : claimed) {
                    if (OutboxStore.TYPE_ANALYTICS_REPLACE.equals(m.type())) {
                        written += flush(plain);
                        plain.clear();
                        replace(m);
                        outbox.markAllSent(List.of(m), new Date(clock.millis()));
                        written++;
                    } else {
                        plain.add(m);
                    }
                }
                written += flush(plain);
            } catch (IOException | RuntimeException e) {
                lastError = e.getMessage();
                metrics.relayed("analytics-failed", claimed.size());
                LOG.warn("ClickHouse analytics write failed; rows wait in the outbox and are retried after their lease: {}",
                        e.getMessage());
                return written;
            }
            lastError = null;
            if (claimed.size() < batchSize) {
                break;
            }
        }
        recomputeSettledHours();
        return written;
    }

    private int flush(List<OutboxStore.Message> claimed) throws IOException {
        if (claimed.isEmpty()) {
            return 0;
        }
        long now = clock.millis();
        List<Map<String, Object>> milestones = new ArrayList<>();
        List<Map<String, Object>> fallouts = new ArrayList<>();
        for (OutboxStore.Message m : claimed) {
            rows(m.payload(), now, milestones, fallouts);
        }
        String token = token(claimed);
        clickhouse.insert("milestone_telemetry", milestones, token + ":m");
        clickhouse.insert("fallout_events", fallouts, token + ":f");
        outbox.markAllSent(claimed, new Date(clock.millis()));
        metrics.relayed("analytics", claimed.size());
        return claimed.size();
    }

    private static void rows(org.bson.Document payload, long now, List<Map<String, Object>> milestones,
                             List<Map<String, Object>> fallouts) {
        EntityMutation mu = StoreCodec.mutation(payload);
        Map<String, Object> ms = AnalyticsRows.milestone(mu, now);
        if (ms != null) {
            milestones.add(ms);
        }
        Map<String, Object> fo = AnalyticsRows.fallout(mu, payload.getString("routedTeam"), now);
        if (fo != null) {
            fallouts.add(fo);
        }
    }

    /** A replayed journey: its old rows out, the rebuilt rows in, the hours they touch recomputed (spec 006, FR-007). */
    private void replace(OutboxStore.Message m) throws IOException {
        List<String> keys = m.payload().getList("entityKeys", String.class);
        if (keys == null || keys.isEmpty()) {
            return;
        }
        java.util.Set<String> hours = new java.util.TreeSet<>();
        for (String line : clickhouse.execute(com.jeopardy.engine.store.analytics.AnalyticsCorrection.hoursQuery(database, keys)
                + " FORMAT TabSeparated").split("\n")) {
            if (!line.isBlank()) {
                hours.add(line.strip());
            }
        }
        long now = clock.millis();
        List<Map<String, Object>> milestones = new ArrayList<>();
        List<Map<String, Object>> fallouts = new ArrayList<>();
        for (org.bson.Document row : m.payload().getList("rows", org.bson.Document.class, List.of())) {
            rows(row, now, milestones, fallouts);
            EntityMutation mu = StoreCodec.mutation(row);
            if (mu.getLastEventTimeMs() > 0) {
                hours.add(com.jeopardy.engine.store.analytics.AnalyticsCorrection.hourOf(mu.getLastEventTimeMs()));
            }
        }
        for (String sql : com.jeopardy.engine.store.analytics.AnalyticsCorrection.deletes(database, keys)) {
            clickhouse.execute(sql);
        }
        String token = "rp-" + m.id().toHexString();
        clickhouse.insert("milestone_telemetry", milestones, token + ":m");
        clickhouse.insert("fallout_events", fallouts, token + ":f");
        for (String hour : hours) {
            long hourMs = java.time.LocalDateTime.parse(hour.replace(' ', 'T')).toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
            if (hourMs + 3_600_000L + SETTLE_MS <= now || pendingHours == null) {
                recompute(hour);
            } else if (pendingHours != null) {
                pendingHours.updateOne(com.mongodb.client.model.Filters.eq("_id", hour),
                        com.mongodb.client.model.Updates.set("dueAt", new Date(hourMs + 3_600_000L + SETTLE_MS)),
                        new com.mongodb.client.model.UpdateOptions().upsert(true));
            }
        }
        metrics.relayed("analytics-replace", 1);
    }

    private void recompute(String hour) throws IOException {
        for (String sql : com.jeopardy.engine.store.analytics.AnalyticsCorrection.recomputeHour(database, hour)) {
            clickhouse.execute(sql);
        }
    }

    /** Hours queued by a replay whose live traffic has settled. */
    private void recomputeSettledHours() {
        if (pendingHours == null) {
            return;
        }
        for (org.bson.Document d : pendingHours.find(com.mongodb.client.model.Filters.lte("dueAt", new Date(clock.millis())))) {
            try {
                recompute(d.getString("_id"));
                pendingHours.deleteOne(com.mongodb.client.model.Filters.eq("_id", d.getString("_id")));
            } catch (IOException | RuntimeException e) {
                lastError = e.getMessage();
                LOG.warn("Recomputing hour {} failed, will retry: {}", d.getString("_id"), e.getMessage());
                return;
            }
        }
    }

    public String lastError() {
        return lastError;
    }

    static String token(List<OutboxStore.Message> claimed) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            claimed.stream().map(m -> m.id().toHexString()).sorted().forEach(id -> d.update(id.getBytes(StandardCharsets.US_ASCII)));
            return "an-" + HexFormat.of().formatHex(d.digest()).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
