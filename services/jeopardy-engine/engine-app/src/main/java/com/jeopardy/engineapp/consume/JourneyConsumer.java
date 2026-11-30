package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.jeopardy.engine.store.engine.WatermarkStore;
import com.jeopardy.engineapp.ops.EngineMetrics;
import io.micrometer.core.instrument.Timer;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One consumer thread of {@code jeopardy.journey-events.v1} (spec 004, FR-001..FR-004, FR-010).
 *
 * <p>Each record is applied in its own transaction. A record that fails on its own is parked as a PROCESSING dead
 * letter and the batch goes on; an infrastructure failure stops the batch, which is rewound and retried after a pause
 * (1 s doubling to 30 s) without committing. Offsets are committed only when every record is applied or parked.
 * Redelivered records are discarded by event ID inside the unit of work.
 */
public final class JourneyConsumer implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(JourneyConsumer.class);
    static final long MAX_BACKOFF_MS = 30_000;

    public enum State { WAITING_FOR_CONFIG, RUNNING, BACKING_OFF, ERROR, STOPPED }

    /** Shared collaborators of every consumer thread. */
    public record Context(String topic, String owner, EngineHandle engine, DeadLetterStore deadLetters,
                          WatermarkStore watermarks, EngineMetrics metrics, Clock clock, Duration retryWindow,
                          Duration heartbeat) {
    }

    private io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics bind(Consumer<String, String> c) {
        io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics m = new io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics(c);
        m.bindTo(ctx.metrics().registry());
        return m;
    }

    private final Context ctx;
    private final Supplier<Consumer<String, String>> consumerFactory;
    private final PartitionProgress progress = new PartitionProgress();
    private volatile boolean running = true;
    private volatile Consumer<String, String> consumer;
    private volatile State state = State.STOPPED;
    private volatile String detail = "starting";

    public JourneyConsumer(Context ctx, Supplier<Consumer<String, String>> consumerFactory) {
        this.ctx = ctx;
        this.consumerFactory = consumerFactory;
    }

    @Override
    public void run() {
        while (running && !ctx.engine().sync()) {
            state = State.WAITING_FOR_CONFIG;
            detail = "no config publication yet";
            pause(1_000);
        }
        long backoffMs = 0;
        long lastHeartbeat = 0;
        try (Consumer<String, String> c = consumerFactory.get();
             // consumer lag and fetch rates for this thread (spec 007, FR-005); closed with the consumer
             io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics kafkaMetrics = bind(c)) {
            consumer = c;
            c.subscribe(List.of(ctx.topic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    progress.revoked(partitions);
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    progress.assigned(partitions, ctx.clock().millis());
                }
            });
            state = State.RUNNING;
            detail = null;
            while (running) {
                ConsumerRecords<String, String> polled;
                try {
                    polled = c.poll(Duration.ofMillis(500));
                } catch (WakeupException e) {
                    break;
                }
                Map<TopicPartition, Long> first = new HashMap<>();
                try {
                    if (!polled.isEmpty()) {
                        ctx.engine().sync();
                        Timer.Sample sample = Timer.start(ctx.metrics().registry());
                        Map<TopicPartition, OffsetAndMetadata> next = new HashMap<>();
                        List<long[]> applied = new ArrayList<>(); // partition, event time
                        for (ConsumerRecord<String, String> r : polled) {
                            TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                            first.putIfAbsent(tp, r.offset());
                            applied.add(new long[] {r.partition(), apply(r)});
                            next.put(tp, new OffsetAndMetadata(r.offset() + 1));
                        }
                        c.commitSync(next);
                        sample.stop(ctx.metrics().batchTimer());
                        long now = ctx.clock().millis();
                        applied.forEach(a -> progress.applied((int) a[0], a[1], now));
                        report(c);
                        lastHeartbeat = now;
                    } else if (ctx.clock().millis() - lastHeartbeat >= ctx.heartbeat().toMillis()) {
                        report(c);
                        lastHeartbeat = ctx.clock().millis();
                    }
                    if (state != State.RUNNING) {
                        LOG.info("Journey consumer {} recovered", ctx.owner());
                    }
                    state = State.RUNNING;
                    detail = null;
                    backoffMs = 0;
                } catch (WakeupException e) {
                    break; // stopping: the batch is not committed and will be redelivered
                } catch (RuntimeException e) {
                    ctx.metrics().batchFailed();
                    backoffMs = Math.min(Math.max(1_000, backoffMs * 2), MAX_BACKOFF_MS);
                    state = State.BACKING_OFF;
                    detail = e.getMessage();
                    LOG.warn("Journey batch of {} records failed, retrying the same records in {} ms: {}",
                            polled.count(), backoffMs, e.toString());
                    var assigned = c.assignment();
                    first.forEach((tp, offset) -> {
                        if (assigned.contains(tp)) {
                            c.seek(tp, offset);
                        }
                    });
                    pause(backoffMs);
                }
            }
        } catch (RuntimeException e) {
            state = State.ERROR;
            detail = e.getMessage();
            LOG.error("Journey consumer {} stopped: {}", ctx.owner(), e.toString());
            return;
        } finally {
            ctx.engine().close();
        }
        state = State.STOPPED;
        detail = "stopped";
    }

    /**
     * Applies one record, or parks it. Throws only for infrastructure failures (the batch is retried).
     *
     * @return the event time, for the partition's watermark (0 when unknown)
     */
    private long apply(ConsumerRecord<String, String> r) {
        CanonicalEvent event;
        try {
            event = CanonicalEventCodec.fromJson(r.value());
        } catch (RuntimeException e) {
            park(r, null, e, false);
            return 0;
        }
        String journeyKey = r.key();
        try {
            if (journeyKey == null || journeyKey.isBlank()) {
                throw new IllegalArgumentException("record has no journey key");
            }
            JourneyUnitOfWork.Outcome o = ctx.engine().uow().applyEvent(journeyKey, event, ctx.clock().millis());
            ctx.metrics().events(o.status() == JourneyUnitOfWork.Status.APPLIED ? "applied" : "duplicate", 1);
        } catch (RuntimeException e) {
            if (Failures.isInfrastructure(e)) {
                throw e;
            }
            park(r, event, e, journeyKey != null && !journeyKey.isBlank());
        }
        return event.getEventTimeMs();
    }

    private void park(ConsumerRecord<String, String> r, CanonicalEvent event, RuntimeException e, boolean retryable) {
        Date now = new Date(ctx.clock().millis());
        Map<String, Object> details = new HashMap<>();
        if (r.key() != null) {
            details.put("journeyKey", r.key());
        }
        if (event != null && event.getEntityKey() != null) {
            details.put("entityKey", event.getEntityKey());
        }
        details.put("error", e.getClass().getName());
        Date retryUntil = retryable ? new Date(now.getTime() + ctx.retryWindow().toMillis()) : null;
        ctx.deadLetters().park(new DeadLetterStore.DeadLetter(DeadLetterStore.DeadLetter.idOf(r.topic(), r.partition(), r.offset()),
                DeadLetterStore.Stage.PROCESSING, Failures.reason(e), r.topic(), r.partition(), r.offset(), null,
                event == null ? null : event.getEventId(), retryUntil, null, r.value(), details), now);
        ctx.metrics().events("parked", 1);
        LOG.warn("Parked journey-topic record {}:{}:{} as PROCESSING dead letter: {}", r.topic(), r.partition(), r.offset(),
                Failures.reason(e));
    }

    private void report(Consumer<String, String> c) {
        ctx.watermarks().report(ctx.topic(), progress.snapshot(c, ctx.topic(), ctx.owner(), ctx.clock().millis()));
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

    /** Asks the thread to stop; the batch in progress is not committed and will be redelivered. */
    public void stop() {
        running = false;
        Consumer<String, String> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    public State state() {
        return state;
    }

    public String detail() {
        return detail;
    }
}
