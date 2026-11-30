package com.jeopardy.processor.lane;

import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.jeopardy.processor.pipeline.ArchiveSink;
import com.jeopardy.processor.pipeline.BatchProcessor;
import com.jeopardy.processor.pipeline.RecordIn;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One consumer thread of a lane (spec 003, FR-016): poll, process, commit, archive.
 *
 * <p>The commit rule lives here and nowhere else: offsets are committed only after {@link BatchProcessor#process}
 * returned, which means every event of the batch is acknowledged and every dead letter and registry link is stored.
 * When processing throws, the consumer is rewound to the batch start and the same records are tried again after a
 * pause (1 s doubling to 30 s). Nothing is ever skipped.
 */
public final class LaneWorker implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(LaneWorker.class);
    static final long MAX_BACKOFF_MS = 30_000;

    /** Test seam: runs after a batch is processed and before its offsets are committed. */
    public interface CommitHook {
        void beforeCommit(LaneDefinition lane, BatchProcessor.Result result);

        CommitHook NONE = (l, r) -> { };
    }

    private final LaneDefinition lane;
    private final Supplier<Consumer<String, String>> consumerFactory;
    private final BatchProcessor processor;
    private final ArchiveSink archive;
    private final ProcessorMetrics metrics;
    private final CommitHook hook;

    private volatile boolean running = true;
    private volatile Consumer<String, String> consumer;
    private volatile LaneState state = LaneState.STOPPED;
    private volatile String detail = "starting";

    public LaneWorker(LaneDefinition lane, Supplier<Consumer<String, String>> consumerFactory, BatchProcessor processor,
                      ArchiveSink archive, ProcessorMetrics metrics, CommitHook hook) {
        this.lane = lane;
        this.consumerFactory = consumerFactory;
        this.processor = processor;
        this.archive = archive;
        this.metrics = metrics;
        this.hook = hook;
    }

    @Override
    public void run() {
        long backoffMs = 0;
        try (Consumer<String, String> c = consumerFactory.get();
             KafkaClientMetrics clientMetrics = new KafkaClientMetrics(c)) {
            consumer = c;
            clientMetrics.bindTo(metrics.registry());
            c.subscribe(List.of(lane.topic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    processor.partitionsReassigned();
                }
            });
            state = LaneState.RUNNING;
            detail = null;
            while (running) {
                ConsumerRecords<String, String> polled;
                try {
                    polled = c.poll(Duration.ofMillis(500));
                } catch (WakeupException e) {
                    break;
                }
                if (polled.isEmpty()) {
                    continue;
                }
                List<RecordIn> batch = new ArrayList<>(polled.count());
                Map<TopicPartition, Long> first = new HashMap<>();
                Map<TopicPartition, OffsetAndMetadata> next = new HashMap<>();
                for (ConsumerRecord<String, String> r : polled) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    first.putIfAbsent(tp, r.offset());
                    next.put(tp, new OffsetAndMetadata(r.offset() + 1));
                    batch.add(new RecordIn(r.topic(), r.partition(), r.offset(), r.timestamp(), r.value()));
                }
                try {
                    Timer.Sample sample = Timer.start(metrics.registry());
                    BatchProcessor.Result result = processor.process(lane, batch);
                    hook.beforeCommit(lane, result);
                    c.commitSync(next);
                    sample.stop(metrics.batchTimer(lane.laneId()));
                    result.rawBatches().forEach(archive::offer);
                    if (state != LaneState.RUNNING) {
                        LOG.info("Lane {} recovered", lane.laneId());
                    }
                    state = LaneState.RUNNING;
                    detail = null;
                    backoffMs = 0;
                } catch (WakeupException e) {
                    break; // stopping: the batch is not committed and will be redelivered
                } catch (RuntimeException e) {
                    metrics.batchFailed(lane.laneId());
                    backoffMs = Math.min(Math.max(1_000, backoffMs * 2), MAX_BACKOFF_MS);
                    state = LaneState.BACKING_OFF;
                    detail = e.getMessage();
                    LOG.warn("Lane {} batch of {} records failed, retrying the same records in {} ms: {}",
                            lane.laneId(), batch.size(), backoffMs, e.toString());
                    rewind(c, first);
                    pause(backoffMs);
                }
            }
        } catch (RuntimeException e) {
            state = LaneState.ERROR;
            detail = e.getMessage();
            LOG.error("Lane {} consumer stopped: {}", lane.laneId(), e.toString());
            return;
        }
        state = LaneState.STOPPED;
        detail = "stopped";
    }

    private static void rewind(Consumer<String, String> c, Map<TopicPartition, Long> first) {
        var assigned = c.assignment();
        first.forEach((tp, offset) -> {
            if (assigned.contains(tp)) {
                c.seek(tp, offset);
            }
        });
    }

    private void pause(long ms) {
        long until = System.currentTimeMillis() + ms;
        while (running && System.currentTimeMillis() < until) {
            try {
                Thread.sleep(Math.min(200, Math.max(1, until - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = false;
            }
        }
    }

    /** Asks the worker to stop; the batch in progress finishes (and commits) first. */
    public void stop() {
        running = false;
        Consumer<String, String> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    public LaneState state() {
        return state;
    }

    public String detail() {
        return detail;
    }
}
