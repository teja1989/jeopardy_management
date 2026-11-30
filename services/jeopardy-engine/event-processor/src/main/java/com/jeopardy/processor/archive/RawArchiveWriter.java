package com.jeopardy.processor.archive;

import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.jeopardy.processor.pipeline.ArchiveSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The archive path's live writer (spec 003, FR-020 to FR-022). The journey path {@link #offer offers} each committed
 * batch and moves on; this single thread writes batches to ClickHouse in order and records progress.
 *
 * <p>It never slows the journey path: when the queue is full, or ClickHouse failed recently (cool-down), batches are
 * dropped and counted. Nothing else is needed to heal that: the next successful write of the partition doesn't
 * continue from the archived offset, so {@link ArchiveProgressStore#recordArchived} records the hole as a gap, and the
 * catch-up worker re-reads it from Kafka.
 */
public final class RawArchiveWriter implements ArchiveSink, Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(RawArchiveWriter.class);

    private final BlockingQueue<RawBatch> queue;
    private final ClickHouseRawEvents clickhouse;
    private final ArchiveProgressStore progress;
    private final ProcessorMetrics metrics;
    private final Clock clock;
    private final Duration coolDown;

    private volatile boolean running = true;
    private volatile long coolDownUntil;
    private volatile String lastError;
    private long lastErrorLogMs;

    public RawArchiveWriter(int capacity, ClickHouseRawEvents clickhouse, ArchiveProgressStore progress,
                            ProcessorMetrics metrics, Clock clock, Duration coolDown) {
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.clickhouse = clickhouse;
        this.progress = progress;
        this.metrics = metrics;
        this.clock = clock;
        this.coolDown = coolDown;
        metrics.gauge("jeopardy.archive.queue.depth", queue, BlockingQueue::size);
    }

    @Override
    public boolean offer(RawBatch batch) {
        if (!running || clock.millis() < coolDownUntil || !queue.offer(batch)) {
            metrics.archiveDropped(batch.laneId(), batch.rows().size());
            return false;
        }
        return true;
    }

    @Override
    public void run() {
        while (running || !queue.isEmpty()) {
            RawBatch b;
            try {
                b = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (b != null) {
                write(b);
            }
        }
    }

    /** Writes one batch now (also used by tests). */
    void write(RawBatch b) {
        if (clock.millis() < coolDownUntil) {
            metrics.archiveDropped(b.laneId(), b.rows().size());
            return;
        }
        try {
            clickhouse.insert(b.rows(), b.dedupToken());
        } catch (Exception e) {
            coolDownUntil = clock.millis() + coolDown.toMillis();
            lastError = e.getMessage();
            metrics.archiveDropped(b.laneId(), b.rows().size());
            long now = clock.millis();
            if (now - lastErrorLogMs > 60_000) { // one line a minute during an outage, not one per batch
                lastErrorLogMs = now;
                LOG.warn("Raw archive write failed; journeys are unaffected, the gap is re-filled once ClickHouse "
                        + "is back: {}", e.getMessage());
            }
            return;
        }
        metrics.archiveWritten(b.laneId(), b.rows().size());
        try {
            progress.recordArchived(b.topic(), b.partition(), b.fromOffset(), b.toOffset(), new Date(clock.millis()))
                    .ifPresent(g -> LOG.info("Raw archive gap recorded: {} offsets {}-{} (will be re-filled)",
                            g.topic() + ":" + g.partition(), g.fromOffset(), g.toOffset()));
        } catch (RuntimeException e) {
            // Rows are stored; progress didn't move. The next write records this range as a gap again and catch-up
            // re-archives it: at worst a duplicate raw row (readers dedupe by source position).
            LOG.warn("Raw archive progress not saved for {}:{}: {}", b.topic(), b.partition(), e.getMessage());
        }
    }

    public boolean coolingDown() {
        return clock.millis() < coolDownUntil;
    }

    public String lastError() {
        return lastError;
    }

    public int queued() {
        return queue.size();
    }

    /** Stops taking batches and finishes the queued ones. */
    public void stop() {
        running = false;
    }
}
