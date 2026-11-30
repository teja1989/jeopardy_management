package com.jeopardy.processor.archive;

import com.jeopardy.engine.core.adapter.EventAdapter;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.engine.store.archive.ArchiveProgressStore.Gap;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.jeopardy.processor.pipeline.BundleHolder;
import com.jeopardy.processor.pipeline.RecordIn;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Re-fills the raw archive (spec 003, FR-022, FR-023). Runs on every instance on a schedule; gaps are claimed with
 * leases, so each is worked by one instance.
 *
 * <ol>
 *   <li>Does nothing while ClickHouse is down.</li>
 *   <li>Turns the trailing range of quiet partitions into gaps (committed offset past the archive for long enough).</li>
 *   <li>Claims open gaps (AUTO, TRAILING, MANUAL) and re-reads exactly those offsets with a group-less consumer
 *       ({@code assign} + {@code seek}): no consumer group, nothing committed, the lane's group is untouched.</li>
 *   <li>Rows get the same redaction and rules as the live path, and deduplication tokens per chunk.</li>
 *   <li>Offsets already deleted by topic retention are counted as expired, never silently skipped.</li>
 * </ol>
 */
public final class ArchiveCatchUpWorker {

    private static final Logger LOG = LoggerFactory.getLogger(ArchiveCatchUpWorker.class);

    private final ArchiveProgressStore progress;
    private final TopicLaneStore lanes;
    private final BundleHolder bundles;
    private final ClickHouseRawEvents clickhouse;
    private final Supplier<Consumer<String, String>> consumerFactory;
    private final Function<String, Map<TopicPartition, OffsetAndMetadata>> committedOffsets;
    private final Function<String, String> groupOf;
    private final ProcessorMetrics metrics;
    private final Clock clock;
    private final String owner;
    private final Duration quietPeriod;
    private final long leaseMs;
    private final int chunkRows;
    private final int maxGapsPerRun;

    private int adapterVersion = -1;
    private EventAdapter adapter;

    public ArchiveCatchUpWorker(ArchiveProgressStore progress, TopicLaneStore lanes, BundleHolder bundles,
                                ClickHouseRawEvents clickhouse, Supplier<Consumer<String, String>> consumerFactory,
                                Function<String, Map<TopicPartition, OffsetAndMetadata>> committedOffsets,
                                Function<String, String> groupOf, ProcessorMetrics metrics, Clock clock, String owner,
                                Duration quietPeriod, long leaseMs, int chunkRows, int maxGapsPerRun) {
        this.progress = progress;
        this.lanes = lanes;
        this.bundles = bundles;
        this.clickhouse = clickhouse;
        this.consumerFactory = consumerFactory;
        this.committedOffsets = committedOffsets;
        this.groupOf = groupOf;
        this.metrics = metrics;
        this.clock = clock;
        this.owner = owner;
        this.quietPeriod = quietPeriod;
        this.leaseMs = leaseMs;
        this.chunkRows = chunkRows;
        this.maxGapsPerRun = maxGapsPerRun;
    }

    /** One pass. @return gaps finished in this pass */
    public synchronized int runOnce() {
        if (!clickhouse.ping()) {
            return 0;
        }
        promoteTrailing();
        int done = 0;
        for (int i = 0; i < maxGapsPerRun; i++) {
            Optional<Gap> claimed = progress.claimGap(owner, new Date(clock.millis()), leaseMs);
            if (claimed.isEmpty()) {
                break;
            }
            if (fill(claimed.get())) {
                done++;
            } else {
                break; // ClickHouse or Kafka trouble: stop this pass, the gap goes back to OPEN
            }
        }
        return done;
    }

    private void promoteTrailing() {
        Date now = new Date(clock.millis());
        Date quietBefore = new Date(now.getTime() - quietPeriod.toMillis());
        for (TopicLaneStore.StoredLane s : lanes.list()) {
            LaneDefinition d = s.definition();
            if (!d.enabled() || d.mode() != LaneDefinition.Mode.LIVE) {
                continue;
            }
            try {
                committedOffsets.apply(groupOf.apply(d.laneId())).forEach((tp, om) -> {
                    if (om != null && tp.topic().equals(d.topic())) {
                        progress.promoteTrailing(tp.topic(), tp.partition(), om.offset(), quietBefore, now)
                                .ifPresent(g -> LOG.info("Quiet partition {}:{}: offsets {}-{} queued for the archive",
                                        g.topic(), g.partition(), g.fromOffset(), g.toOffset()));
                    }
                });
            } catch (RuntimeException e) {
                LOG.debug("Trailing check for lane {} skipped: {}", d.laneId(), e.getMessage());
            }
        }
    }

    /** @return true when the gap was finished (DONE or EXPIRED) */
    boolean fill(Gap gap) {
        Optional<LaneDefinition> lane = lanes.list().stream().map(TopicLaneStore.StoredLane::definition)
                .filter(d -> gap.topic().equals(d.topic())).findFirst();
        String laneId = lane.map(LaneDefinition::laneId).orElse("backfill");
        boolean archiveNoise = lane.map(LaneDefinition::archiveNoise).orElse(false);
        EventAdapter a = adapter();
        if (a == null || !a.registry().hasAdapterForTopic(gap.topic())) {
            progress.releaseGap(gap.id(), owner, "no adapter for topic " + gap.topic()
                    + " in the active config bundle; raw payloads can't be redacted", new Date(clock.millis()));
            return false;
        }
        TopicPartition tp = new TopicPartition(gap.topic(), gap.partition());
        long archived = 0;
        try (Consumer<String, String> c = consumerFactory.get()) {
            c.assign(List.of(tp));
            long logStart = c.beginningOffsets(List.of(tp)).get(tp);
            long logEnd = c.endOffsets(List.of(tp)).get(tp);
            long expired = Math.max(0, Math.min(gap.toOffset() + 1, logStart) - gap.fromOffset());
            long start = Math.max(gap.fromOffset(), logStart);
            long end = Math.min(gap.toOffset(), logEnd - 1);
            if (expired > 0) {
                LOG.warn("Archive gap {}: {} record(s) already deleted by topic retention", gap.id(), expired);
            }
            if (start <= end) {
                c.seek(tp, start);
                List<RawRow> chunk = new ArrayList<>();
                long chunkStart = start;
                int emptyPolls = 0;
                boolean finished = false;
                while (!finished) {
                    var records = c.poll(Duration.ofSeconds(1)).records(tp);
                    if (records.isEmpty()) {
                        if (c.position(tp) > end) {
                            break;
                        }
                        if (++emptyPolls > 30) {
                            throw new IOException("no records returned for 30 s at offset " + c.position(tp));
                        }
                        continue;
                    }
                    emptyPolls = 0;
                    for (ConsumerRecord<String, String> r : records) {
                        if (r.offset() > end) {
                            finished = true;
                            break;
                        }
                        RecordIn in = new RecordIn(r.topic(), r.partition(), r.offset(), r.timestamp(), r.value());
                        RawRow.forOutcome(laneId, archiveNoise, in, a.adapt(new RawKafkaMessage(r.topic(), r.value(),
                                r.timestamp(), r.partition(), r.offset()))).ifPresent(chunk::add);
                        if (chunk.size() >= chunkRows) {
                            archived += flush(gap, chunk, chunkStart);
                            chunkStart = r.offset() + 1;
                        }
                        if (r.offset() >= end) {
                            finished = true;
                            break;
                        }
                    }
                }
                archived += flush(gap, chunk, chunkStart);
            }
            progress.completeGap(gap.id(), owner, archived, expired, new Date(clock.millis()));
            LOG.info("Archive gap {} filled: {} row(s) archived, {} expired", gap.id(), archived, expired);
            return true;
        } catch (IOException | RuntimeException e) {
            progress.releaseGap(gap.id(), owner, e.getMessage(), new Date(clock.millis()));
            LOG.warn("Archive gap {} not finished, will retry: {}", gap.id(), e.getMessage());
            return false;
        }
    }

    private long flush(Gap gap, List<RawRow> chunk, long chunkStart) throws IOException {
        if (chunk.isEmpty()) {
            return 0;
        }
        clickhouse.insert(chunk, "gap:" + gap.id() + ":" + chunkStart);
        int n = chunk.size();
        metrics.catchUpRows(gap.topic(), n);
        chunk.clear();
        if (!progress.extendLease(gap.id(), owner, new Date(clock.millis() + leaseMs))) {
            throw new IOException("lost the claim on gap " + gap.id());
        }
        return n;
    }

    private EventAdapter adapter() {
        BundleHolder.Snapshot b = bundles.current();
        if (b.json() == null) {
            return null;
        }
        if (b.version() != adapterVersion) {
            adapter = new EventAdapter(b.json());
            adapterVersion = b.version();
        }
        return adapter;
    }
}
