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
    private static final List<String> TYPES = List.of(OutboxStore.TYPE_ANALYTICS);

    private final OutboxStore outbox;
    private final ClickHouseHttp clickhouse;
    private final EngineMetrics metrics;
    private final Clock clock;
    private final String owner;
    private final long leaseMs;
    private final int batchSize;
    private volatile String lastError;

    public AnalyticsWriter(OutboxStore outbox, ClickHouseHttp clickhouse, EngineMetrics metrics, Clock clock, String owner,
                           long leaseMs, int batchSize) {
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
            long now = clock.millis();
            List<Map<String, Object>> milestones = new ArrayList<>();
            List<Map<String, Object>> fallouts = new ArrayList<>();
            for (OutboxStore.Message m : claimed) {
                EntityMutation mu = StoreCodec.mutation(m.payload());
                Map<String, Object> ms = AnalyticsRows.milestone(mu, now);
                if (ms != null) {
                    milestones.add(ms);
                }
                Map<String, Object> fo = AnalyticsRows.fallout(mu, m.payload().getString("routedTeam"), now);
                if (fo != null) {
                    fallouts.add(fo);
                }
            }
            String token = token(claimed);
            try {
                clickhouse.insert("milestone_telemetry", milestones, token + ":m");
                clickhouse.insert("fallout_events", fallouts, token + ":f");
            } catch (IOException | RuntimeException e) {
                lastError = e.getMessage();
                metrics.relayed("analytics-failed", claimed.size());
                LOG.warn("ClickHouse analytics write failed; {} rows wait in the outbox and are retried after their lease: {}",
                        claimed.size(), e.getMessage());
                return written;
            }
            outbox.markAllSent(claimed, new Date(clock.millis()));
            lastError = null;
            metrics.relayed("analytics", claimed.size());
            written += claimed.size();
            if (claimed.size() < batchSize) {
                break;
            }
        }
        return written;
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
