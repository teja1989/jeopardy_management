package com.jeopardy.processor.retry;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.core.model.JourneyKeys;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.ProcessRegistryStore;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.jeopardy.processor.pipeline.CanonicalPublisher;
import com.jeopardy.processor.pipeline.JourneyKeyResolver;
import com.jeopardy.processor.pipeline.OutgoingEvent;
import com.jeopardy.processor.pipeline.Resolution;
import com.jeopardy.processor.pipeline.RetrySchedule;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Retries parked CORRELATION dead letters (spec 003, FR-014): the replacement for Flink's 15-second in-memory
 * out-of-order buffer, durable across restarts. Every instance runs it; leases make sure each letter is tried by one
 * instance at a time.
 *
 * <p>A letter is tried within a second of being parked, then after 2 s, 5 s, 15 s, 30 s, 1, 2, 5 and 10 minutes, then
 * every 10 minutes until its lane's retry window ends; then it is PARKED for a person.
 */
public final class CorrelationRetryWorker {

    private static final Logger LOG = LoggerFactory.getLogger(CorrelationRetryWorker.class);

    private final DeadLetterStore deadLetters;
    private final ProcessRegistryStore registry;
    private final JourneyKeyResolver resolver;
    private final CanonicalPublisher publisher;
    private final ProcessorMetrics metrics;
    private final Clock clock;
    private final long leaseMs;
    private final int batchSize;

    public CorrelationRetryWorker(DeadLetterStore deadLetters, ProcessRegistryStore registry, JourneyKeyResolver resolver,
                                  CanonicalPublisher publisher, ProcessorMetrics metrics, Clock clock, long leaseMs,
                                  int batchSize) {
        this.deadLetters = deadLetters;
        this.registry = registry;
        this.resolver = resolver;
        this.publisher = publisher;
        this.metrics = metrics;
        this.clock = clock;
        this.leaseMs = leaseMs;
        this.batchSize = batchSize;
    }

    /** One pass. @return how many letters were resolved */
    public int runOnce() {
        long now = clock.millis();
        long parked = deadLetters.parkExpired(now);
        if (parked > 0) {
            metrics.correlationRetried("parked", parked);
            LOG.warn("{} unresolved event(s) passed their retry window and are PARKED for triage", parked);
        }
        int resolvedCount = 0;
        for (Document d : deadLetters.claimDue(DeadLetterStore.Stage.CORRELATION, now, leaseMs, batchSize)) {
            String id = d.getString("_id");
            try {
                if (retry(d, now)) {
                    resolvedCount++;
                }
            } catch (RuntimeException e) {
                // Left claimed: the lease runs out and the letter is tried again.
                LOG.warn("Retry of {} failed, will try again after its lease: {}", id, e.getMessage());
            }
        }
        return resolvedCount;
    }

    private boolean retry(Document d, long now) {
        String id = d.getString("_id");
        String payload = d.getString("payload");
        if (payload == null) {
            deadLetters.reschedule(id, d.getDate("retryUntil") == null ? new Date(now) : d.getDate("retryUntil"),
                    "no event stored with the letter; cannot retry", new Date(now));
            return false;
        }
        CanonicalEvent ev = CanonicalEventCodec.fromJson(payload);
        List<ProcessRegistryStore.Entry> regs = new ArrayList<>();
        Resolution how = resolver.resolve(ev, regs);
        registry.registerAll(regs, new Date(now));
        if (how == Resolution.UNRESOLVED) {
            int attempts = d.getInteger("attempts", 1);
            deadLetters.reschedule(id, new Date(now + RetrySchedule.delayAfter(attempts - 1).toMillis()),
                    d.getString("reason"), new Date(now));
            metrics.correlationRetried("still_unresolved", 1);
            return false;
        }
        publisher.publishAll(List.of(new OutgoingEvent(JourneyKeys.of(ev), ev.getEventId(), CanonicalEventCodec.toJson(ev),
                d.getString("laneId"), d.getString("sourceTopic"), d.getInteger("partition", -1),
                d.get("offset") == null ? -1 : ((Number) d.get("offset")).longValue())));
        deadLetters.resolve(id, new Date(now));
        metrics.correlationRetried("resolved", 1);
        return true;
    }
}
